package dev.nucleusframework.composeswiftui.desktop.core

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * Talks directly to the running Compose SwiftUI preview host on the simulator or Mac without Gradle:
 * instant re-renders, live literal patches, and starting interactive TCP streaming sessions.
 */
class PreviewHostClient(private val module: PreviewModule) {
    private val work = File(module.moduleDir, "build/composeSwiftUI/previewHost")
    private val access: HostAccess = MacHosts.workspace(module.rootProjectPath)?.let(::RemoteHostAccess) ?: LocalHostAccess

    fun runningHost(device: String = ""): String? {
        val devices = json(access.read(File(work, "devices.json"))) ?: return null
        val udid = (devices.get(device) ?: devices.get("") ?: devices.entrySet().firstOrNull()?.value)?.asString ?: return null
        val state = File(work, "host-$udid.json")
        val pid = hostPid(udid) ?: return null
        val build = access.read(File(work, "host-$udid.build"))
        val current = access.read(File(if (udid == MAC_HOST) File(work, "mac") else work, "app.stamp"))
        if (build == null || build != current || !access.isAlive(pid)) return null
        if (!isActive(state)) activate(udid, state)
        return udid
    }

    private fun isActive(state: File) = access.read(state)?.let { "\"active\": false" !in it } ?: true

    private fun activate(udid: String, state: File) {
        if (udid == MAC_HOST) return
        val bundleId = access.read(File(work, "bundle-id"))?.trim() ?: return
        access.launch(udid, bundleId)
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!isActive(state) && System.nanoTime() < deadline) Thread.sleep(20)
    }

    private fun hostPid(udid: String) =
        access.read(File(work, "host-$udid.json"))?.let { Regex("""\d+""").find(it)?.value?.toLongOrNull() }

    fun jobs(ids: Collection<String>): Map<String, List<JsonObject>> {
        val manifest = json(module.manifestFile)?.getAsJsonArray("previews") ?: return emptyMap()
        return manifest.map { it.asJsonObject }
            .filter { it.get("id").asString in ids }
            .flatMap { preview ->
                preview.getAsJsonArray("variants").map { variant ->
                    variant.asJsonObject.deepCopy().apply {
                        addProperty("id", preview.get("id").asString)
                        addProperty("parameterized", preview.get("parameterized").asBoolean)
                        addProperty("index", -1)
                    }
                }
            }
            .groupBy { it.get("device")?.asString.orEmpty() }
    }

    fun render(ids: Collection<String>, edits: List<LiteralEdit>, settleMilliseconds: Int): Boolean {
        val byDevice = jobs(ids)
        if (byDevice.isEmpty()) return false
        val hosts = byDevice.keys.associateWith { runningHost(it) ?: return false }
        val results = ArrayList<JsonObject>()
        for ((device, jobs) in byDevice) {
            val output = request(hosts.getValue(device), jobs, edits, settleMilliseconds, interactive = false, port = null) ?: return false
            results += parseResults(output, jobs, device)
        }
        access.pullPreviews(module)
        mergeResults(ids.toSet(), results)
        return true
    }

    private fun parseResults(output: String, jobs: List<JsonObject>, device: String): List<JsonObject> {
        val variants = jobs.associateBy { it.get("key").asString }
        return output.lines().mapNotNull { line ->
            when {
                line.startsWith("CSUI-DONE ") -> runCatching { JsonParser.parseString(line.removePrefix("CSUI-DONE ")).asJsonObject }.getOrNull()
                line.startsWith("CSUI-ERROR ") -> line.removePrefix("CSUI-ERROR ").split(' ', limit = 2).let {
                    JsonObject().apply {
                        addProperty("key", it[0])
                        addProperty("id", it[0].substringBefore('~').substringBefore('#'))
                        addProperty("error", it.getOrElse(1) { "" }.replace("\\n", "\n"))
                    }
                }
                else -> null
            }
        }.map { result ->
            val variant = variants[result.get("key").asString.substringBefore('#')]
            result.apply {
                if (!has("title")) addProperty("title", variant?.get("title")?.asString ?: get("id").asString)
                addProperty("group", variant?.get("group")?.asString.orEmpty())
                addProperty("device", device)
            }
        }
    }

    private fun mergeResults(ids: Set<String>, fresh: List<JsonObject>) {
        val file = File(module.previewsDir, "results.json")
        val previous = json(file)?.getAsJsonArray("previews")?.map { it.asJsonObject }.orEmpty()
        val all = JsonArray()
        previous.filter { it.get("id")?.asString !in ids }.forEach(all::add)
        fresh.forEach(all::add)
        file.parentFile.mkdirs()
        file.writeText(JsonObject().apply { add("previews", all) }.toString())
        access.pushed(file)
    }

    fun startInteractive(key: String, port: Int, edits: List<LiteralEdit>): Boolean {
        val base = key.substringBefore('#')
        val id = base.substringBefore('~')
        val (device, job) = jobs(listOf(id)).entries
            .firstNotNullOfOrNull { (device, jobs) -> jobs.firstOrNull { it.get("key").asString == base }?.let { device to it } }
            ?: jobs(listOf(id)).entries.firstOrNull()?.let { (device, jobs) -> device to jobs.first() }
            ?: return false
        key.substringAfter('#', "").toIntOrNull()?.let { job.addProperty("index", it) }
        val udid = runningHost(device) ?: return false
        return request(udid, listOf(job), edits, 0, interactive = true, port = port) != null
    }

    private fun request(
        udid: String,
        jobs: List<JsonObject>,
        edits: List<LiteralEdit>,
        settleMilliseconds: Int,
        interactive: Boolean,
        port: Int?,
    ): String? = HostLock.withLock(File(work, "request-$udid.lock")) {
        send(udid, jobs, edits, settleMilliseconds, interactive, port)
    }

    private fun send(
        udid: String,
        jobs: List<JsonObject>,
        edits: List<LiteralEdit>,
        settleMilliseconds: Int,
        interactive: Boolean,
        port: Int?,
    ): String? {
        val response = File(work, "response-ide-$udid.log")
        val body = JsonObject().apply {
            addProperty("seq", System.currentTimeMillis() * 1000 + System.nanoTime() / 1000 % 1000)
            addProperty("response", access.path(response))
            addProperty("output", access.path(module.previewsDir))
            add("jobs", JsonArray().apply { jobs.forEach(::add) })
            addProperty("batchSize", 8)
            addProperty("settleMilliseconds", settleMilliseconds)
            addProperty("interactive", interactive)
            port?.let { addProperty("port", it) }
            add("patches", JsonArray().apply { edits.forEach { add(it.toJson()) } })
        }
        val pid = hostPid(udid) ?: return null
        return access.exchange(work, udid, body.toString(), response, pid)
    }

    private fun json(file: File): JsonObject? = if (file.isFile) json(file.readText()) else null
    private fun json(text: String?): JsonObject? = text?.let { runCatching { JsonParser.parseString(it).asJsonObject }.getOrNull() }
}

private interface HostAccess {
    fun read(file: File): String?
    fun isAlive(pid: Long): Boolean
    fun launch(udid: String, bundleId: String)
    fun path(file: File): String
    fun exchange(work: File, udid: String, body: String, response: File, pid: Long): String?
    fun pullPreviews(module: PreviewModule) {}
    fun pushed(file: File) {}
}

private object LocalHostAccess : HostAccess {
    override fun read(file: File): String? = runCatching { file.readText() }.getOrNull()
    override fun isAlive(pid: Long): Boolean = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

    override fun launch(udid: String, bundleId: String) {
        runCatching {
            ProcessBuilder("xcrun", "simctl", "launch", udid, bundleId).redirectErrorStream(true).start().waitFor(10, TimeUnit.SECONDS)
        }
    }

    override fun path(file: File): String = file.path

    override fun exchange(work: File, udid: String, body: String, response: File, pid: Long): String? {
        response.delete()
        val tmp = File(work, "request-$udid.json.ide")
        tmp.parentFile.mkdirs()
        tmp.writeText(body)
        Files.move(tmp.toPath(), File(work, "request-$udid.json").toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        val deadline = System.nanoTime() + 30_000_000_000L
        while (System.nanoTime() < deadline) {
            val text = if (response.isFile) response.readText() else ""
            if ("CSUI-END" in text) return text
            if (!isAlive(pid)) return null
            Thread.sleep(15)
        }
        return null
    }
}

private class RemoteHostAccess(private val workspace: RemoteWorkspace) : HostAccess {
    override fun read(file: File): String? = workspace.read(file)
    override fun isAlive(pid: Long): Boolean = workspace.shell.run("kill -0 $pid", timeoutSeconds = 30).success

    override fun launch(udid: String, bundleId: String) {
        workspace.shell.run("xcrun simctl launch ${shellQuote(udid)} ${shellQuote(bundleId)}", timeoutSeconds = 30)
    }

    override fun path(file: File): String = workspace.toRemote(file)

    override fun exchange(work: File, udid: String, body: String, response: File, pid: Long): String? {
        val dir = shellQuote(workspace.toRemote(work))
        val responsePath = shellQuote(workspace.toRemote(response))
        val script = """
            rm -f $responsePath
            cat > $dir/request-$udid.json.ide && mv -f $dir/request-$udid.json.ide $dir/request-$udid.json
            for i in {1..2000}; do
              if [[ -f $responsePath ]] && grep -q CSUI-END $responsePath; then cat $responsePath; exit 0; fi
              kill -0 $pid 2>/dev/null || exit 3
              sleep 0.015
            done
            exit 4
        """.trimIndent()
        val result = workspace.shell.run(script, body.toByteArray(), timeoutSeconds = 40)
        return if (result.success) workspace.toLocalText(result.output) else null
    }

    override fun pullPreviews(module: PreviewModule) {
        RemoteGradle.pullOutputs(workspace, module)
    }

    override fun pushed(file: File) {
        workspace.write(file, file.readBytes())
    }
}

internal object HostLock {
    private val local = ConcurrentHashMap<String, ReentrantLock>()

    fun <T> withLock(file: File, block: () -> T): T {
        val lock = local.getOrPut(file.path) { ReentrantLock() }
        lock.lock()
        try {
            file.parentFile.mkdirs()
            RandomAccessFile(file, "rw").channel.use { channel ->
                channel.lock().use { return block() }
            }
        } finally {
            lock.unlock()
        }
    }
}

/** Stores last-built source text per file (keyed by `app.stamp`) for live literal patching. */
object BuiltSources {
    private fun dir(module: PreviewModule) = File(module.moduleDir, "build/composeSwiftUI/previewHost/ide-built")
    private fun stamp(module: PreviewModule) =
        runCatching { File(module.moduleDir, "build/composeSwiftUI/previewHost/app.stamp").readText() }.getOrNull()

    private fun entry(module: PreviewModule, path: String) =
        File(dir(module), Integer.toHexString(path.hashCode()) + ".json")

    fun save(module: PreviewModule, path: String, text: String) {
        val stamp = stamp(module) ?: return
        dir(module).mkdirs()
        entry(module, path).writeText(JsonObject().apply {
            addProperty("stamp", stamp)
            addProperty("path", path)
            addProperty("text", text)
        }.toString())
    }

    fun load(module: PreviewModule, path: String): String? {
        val file = entry(module, path).takeIf { it.isFile } ?: return null
        val json = runCatching { JsonParser.parseString(file.readText()).asJsonObject }.getOrNull() ?: return null
        if (json.get("path")?.asString != path || json.get("stamp")?.asString != stamp(module)) return null
        return json.get("text")?.asString
    }
}

const val MAC_HOST = "mac"

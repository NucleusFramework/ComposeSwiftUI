package dev.nucleusframework.composeswiftui.devices

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.nucleusframework.composeswiftui.mac.Mac
import dev.nucleusframework.composeswiftui.mac.XcodeApp
import dev.nucleusframework.composeswiftui.mac.findXcodeApp
import dev.nucleusframework.composeswiftui.simulator.OwnSimulator
import org.gradle.api.logging.Logging
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal val deviceLog = Logging.getLogger("dev.nucleusframework.composeswiftui.devices")

/**
 * Lends the simulators of Compose SwiftUI to other programs of this computer, T3 Code first: it lists them, shows their screen
 * and takes clicks and keys, and the agents drive them with agent-device. A device runs the iOS app of the project it is
 * opened from.
 *
 * It answers as a gateway of [Simlock](https://incubator.callstack.com/simlock/) does, which T3 Code can add as a source of
 * devices: `/v1/catalog` and `/v1/leases/…` for the panel, and `/v1/agent-device` for agent-device ([AgentCommands]).
 * It listens on 127.0.0.1 only, and every request needs the token.
 */
internal class DeviceGateway(
    private val token: () -> String,
    private val mac: Mac,
    private val defaultProject: () -> File?,
    private val app: (File) -> XcodeApp? = ::findXcodeApp,
) : AutoCloseable {
    private val gson = Gson()
    private val sessions = ConcurrentHashMap<String, DeviceSession>()
    private val commands = AgentCommands(this)
    /** The apps projects chose, in place of the first one found. */
    private val chosen = ConcurrentHashMap<File, XcodeApp>()
    private var server: LocalServer? = null
    private var timer: java.util.concurrent.ScheduledExecutorService? = null
    private var catalog: Pair<Long, Catalog>? = null

    val url: String? get() = server?.port?.let { "http://127.0.0.1:$it" }

    class Catalog(val version: String, val devices: List<String>)

    @Synchronized
    fun start(port: Int): Boolean {
        if (server != null) return true
        val made = LocalServer(::handle)
        if (!made.start(port)) return false.also { made.close() }
        server = made
        timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "CSUI-Devices-Timer").apply { isDaemon = true } }.also {
            it.scheduleWithFixedDelay({ runCatching { sessions.values.filter { s -> System.currentTimeMillis() > s.expires }.forEach { s -> end(s, "expired") } } }, 15, 15, TimeUnit.SECONDS)
        }
        return true
    }

    @Synchronized
    override fun close() {
        sessions.values.toList().forEach { end(it, "t3Simulator was stopped") }
        timer?.shutdownNow()
        server?.close()
        server = null
        timer = null
    }

    @Synchronized
    fun catalog(): Catalog {
        catalog?.takeIf { System.currentTimeMillis() - it.first < CATALOG_AGE }?.let { return it.second }
        fun run(command: String, input: ByteArray?) = mac.run(command, input).let { it.exitCode to it.output }
        val devices = try {
            OwnSimulator.devices(run = ::run)
        } catch (e: IllegalStateException) {
            throw DeviceException("COMMAND_FAILED", e.message.orEmpty())
        }
        if (devices.isEmpty()) throw DeviceException("COMMAND_FAILED", "The Mac has no iOS simulator runtime. Install one in Xcode > Settings > Components.")
        // The path of the runtime the devices were listed for has its version.
        val version = Regex("""iOS (\d+(?:\.\d+)*)\.simruntime""").find(run("cat ~/.compose-swiftui/simulator/runtime.txt", null).second)?.groupValues?.get(1) ?: "27"
        return Catalog(version, devices).also { catalog = System.currentTimeMillis() to it }
    }

    /** The project a request comes from: the one its folder is in, else the one of the Gradle build. */
    private fun projectOf(folder: String?): File? {
        val from = folder?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isDirectory }?.canonicalFile
        val home = File(System.getProperty("user.home")).canonicalFile
        return generateSequence(from) { it.parentFile }.takeWhile { it != home }
            .firstOrNull { File(it, "settings.gradle.kts").isFile || File(it, "settings.gradle").isFile || File(it, ".git").exists() }
            ?: defaultProject()
    }

    /** Opens the device [model], or the first one; [launch] puts the app on it. */
    @Synchronized
    fun open(id: String, model: String?): DeviceSession {
        sessions[id]?.let { return it }
        val known = catalog().devices
        val name = if (model.isNullOrBlank()) known.firstOrNull { it == "iPhone 17" } ?: known.firstOrNull() else known.firstOrNull { it.equals(model.trim(), ignoreCase = true) }
        name ?: throw DeviceException("DEVICE_NOT_FOUND", "No device \"$model\"", "Devices: ${known.joinToString()}")
        return DeviceSession(id, name, mac) { chosen[it] ?: app(it) }.also { sessions[id] = it }
    }

    /** Builds and runs the app of the project [folder] is in. */
    fun launch(session: DeviceSession, folder: String?) {
        synchronized(sessions) {
            if (session.project == null) projectOf(folder)?.let { session.folder = folderOf(it, session.model); session.project = it }
        }
        session.launch()
    }

    /** A folder for the files of the app, that no other open device uses. */
    private fun folderOf(project: File, model: String): String {
        val base = "${Integer.toHexString(project.path.hashCode())}-${model.replace(Regex("[^A-Za-z0-9]+"), "-")}"
        val used = sessions.values.map { it.folder }.toSet()
        return generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base-$it" }.first { it !in used }
    }

    fun session(id: String?): DeviceSession? = id?.let(sessions::get)

    fun end(session: DeviceSession, reason: String) {
        sessions.remove(session.id, session)
        session.close(reason)
    }

    private fun handle(request: LocalRequest) {
        val given = request.headers["authorization"]?.removePrefix("Bearer ")?.trim().orEmpty()
        val expected = token()
        if (expected.isEmpty() || !MessageDigest.isEqual(given.toByteArray(), expected.toByteArray())) {
            return request.reply(401, """{"error":"unauthorized"}""".toByteArray())
        }
        val path = request.path.trimEnd('/')
        when {
            path == "/v1/identity" -> request.json(json("name" to "Compose SwiftUI", "role" to "agent"))
            path == APP && request.method == "PUT" -> request.json(choose(JsonParser.parseString(request.body.decodeToString()).asJsonObject))
            path == "/v1/catalog" -> request.json(catalogJson())
            path == "/v1/status" -> request.json(JsonObject().apply { add("devices", JsonArray()); add("workers", JsonArray()) })
            path.startsWith("/v1/leases/") -> lease(request, path.removePrefix("/v1/leases/").split('/'))
            path == "$AGENT/health" -> request.json(
                json("ok" to true, "service" to "compose-swiftui", "rpcProtocolVersion" to 3).apply { add("capabilities", JsonArray()) },
            )
            path == "$AGENT/rpc" -> request.json(commands.answer(JsonParser.parseString(request.body.decodeToString()).asJsonObject))
            path.startsWith("$AGENT/artifacts/") -> commands.artifact(path.substringAfterLast('/'))?.let { request.reply(200, it, "image/png") }
        }
    }

    /** The app of a project other than the one of this gateway, whose own `t3Simulator` tells it. */
    private fun choose(app: JsonObject): JsonObject {
        chosen[File(app["root"].asString)] = XcodeApp(File(app["project"].asString), app["scheme"].asString)
        return json("chosen" to true)
    }

    private fun LocalRequest.json(value: JsonObject) = reply(200, gson.toJson(value).toByteArray())

    private fun catalogJson(): JsonObject {
        val all = catalog()
        return JsonObject().apply {
            add("platforms", JsonArray().apply {
                add(json("platform" to "ios").apply {
                    add("modelRuntimes", JsonObject().apply { all.devices.forEach { add(it, JsonArray().apply { add(all.version) }) } })
                    add("modelClasses", JsonObject().apply { all.devices.forEach { addProperty(it, if (it.startsWith("iPad")) "tablet" else "phone") } })
                })
            })
        }
    }

    private fun lease(request: LocalRequest, path: List<String>) {
        val session = sessions[path[0]] ?: return
        when (path.getOrNull(1)) {
            null -> if (request.method == "DELETE") { end(session, "released"); request.json(json("released" to true)) }
            "renew" -> { session.expires = System.currentTimeMillis() + LEASE; request.json(json("leaseId" to session.id, "expiresAt" to session.expires)) }
            "stream" -> stream(request, session)
            "input" -> PanelInput(session).serve(request)
        }
    }

    /** The screen as `serve-sim` streams it: a length, a kind, and here a JPEG for each picture. */
    private fun stream(request: LocalRequest, session: DeviceSession) = request.stream("application/octet-stream") { write ->
        fun part(kind: Int, payload: ByteArray) =
            write(ByteBuffer.allocate(5 + payload.size).putInt(1 + payload.size).put(kind.toByte()).put(payload).array())
        var number = -1L
        while (true) {
            val started = System.nanoTime()
            val (now, jpeg) = session.next(number, 4_000) ?: break
            part(PICTURE, jpeg)
            number = now
            // No more than sixty a second: the viewer decodes them one by one.
            val rest = 16 - (System.nanoTime() - started) / 1_000_000
            if (rest > 0) Thread.sleep(rest)
        }
        part(END, gson.toJson(json("reason" to (session.closed ?: "closed"))).toByteArray())
    }

    companion object {
        const val DEFAULT_PORT = 64390
        const val APP = "/v1/compose-swiftui/app"
        /** How long a device stays open without a sign of who opened it. */
        const val LEASE = 10 * 60_000L
        private const val AGENT = "/v1/agent-device"
        private const val CATALOG_AGE = 10 * 60_000L
        private const val PICTURE = 4
        private const val END = 7
    }
}

internal fun json(vararg values: Pair<String, Any?>) = JsonObject().apply {
    for ((key, value) in values) when (value) {
        null -> Unit
        is Number -> addProperty(key, value)
        is Boolean -> addProperty(key, value)
        is com.google.gson.JsonElement -> add(key, value)
        else -> addProperty(key, value.toString())
    }
}

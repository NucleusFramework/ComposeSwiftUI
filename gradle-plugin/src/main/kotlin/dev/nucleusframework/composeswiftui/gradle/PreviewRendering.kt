package dev.nucleusframework.composeswiftui.gradle

import dev.nucleusframework.composeswiftui.analysis.PreviewReport
import dev.nucleusframework.composeswiftui.analysis.ViewTree
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** The Swift renderer sources embedded in the plugin jar by the `embedSwiftRenderer` build task. */
internal object RendererResources {
    private val loader = RendererResources::class.java.classLoader

    fun files(): List<String> =
        loader.getResourceAsStream("${BuildConfig.RENDERER_RESOURCES}/index.txt")?.bufferedReader()?.readText()
            ?.lines()?.filter { it.isNotBlank() }
            ?: throw GradleException("Compose SwiftUI: renderer resources missing from the plugin jar")

    fun read(path: String): ByteArray =
        loader.getResourceAsStream("${BuildConfig.RENDERER_RESOURCES}/$path")!!.use { it.readBytes() }

    /** The preview host app: name to source. */
    fun previewHost(): List<Pair<String, String>> = listOf("PreviewHost.swift", "PreviewInteractive.swift", "PreviewHostUIKit.swift", "PreviewHostAppKit.swift", "PreviewTouchSynthesis.swift").map { name ->
        name to loader.getResourceAsStream("dev/nucleusframework/composeswiftui/preview-host/$name")!!.bufferedReader().use { it.readText() }
    }
}

/**
 * Renders the `@Preview`s to `<outputDirectory>/<key>.png`, with real SwiftUI, iOS's or the Mac's: builds a small host
 * app from the renderer and the debug framework of the simulator (or of the Mac), runs it as a process of this Mac, in a
 * [MacSimulator] of the device of each preview (no simulator is booted) or as a Mac app (`device = "mac"`, and the default
 * of a module without an iOS simulator target), and lets it snapshot the previews. Writes
 * `<outputDirectory>/results.json`, read by the Compose SwiftUI IntelliJ plugin to show the previews next to the code.
 *
 * Only what changed is redone: the host's Swift code is compiled once per renderer version, the app is relinked
 * only when the framework changed, and [previewFilter] renders the previews of one file.
 */
@DisableCachingByDefault(because = "Runs an app on this Mac")
abstract class RenderComposeSwiftUIPreviewsTask : DefaultTask() {
    /** Debug `.framework` for the simulator of this Mac. Absent: the module has no iOS simulator target. */
    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val frameworkDirectory: DirectoryProperty

    @get:Input
    @get:Optional
    abstract val frameworkName: Property<String>

    @get:Input
    @get:Optional
    abstract val staticFramework: Property<Boolean>

    /** The framework's `linkerOpts`, e.g. SQLDelight's `-lsqlite3`: a static framework leaves them to the app link. */
    @get:Input
    abstract val linkerOpts: ListProperty<String>

    /** Debug `.framework` for macOS, when previews render on the Mac. */
    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val macFrameworkDirectory: DirectoryProperty

    @get:Input
    @get:Optional
    abstract val macFrameworkName: Property<String>

    @get:Input
    @get:Optional
    abstract val macStaticFramework: Property<Boolean>

    @get:Input
    abstract val macLinkerOpts: ListProperty<String>

    /** Compose Multiplatform resources of the macOS target, copied to `Contents/Resources/compose-resources`. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val macComposeResources: ConfigurableFileCollection

    /** Previews and their variants, from `generateComposeSwiftUIPreviews`. */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val manifestFile: RegularFileProperty

    /** Compose Multiplatform resources, copied to `compose-resources` in the app bundle. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val composeResources: ConfigurableFileCollection

    /**
     * The app's asset catalogs (`.xcassets`), compiled into the host: named colors and images (`Color("Brand")`,
     * `Image("logo")`) render as in the app.
     */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val assetCatalogs: ConfigurableFileCollection

    /**
     * A device of Xcode by name (`iPhone 17 Pro`), or `mac`. Default: `iPhone 17`; the Mac in a module without an iOS
     * simulator target.
     */
    @get:Input
    @get:Optional
    abstract val device: Property<String>

    /** Qualified names of the previews to render (`-PcomposeSwiftUI.previews=a.B,c.D`). Empty: all of them. */
    @get:Input
    abstract val previewFilter: ListProperty<String>

    /** Canonical paths of source files whose previews to render (`-PcomposeSwiftUI.previewFile=a.kt,b.kt`). */
    @get:Input
    abstract val previewFiles: ListProperty<String>

    /**
     * Expected image(s) to compare the rendered previews with (`-PcomposeSwiftUI.golden`): a PNG, compared with the
     * first rendered image, or a folder of `<key>.png` (a copy of an earlier output directory).
     */
    @get:Input
    @get:Optional
    abstract val golden: Property<String>

    /** Key of a preview to open live in a window instead of rendering (`-PcomposeSwiftUI.interactivePreview`). */
    @get:Input
    @get:Optional
    abstract val interactivePreview: Property<String>

    /** The integrations of `composeSwiftUI { integrations }`, which the previews can use. */
    @get:Input
    abstract val integrations: ListProperty<String>

    /** Longest wait for a preview that keeps changing (an endless animation) before it is snapshotted. */
    @get:Input
    abstract val settleMilliseconds: Property<Int>

    @get:Input
    val rendererVersion: String = BuildConfig.LIBRARY_VERSION

    @get:Internal
    abstract val workDirectory: DirectoryProperty

    /** Images and `results.json`. Not an `@OutputDirectory`: rendering one file keeps the images of the others. */
    @get:Internal
    abstract val outputDirectory: DirectoryProperty

    init {
        // The host is outside Gradle's view: always render when asked.
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun render() {
        val started = System.nanoTime()
        val work = workDirectory.get().asFile.apply { mkdirs() }
        val out = outputDirectory.get().asFile.apply { mkdirs() }
        val manifest = readManifest()

        // The IDE's request (written just before it runs the task): its previews and interactive key. A file keeps the
        // Gradle arguments the same from one render to the next, so the configuration cache is reused.
        val ideRequest = work.resolve(IDE_REQUEST_FILE_NAME).takeIf { it.isFile }?.let { file ->
            @Suppress("UNCHECKED_CAST")
            (runCatching { JsonSlurper().parse(file) as Map<String, Any?> }.getOrNull()).also { file.delete() }
        }
        val interactive = interactivePreview.orNull ?: ideRequest?.get("interactive") as? String
        if (interactive != null) {
            openInteractive(manifest, interactive, work)
            return
        }

        @Suppress("UNCHECKED_CAST")
        val wanted = previewFilter.get().ifEmpty { ideRequest?.get("previews") as? List<String> ?: emptyList() }.toSet()
        val files = previewFiles.get().toSet()
        val jobs = manifest
            .filter { wanted.isEmpty() || it.id in wanted }
            .filter { files.isEmpty() || runCatching { File(it.source).canonicalPath }.getOrNull() in files }
            .flatMap { it.jobs() }
        if (jobs.isEmpty() && (wanted.isNotEmpty() || files.isNotEmpty())) {
            throw GradleException("Compose SwiftUI: no preview matches ${(wanted + files).joinToString()}. Run listComposeSwiftUIPreviews to see them.")
        }
        val byDevice = jobs.groupBy { it.device.ifEmpty { device.orNull.orEmpty() } }
        byDevice.keys.map(::platformOf).toSet().forEach(::framework)
        // One host per device, found while the app links, then rendering in parallel.
        val pool = Executors.newFixedThreadPool(byDevice.size.coerceAtLeast(1))
        val devices = work.resolve(DEVICES_FILE_NAME)
        @Suppress("UNCHECKED_CAST")
        val known = runCatching { JsonSlurper().parse(devices) as Map<String, String> }.getOrNull().orEmpty()
        val results = try {
            val hosts = byDevice.keys.associateWith { hostId(it.ifEmpty { null }) }
            // The app of each platform the module has a framework for: hosts left running on the other one stay current.
            val apps = HostPlatform.entries.filter(::hasFramework).associateWith { timed("host app") { buildHostApp(work, it) } }
            // For the IDE, which talks to the running hosts directly (live preview, literal edits).
            // Merged: a render of some previews (or none) keeps the hosts of the others.
            devices.writeText(JsonOutput.toJson(known + hosts))
            byDevice.map { (deviceName, deviceJobs) ->
                val host = hosts.getValue(deviceName)
                pool.submit(Callable { renderOn(deviceName, host, deviceJobs, apps.getValue(hostPlatform(host)), work, out) })
            }.flatMap { it.get() }
        } finally {
            pool.shutdown()
        }
        // In the order of the manifest: they come as they are done.
        val places = jobs.withIndex().associate { (i, job) -> job.key to i }
        val ordered = results.sortedWith(compareBy({ places[(it["key"] as String).substringBefore('#')] }, { (it["key"] as String).substringAfter('#', "0").toIntOrNull() }))
        writeResults(out, manifest, jobs.map { it.id }.toSet(), ordered)
        val report = timed("report") { writeReport(out, results) }

        val failed = results.count { it["error"] != null }
        logger.lifecycle(
            "Compose SwiftUI: ${results.size - failed} preview(s) rendered" +
                (if (failed > 0) ", $failed failed" else "") +
                " in ${(System.nanoTime() - started) / 1_000_000} ms to $out",
        )
        logger.lifecycle("Compose SwiftUI: images, component trees and UI checks in $report")
    }

    /**
     * Writes `report.md` for the previews of this render, for agents: each image with its component tree
     * (`<key>.tree.txt`), its UI checks and, with [golden], its comparison with the expected image.
     */
    @Suppress("UNCHECKED_CAST")
    private fun writeReport(out: File, results: List<Map<String, Any?>>): File {
        val expected = golden.orNull?.let(::File)
        if (expected != null && !expected.exists()) throw GradleException("Compose SwiftUI: no expected image at $expected")
        // The entries of results.json (titles filled in) of the previews rendered now.
        val keys = results.map { it["key"] }.toSet()
        val ordered = previousResults(out).filter { it["key"] in keys }
        val firstImage = ordered.firstOrNull { it["file"] != null }?.get("key")
        val sections = ordered.parallelStream().map { result ->
            val key = result["key"] as String
            val image = (result["file"] as? String)?.let(out::resolve)?.takeIf { it.isFile }
            val analysis = image?.let {
                val layout = out.resolve("$key.layout.json")
                val tree = layout.takeIf { it.isFile }?.let { file ->
                    runCatching { ViewTree.parse(JsonSlurper().parse(file) as Map<String, Any?>) }.getOrNull()
                }
                tree?.let { t -> out.resolve("$key.tree.txt").writeText(t.format()) }
                val reference = when {
                    expected == null -> null
                    expected.isDirectory -> expected.resolve("$key.png").takeIf { it.isFile }
                    key == firstImage -> expected
                    else -> null
                }
                runCatching { PreviewReport.analyze(it, tree, reference, out.resolve("$key.compare.png")) }
                    .onFailure { e -> logger.warn("Compose SwiftUI: could not analyze $key: ${e.message}") }
                    .getOrNull()
            }
            PreviewReport.markdown(result["title"] as? String ?: key, key, image, result["error"] as? String, analysis)
        }.toList()
        return out.resolve(REPORT_FILE_NAME).apply {
            writeText("# Compose SwiftUI previews\n\n" + sections.joinToString(""))
        }
    }

    /** A preview of the manifest. */
    private class ManifestPreview(val id: String, val source: String, val parameterized: Boolean, val variants: List<Map<String, Any?>>) {
        fun jobs() = variants.map { Job(this, it) }
    }

    /** One variant to render: the request entry of the host app. */
    private class Job(val preview: ManifestPreview, val variant: Map<String, Any?>) {
        val id get() = preview.id
        val key get() = variant["key"] as String
        val device get() = variant["device"] as? String ?: ""

        fun toRequest(index: Int = -1): Map<String, Any?> =
            variant + mapOf("id" to id, "parameterized" to preview.parameterized, "index" to index)
    }

    @Suppress("UNCHECKED_CAST")
    private fun readManifest(): List<ManifestPreview> {
        val json = JsonSlurper().parse(manifestFile.get().asFile) as Map<String, Any?>
        return (json["previews"] as List<Map<String, Any?>>).map {
            ManifestPreview(
                id = it["id"] as String,
                source = it["source"] as? String ?: "",
                parameterized = it["parameterized"] as Boolean,
                variants = it["variants"] as List<Map<String, Any?>>,
            )
        }
    }

    /**
     * Renders [jobs] on the host [id] (its device is named [deviceName] by the previews) and returns one result per rendered
     * image or failed preview. A crash (a Kotlin exception in a preview) ends the app: the previews it was composing
     * are rendered again one at a time, the last one first, so only the culprit fails, with the end of the app's output
     * as its error.
     */
    private fun renderOn(deviceName: String, id: String, jobs: List<Job>, app: File, work: File, out: File): List<Map<String, Any?>> {
        val results = ArrayList<Map<String, Any?>>()
        // Previews that crashed last time likely crash again: alone and first, so only they cost a relaunch.
        val previous = previousResults(out)
        val crashed = previous.filter { it["crashed"] == true }.map { (it["key"] as String).substringBefore('#') }.toSet()
        // The ones that never stand still take the longest: first, for the others to fill the time.
        val endless = previous.filter { (it["milliseconds"] as? Number)?.toInt().let { ms -> ms != null && ms >= settleMilliseconds.get() } }
            .map { (it["key"] as String).substringBefore('#') }.toSet()
        var suspects = jobs.filter { it.key in crashed }
        var pending = (jobs - suspects.toSet()).sortedBy { it.key !in endless }
        while (pending.isNotEmpty() || suspects.isNotEmpty()) {
            val isolating = suspects.isNotEmpty()
            val batch = if (isolating) suspects else pending
            val run = timed("render ${batch.size} preview(s)") { if (isolating) launch(id, app, batch, 1, out, work) else share(id, app, batch, out, work) }
            val begun = run.begun.map { it.substringBefore('#') }.toSet()
            val doneUnits = run.done.map { it["key"] as String }.toSet()
            // A job is unfinished when one of its units (parameter values) began and never ended.
            val unfinished = run.begun.filter { it !in doneUnits }.map { it.substringBefore('#') }.toSet()
            results += run.done.filter { (it["key"] as String).substringBefore('#') !in unfinished }
            results += run.errors
            if (run.completed) {
                if (isolating) suspects = emptyList() else pending = emptyList()
                continue
            }
            if (isolating) {
                val culprit = batch.firstOrNull { it.key in unfinished }
                    ?: throw GradleException("Compose SwiftUI: the preview host stopped unexpectedly:\n${run.output.takeLast(4000)}")
                val error = if (run.stalled) {
                    "The preview didn't finish within $ALONE_STALL_SECONDS s: it blocks the main thread (an endless loop?)"
                } else {
                    crashMessage(run.output)
                }
                results += mapOf("key" to culprit.key, "id" to culprit.id, "error" to error, "crashed" to true)
                // Found: the others are innocent until the next crash, except the ones that crashed last time.
                val left = batch.filter { it.key !in begun || (it.key in unfinished && it !== culprit) }
                suspects = left.filter { it.key in crashed }
                pending = left - suspects.toSet() + pending
            } else {
                // The last one begun is the likely culprit: a preview that crashes does it as it is composed.
                val last = run.begun.map { it.substringBefore('#') }.lastOrNull { it in unfinished }
                suspects = batch.filter { it.key in unfinished }.sortedBy { it.key != last }
                if (suspects.isEmpty()) {
                    throw GradleException("Compose SwiftUI: the preview host stopped unexpectedly:\n${run.output.takeLast(4000)}")
                }
                pending = batch.filter { it.key !in begun }
            }
        }
        // A preview failing before it begins (its provider) fails again in the isolation runs: once is enough.
        return results.associateBy { it["key"] }.values.map { it + mapOf("device" to deviceName) }
    }

    private class Run(
        val completed: Boolean,
        val begun: List<String>,
        val done: List<Map<String, Any?>>,
        val errors: List<Map<String, Any?>>,
        val output: String,
        /** Killed after [STALL_SECONDS] without progress. */
        val stalled: Boolean = false,
    )

    /**
     * Renders [jobs] on the host [id] and, when there are many, on others of the same device: SwiftUI lays out on the main
     * thread, one processor for each app. They take the previews one by one, so one that is still starting takes fewer, or
     * none: it is not waited for.
     */
    private fun share(id: String, app: File, jobs: List<Job>, out: File, work: File): Run {
        val count = hostCount(jobs.size, Runtime.getRuntime().availableProcessors())
        if (count == 1) return launch(id, app, jobs, BATCH_SIZE, out, work)
        val claims = java.nio.file.Files.createTempDirectory(work.toPath(), "claims-").toFile()
        val allTaken = AtomicBoolean()
        val pool = Executors.newFixedThreadPool(count)
        try {
            val runs = (1..count).map { number ->
                val name = if (number == 1) id else "$id$SHARER$number"
                pool.submit(Callable {
                    val run = try {
                        launch(name, app, jobs, SHARED_BATCH_SIZE, out, work, claims) { allTaken.get() }
                    } catch (e: HostNotStarted) {
                        if (number == 1) throw e
                        logger.info("Compose SwiftUI: going on without $name", e)
                        Run(completed = true, begun = emptyList(), done = emptyList(), errors = emptyList(), output = "")
                    }
                    // A host only ends when there is nothing left to take.
                    if (run.completed && run.output.isNotEmpty()) allTaken.set(true)
                    run
                })
            }.map { it.get() }
            val failed = runs.filter { !it.completed }
            return Run(
                completed = failed.isEmpty(),
                begun = (runs - failed.toSet() + failed).flatMap { it.begun },
                done = runs.flatMap { it.done },
                errors = runs.flatMap { it.errors },
                output = failed.joinToString("\n") { it.output },
                stalled = failed.any { it.stalled },
            )
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        } finally {
            pool.shutdownNow()
            claims.deleteRecursively()
        }
    }

    private class HostNotStarted(message: String) : GradleException(message)

    /**
     * Renders [jobs] with the host [id], which runs [app]: sends the request to the running host when it is the current build,
     * otherwise (re)launches it first. Follows the response until `CSUI-END`, or until the app dies (a crash). With [claims],
     * the host only takes the previews no other has taken, and is left alone once there are none ([allTaken]).
     */
    private fun launch(id: String, app: File, jobs: List<Job>, batchSize: Int, out: File, work: File, claims: File? = null, allTaken: () -> Boolean = { false }): Run =
        // One request at a time per host, with the IDE's (live literals): the host only reads the latest one.
        java.io.RandomAccessFile(work.resolve("request-$id.lock"), "rw").channel.use { channel ->
            channel.lock().use { request(id, app, jobs, batchSize, out, work, claims, allTaken) }
        }

    @Suppress("UNCHECKED_CAST")
    private fun request(id: String, app: File, jobs: List<Job>, batchSize: Int, out: File, work: File, claims: File?, allTaken: () -> Boolean): Run {
        val seq = System.currentTimeMillis() * 1000 + (System.nanoTime() / 1000) % 1000
        val response = work.resolve("response-$id.log").apply { delete() }
        val request = work.resolve("request-$id.json")
        val state = work.resolve("host-$id.json")
        val build = work.resolve("host-$id.build")
        val bundleKey = hostDirectory(work, hostPlatform(id)).resolve("app.stamp").readText()
        val started = System.nanoTime()
        var pid = hostPid(state)?.takeIf { build.exists() && build.readText() == bundleKey && isAlive(it) }
        // Written in one move: the host polls the file and must never read half of it.
        val tmp = work.resolve("request-$id.json.tmp")
        tmp.writeText(
            JsonOutput.toJson(
                mapOf(
                    "seq" to seq,
                    "response" to response.path,
                    "output" to out.path,
                    "jobs" to jobs.map { it.toRequest() },
                    "batchSize" to batchSize,
                    "settleMilliseconds" to settleMilliseconds.get(),
                    "interactive" to false,
                    "claims" to claims?.path,
                ),
            ),
        )
        java.nio.file.Files.move(tmp.toPath(), request.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)

        val nothing = Run(completed = true, begun = emptyList(), done = emptyList(), errors = emptyList(), output = "")
        if (pid == null) {
            val log = work.resolve("host-$id.log")
            // One that the last render didn't wait for can still be on its way.
            var process = starting(id, work)?.takeIf { build.exists() && build.readText() == bundleKey }
            if (process == null) {
                stopHost(id, work)
                val idle = if (SHARER in id) mapOf("COMPOSE_SWIFTUI_PREVIEW_IDLE" to "$SHARER_IDLE_SECONDS") else emptyMap()
                process = start(id, app, work, mapOf("COMPOSE_SWIFTUI_PREVIEW_REQUEST" to request.path, "COMPOSE_SWIFTUI_PREVIEW_STATE" to state.path) + idle, log).toHandle()
                build.writeText(bundleKey)
                startingFile(id, work).writeText("${process.pid()}")
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
            while (pid == null && System.nanoTime() < deadline && process.isAlive) {
                if (allTaken()) return nothing
                Thread.sleep(POLL_MILLISECONDS)
                pid = hostPid(state)
            }
            startingFile(id, work).delete()
            pid ?: throw HostNotStarted("Compose SwiftUI: the preview host didn't start:\n${runCatching { log.readText() }.getOrDefault("").takeLast(4000)}")
            logger.info("Compose SwiftUI: host launched in ${(System.nanoTime() - started) / 1_000_000} ms")
        }

        val begun = ArrayList<String>()
        val done = ArrayList<Map<String, Any?>>()
        val errors = ArrayList<Map<String, Any?>>()
        var completed = false
        val output = StringBuilder()
        val slurper = JsonSlurper()
        val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(LAUNCH_TIMEOUT_MINUTES)
        var read = 0L
        var partial = ""
        var progressAt = System.nanoTime()
        var stalled = false
        fun drain() {
            if (!response.exists()) return
            java.io.RandomAccessFile(response, "r").use { file ->
                if (file.length() <= read) return
                file.seek(read)
                val bytes = ByteArray((file.length() - read).toInt())
                file.readFully(bytes)
                read += bytes.size
                progressAt = System.nanoTime()
                val text = partial + String(bytes)
                val lines = text.split('\n')
                partial = lines.last()
                for (line in lines.dropLast(1)) {
                    output.appendLine(line)
                    logger.info(line)
                    when {
                        line.startsWith("CSUI-BEGIN ") -> begun += line.removePrefix("CSUI-BEGIN ")
                        line.startsWith("CSUI-DONE ") -> done += slurper.parseText(line.removePrefix("CSUI-DONE ")) as Map<String, Any?>
                        line.startsWith("CSUI-ERROR ") -> line.removePrefix("CSUI-ERROR ").split(' ', limit = 2).let {
                            errors += mapOf("key" to it[0], "id" to it[0].substringBefore('~').substringBefore('#'), "error" to it.getOrElse(1) { "" }.replace("\\n", "\n"))
                        }
                        line == "CSUI-END" -> completed = true
                    }
                }
            }
        }
        while (!completed) {
            drain()
            if (completed) break
            if (output.isEmpty() && allTaken()) return nothing
            if (!isAlive(pid)) {
                Thread.sleep(100)
                drain()
                break
            }
            // A preview blocking the main thread: killed, then found like a crash.
            val patience = if (batchSize == 1) ALONE_STALL_SECONDS else STALL_SECONDS
            if (System.nanoTime() - progressAt > TimeUnit.SECONDS.toNanos(patience)) {
                logger.warn("Compose SwiftUI: no progress for $patience s: stopping the preview host")
                stopHost(id, work)
                stalled = true
                drain()
                break
            }
            if (System.nanoTime() > deadline) {
                throw GradleException("Compose SwiftUI: rendering timed out after $LAUNCH_TIMEOUT_MINUTES minutes (a preview blocks the main thread?)")
            }
            Thread.sleep(POLL_MILLISECONDS)
        }
        if (partial.isNotEmpty()) output.appendLine(partial)
        logger.info("Compose SwiftUI: host rendered in ${(System.nanoTime() - started) / 1_000_000} ms")
        return Run(completed, begun, done, errors, output.toString(), stalled)
    }

    /**
     * Starts [app] on the host [id] with the variables [environment]: in the background, or in a [window].
     *
     * A child of Gradle, not started with `open`: an app launched by LaunchServices is its own "responsible process" for
     * privacy checks, and blocks on a permission prompt when the project is on an external volume or in a protected folder
     * (Documents, Desktop). A child shares Gradle's access, and outlives the build.
     */
    private fun start(id: String, app: File, work: File, environment: Map<String, String>, log: File, window: Boolean = false): Process {
        val mac = hostPlatform(id) == HostPlatform.MAC
        val command = if (mac) {
            listOf(app.resolve("Contents/MacOS/$HOST_NAME").path)
        } else {
            timed("simulator") { MacSimulator.install() }.command(app, MacSimulator.device(id.substringBefore(SHARER))) + listOf("--data", work.resolve("data/$id").path) + environment.flatMap { (k, v) -> listOf("--env", "$k=$v") } +
                if (window) emptyList() else listOf("--headless", "--env", "COMPOSE_SWIFTUI_SIMULATOR_OFFSCREEN=1")
        }
        return ProcessBuilder(command)
            .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
            .redirectErrorStream(true)
            .redirectOutput(log)
            .apply { if (mac) environment().putAll(environment) }
            .start()
    }

    /** Kills the rendering host [id], if running. */
    private fun stopHost(id: String, work: File) = stopHosts(listOf(id), work)

    private fun stopHosts(ids: List<String>, work: File) {
        val stopping = ids.mapNotNull { hostPid(work.resolve("host-$it.json")) }.mapNotNull { ProcessHandle.of(it).orElse(null) }
        stopping.forEach { it.destroyForcibly() }
        // Not `onExit()`: Java only looks every 300 ms at a process that isn't its child.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (stopping.any { it.isAlive }) {
            if (System.nanoTime() > deadline) throw GradleException("Compose SwiftUI: the preview host ${stopping.first { it.isAlive }.pid()} doesn't stop")
            Thread.sleep(2)
        }
        for (id in ids) {
            work.resolve("host-$id.json").delete()
            starting(id, work)?.destroy()
            startingFile(id, work).delete()
        }
    }

    private fun startingFile(id: String, work: File) = work.resolve("host-$id.starting")

    /** The process of the host [id] that has been started and is not up yet. */
    private fun starting(id: String, work: File): ProcessHandle? {
        val pid = runCatching { startingFile(id, work).readText().trim().toLong() }.getOrNull() ?: return null
        // The number can be another program's since.
        return ProcessHandle.of(pid).orElse(null)?.takeIf { it.isAlive && it.info().command().orElse("").substringAfterLast('/') in setOf("SimulatorHost", HOST_NAME) }
    }

    private fun hostPid(state: File): Long? =
        runCatching { Regex("""\d+""").find(state.readText())?.value?.toLong() }.getOrNull()

    /** Where the previews of [deviceName] (a `device` argument, else `previewDevice`) render. */
    private fun platformOf(deviceName: String) = when {
        deviceName.equals(MAC_HOST, ignoreCase = true) -> HostPlatform.MAC
        deviceName.isEmpty() && !frameworkDirectory.isPresent && macFrameworkDirectory.isPresent -> HostPlatform.MAC
        else -> HostPlatform.IOS
    }

    /** The host of the previews of the device [name] (null: the default one), in the names of its files and for the IDE. */
    private fun hostId(name: String?) = if (platformOf(name.orEmpty()) == HostPlatform.MAC) MAC_HOST else fileName(MacSimulator.device(name ?: device.orNull))

    private fun hostPlatform(id: String) = if (id.substringBefore(SHARER) == MAC_HOST) HostPlatform.MAC else HostPlatform.IOS

    private fun hasFramework(platform: HostPlatform) = when (platform) {
        HostPlatform.IOS -> frameworkDirectory.isPresent
        HostPlatform.MAC -> macFrameworkDirectory.isPresent
    }

    /** The debug framework of [platform], or why the module has none. */
    private fun framework(platform: HostPlatform): HostFramework = when (platform) {
        HostPlatform.IOS -> frameworkDirectory.orNull?.let {
            HostFramework(it.asFile, frameworkName.get(), staticFramework.get(), linkerOpts.get(), composeResources.files, assetCatalogs.files)
        } ?: throw GradleException(
            "Compose SwiftUI: previews on the iOS simulator need the `$iosTargetName()` target with a framework binary: " +
                "add it, or render them on the Mac with `device = \"mac\"` (or `previewDevice.set(\"mac\")`).",
        )
        HostPlatform.MAC -> macFrameworkDirectory.orNull?.let {
            HostFramework(it.asFile, macFrameworkName.get(), macStaticFramework.get(), macLinkerOpts.get(), macComposeResources.files, assetCatalogs.files)
        } ?: throw GradleException(
            "Compose SwiftUI: previews on the Mac need the `$macTargetName()` target with a framework binary. The plugin " +
                "links it when a preview says `device = \"mac\"`, `previewDevice` is \"mac\", or the module has no iOS simulator target.",
        )
    }

    private val arm64 get() = System.getProperty("os.arch") == "aarch64"
    private val iosTargetName get() = if (arm64) "iosSimulatorArm64" else "iosX64"
    private val macTargetName get() = if (arm64) "macosArm64" else "macosX64"

    /** Build files of the host app of [platform]: the iOS one at the root of the work directory, as before the Mac. */
    private fun hostDirectory(work: File, platform: HostPlatform) =
        if (platform == HostPlatform.MAC) work.resolve("mac").apply { mkdirs() } else work

    private fun hostApp(work: File, platform: HostPlatform) = hostDirectory(work, platform).resolve("$HOST_NAME.app")

    private fun isAlive(pid: Long) = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

    /** The Kotlin exception (or the end of the output) of a crashed preview. */
    private fun crashMessage(output: String): String {
        val lines = output.lines().filterNot { it.startsWith("CSUI-") }
        val start = lines.indexOfFirst { "Uncaught Kotlin exception" in it || "Fatal error" in it || "Terminating app" in it }
        return (if (start >= 0) lines.drop(start) else lines.takeLast(40)).joinToString("\n").trim()
            .ifEmpty { "The preview crashed the host app" }.take(8000)
    }

    /**
     * Merges [results] into `results.json`: previews rendered before and not this time keep their image, previews
     * gone from the sources are dropped with their images.
     */
    @Suppress("UNCHECKED_CAST")
    private fun writeResults(out: File, manifest: List<ManifestPreview>, rendered: Set<String>, results: List<Map<String, Any?>>) {
        val file = out.resolve(RESULTS_FILE_NAME)
        val previous = previousResults(out)
        val previews = manifest.associateBy { it.id }
        val kept = previous.filter { it["id"] in previews && it["id"] !in rendered }
        val variants = manifest.flatMap { p -> p.variants.map { (it["key"] as String) to Pair(p, it) } }.toMap()
        val fresh = results.map { result ->
            val (preview, variant) = variants[(result["key"] as String).substringBefore('#')] ?: (previews[result["id"]] to null)
            mapOf(
                "key" to result["key"],
                "id" to result["id"],
                "title" to (result["title"] ?: variant?.get("title") ?: result["id"]),
                "group" to (variant?.get("group") ?: ""),
                "source" to preview?.source.orEmpty(),
                "device" to result["device"],
                "file" to result["file"],
                "width" to result["width"],
                "height" to result["height"],
                "milliseconds" to result["milliseconds"],
                "error" to result["error"],
                "crashed" to (result["crashed"] == true),
            )
        }
        val all = kept + fresh
        val images = all.mapNotNull { it["file"] as? String }.toSet()
        out.listFiles { f ->
            (f.extension == "png" && f.name !in images) ||
                (f.name.endsWith(".layout.json") && f.name.removeSuffix(".layout.json") + ".png" !in images) ||
                (f.name.endsWith(".tree.txt") && f.name.removeSuffix(".tree.txt") + ".png" !in images)
        }?.forEach { it.delete() }
        file.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(mapOf("previews" to all))))
    }

    @Suppress("UNCHECKED_CAST")
    private fun previousResults(out: File): List<Map<String, Any?>> = out.resolve(RESULTS_FILE_NAME).takeIf { it.isFile }
        ?.let { runCatching { (JsonSlurper().parse(it) as Map<String, Any?>)["previews"] as List<Map<String, Any?>> }.getOrNull() }
        .orEmpty()

    /** Opens the preview [key] (`<variant key>` or `<variant key>#<parameter index>`) live in a window. */
    private fun openInteractive(manifest: List<ManifestPreview>, key: String, work: File) {
        val jobs = manifest.flatMap { it.jobs() }
        val base = key.substringBefore('#')
        // A bare qualified name opens the first variant of the preview.
        val job = jobs.firstOrNull { it.key == base } ?: jobs.firstOrNull { it.id == base }
            ?: throw GradleException("Compose SwiftUI: no preview $key")
        val index = key.substringAfter('#', "").toIntOrNull() ?: -1
        val platform = platformOf(job.device.ifEmpty { device.orNull.orEmpty() })
        val app = timed("host app") { buildHostApp(work, platform) }
        val id = hostId(job.device.ifEmpty { device.orNull })
        val request = work.resolve("interactive-$id.json")
        request.writeText(
            JsonOutput.toJson(
                mapOf(
                    "seq" to 0, "response" to "/dev/null", "output" to work.path, "jobs" to listOf(job.toRequest(index)),
                    "batchSize" to 1, "settleMilliseconds" to 0, "interactive" to true,
                ),
            ),
        )
        // Replaces the rendering host, which the next render launches again.
        stopHost(id, work)
        start(id, app, work, mapOf("COMPOSE_SWIFTUI_PREVIEW_REQUEST" to request.path), work.resolve("interactive-$id.log"), window = true)
        logger.lifecycle("Compose SwiftUI: ${job.variant["title"]} is running ${if (platform == HostPlatform.MAC) "on the Mac" else "on $id"}")
    }

    /** The debug framework a host app links, and what goes with it. */
    private class HostFramework(
        val directory: File,
        val name: String,
        val static: Boolean,
        val linkerOpts: List<String>,
        val resources: Set<File>,
        val assetCatalogs: Set<File>,
    )

    private fun buildHostApp(work: File, platform: HostPlatform): File {
        val mac = platform == HostPlatform.MAC
        val dir = hostDirectory(work, platform)
        val inputs = framework(platform)
        val src = dir.resolve("src")
        val framework = inputs.directory
        val app = hostApp(work, platform)
        // A Mac app keeps its files in Contents; an iOS app at its root.
        val contents = if (mac) app.resolve("Contents") else app
        val sdk = timed("host app: SDK") { exec("xcrun", "--sdk", if (mac) "macosx" else "iphonesimulator", "--show-sdk-path").trim() }
        val arch = if (arm64) "arm64" else "x86_64"
        val triple = if (mac) "$arch-apple-macos14.0" else "$arch-apple-ios17.0-simulator"
        val common = arrayOf("-target", triple, "-sdk", sdk, "-F", framework.parentFile.path)

        // The host's Swift code only uses the renderer, the runtime classes and `ComposeSwiftUIPreviews.host`, whose
        // ObjC names only change with the library version: compile it once, not on every change to the app's API.
        val sources = buildList {
            // The frameworks of the others would only make the app slower to compile and to start.
            val listed = RendererResources.files().filter { it.startsWith(INTEGRATIONS) && it.removePrefix(INTEGRATIONS).removeSuffix(".swift") in integrations.get() }
            RendererResources.files().filter { (!it.startsWith(INTEGRATIONS) || it in listed) && it != IntegrationsRegistration.FILE }.forEach { add(it to RendererResources.read(it)) }
            add(IntegrationsRegistration.FILE to IntegrationsRegistration.swift(listed.map { it.removePrefix(INTEGRATIONS).removeSuffix(".swift") to RendererResources.read(it).decodeToString() }).toByteArray())
            add("KotlinModule.swift" to "@_exported import ${inputs.name}\n".toByteArray())
            RendererResources.previewHost().forEach { (name, text) -> add(name to text.toByteArray()) }
        }
        val key = sha256(sources.map { it.second } + listOf(sdk, inputs.name, rendererVersion, triple).map { it.toByteArray() } + timed("host app: names") { exportedNames(framework, sources) })
        val objectFile = dir.resolve("host-$key.o")
        if (!objectFile.exists()) {
            src.deleteRecursively()
            sources.forEach { (rel, bytes) -> src.resolve(rel).apply { parentFile.mkdirs() }.writeBytes(bytes) }
            dir.listFiles { f -> f.name.startsWith("host-") && f.extension == "o" }?.forEach { it.delete() }
            logger.lifecycle("Compose SwiftUI: compiling the preview host (once per library version)")
            exec(
                "xcrun", "swiftc", "-c", "-wmo", "-parse-as-library", "-swift-version", "5", "-Onone", *common,
                "-module-name", HOST_NAME, "-o", objectFile.path,
                *src.walkTopDown().filter { it.extension == "swift" }.sorted().map { it.path }.toList().toTypedArray(),
                timeoutMinutes = 15,
            )
        }

        // A static framework is part of the executable: relink when it changes. A dynamic one is loaded at run time:
        // the app is linked once, and only the copy of the framework in the bundle is replaced.
        val binary = framework.resolve(inputs.name)
        val static = inputs.static
        val linkKey = sha256(
            listOf(key, if (static) binary.stamp() else "", inputs.linkerOpts.joinToString(" "), static.toString()).map { it.toByteArray() },
        )
        val resources = inputs.resources.filter { it.isDirectory }
        val catalogs = inputs.assetCatalogs.filter { it.isDirectory }.sortedBy { it.path }
        val bundleId = (if (mac) "$BUNDLE_ID.mac." else "$BUNDLE_ID.") + sha256(listOf(work.canonicalPath.toByteArray()))
        val bundleKey = sha256(
            listOf(linkKey, binary.stamp(), bundleId).map { it.toByteArray() } +
                (resources + catalogs).flatMap { dir -> dir.walkTopDown().filter { it.isFile }.map { it.stamp().toByteArray() } },
        )
        val linkStamp = dir.resolve("link.stamp")
        val bundleStamp = dir.resolve("app.stamp")
        val executable = if (mac) contents.resolve("MacOS/$HOST_NAME") else app.resolve(HOST_NAME)
        if (executable.exists() && bundleStamp.exists() && bundleStamp.readText() == bundleKey) return app

        // The hosts run from this bundle: never change it under them.
        work.listFiles { file -> file.name.startsWith("host-") && file.extension in setOf("json", "starting") }.orEmpty()
            .map { it.name.removePrefix("host-").substringBeforeLast('.') }.distinct()
            .filter { hostPlatform(it) == platform }
            .let { timed("host app: stop") { stopHosts(it, work) } }
        if (!executable.exists() || !linkStamp.exists() || linkStamp.readText() != linkKey) {
            app.deleteRecursively()
            executable.parentFile.mkdirs()
            try {
                timed("host app: link") { exec(
                    "xcrun", "swiftc", *common, objectFile.path, "-framework", inputs.name, "-lc++",
                    // system libraries that common KMP libraries link through the app (SQLDelight: sqlite3)
                    "-lsqlite3", "-lz",
                    "-Xlinker", "-rpath", "-Xlinker", if (mac) "@executable_path/../Frameworks" else "@executable_path/Frameworks",
                    "-o", executable.path,
                    // Like Xcode's default DEAD_CODE_STRIPPING: unused C interop wrappers must not need their symbols.
                    "-Xlinker", "-dead_strip",
                    *inputs.linkerOpts.flatMap { listOf("-Xlinker", it) }.toTypedArray(),
                ) }
            } catch (e: GradleException) {
                if ("Undefined symbols" !in e.message.orEmpty()) throw e
                throw GradleException(
                    "Compose SwiftUI: the preview host doesn't get the app's Xcode linker flags (OTHER_LDFLAGS). Declare " +
                        "the libraries the framework needs on it, e.g. `binaries.framework { linkerOpts(\"-lsqlite3\") }` " +
                        "for SQLDelight.\n${e.message}",
                )
            }
            linkStamp.writeText(linkKey)
        }
        // Where Compose Multiplatform looks them up: the bundle's resource directory.
        val composeResourcesDir = (if (mac) contents.resolve("Resources") else app).resolve("compose-resources")
        composeResourcesDir.deleteRecursively()
        resources.forEach { it.copyRecursively(composeResourcesDir, overwrite = true) }
        if (catalogs.isNotEmpty()) compileAssetCatalogs(catalogs, if (mac) contents.resolve("Resources") else app, mac, dir)
        if (!static) {
            contents.resolve("Frameworks").deleteRecursively()
            // ditto keeps the symbolic links of a macOS framework (Versions/Current), which codesign requires.
            exec("ditto", framework.path, contents.resolve("Frameworks/${framework.name}").path)
        }
        contents.resolve("Info.plist").writeText(if (mac) macInfoPlist(bundleId) else infoPlist(bundleId))
        timed("host app: sign") { exec("codesign", "--force", "--deep", "--sign", "-", app.path) }
        bundleStamp.writeText(bundleKey)
        return app
    }

    /**
     * Compiles the app's asset [catalogs] into `Assets.car` in [resources], as Xcode does for the app: `Color("Name")`
     * and `Image("name")` find them in the host's main bundle.
     */
    private fun compileAssetCatalogs(catalogs: List<File>, resources: File, mac: Boolean, dir: File) {
        resources.mkdirs()
        val partialInfoPlist = dir.resolve("assets-info.plist")
        val platform = if (mac) {
            arrayOf("--platform", "macosx", "--minimum-deployment-target", "14.0")
        } else {
            arrayOf("--platform", "iphonesimulator", "--minimum-deployment-target", "17.0", "--target-device", "iphone", "--target-device", "ipad")
        }
        exec(
            "xcrun", "actool", "--compile", resources.path, *platform,
            "--output-partial-info-plist", partialInfoPlist.path, "--output-format", "human-readable-text",
            "--errors", "--warnings", *catalogs.map { it.path }.toTypedArray(),
        )
    }

    /**
     * ObjC names of the framework that the host's Swift code mentions: a change (e.g. an app class taking the name of
     * a runtime class) recompiles the host. Other API changes of the app don't.
     */
    private fun exportedNames(framework: File, sources: List<Pair<String, ByteArray>>): List<ByteArray> {
        val identifiers = sources.flatMapTo(HashSet()) { Regex("""\b[A-Z]\w+""").findAll(String(it.second)).map { m -> m.value } }
        val swiftName = Regex("""swift_name\("(\w+)"\)\)\)\s*\n?\s*@(?:interface|protocol)\s+(\w+)""")
        return framework.resolve("Headers").walkTopDown().filter { it.isFile }.sorted()
            .flatMap { header -> swiftName.findAll(header.readText()).map { it.groupValues[1] + "=" + it.groupValues[2] } }
            .filter { it.substringBefore('=') in identifiers }
            .sorted()
            .map { it.toByteArray() }
            .toList()
    }

    private fun File.stamp() = "$path:${length()}:${lastModified()}"

    private fun <T> timed(step: String, block: () -> T): T {
        val start = System.nanoTime()
        return block().also { logger.info("Compose SwiftUI: $step took ${(System.nanoTime() - start) / 1_000_000} ms") }
    }

    private fun sha256(parts: List<ByteArray>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        parts.forEach(digest::update)
        return digest.digest().joinToString("") { "%02x".format(it) }.take(16)
    }

    private fun exec(
        vararg command: String,
        environment: Map<String, String> = emptyMap(),
        timeoutMinutes: Long = 2,
    ): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true)
            .apply { environment().putAll(environment) }
            .start()
        // Read before waiting, so a full pipe never blocks the process.
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(timeoutMinutes, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            throw GradleException("Compose SwiftUI: timed out: ${command.joinToString(" ")}")
        }
        if (process.exitValue() != 0) {
            throw GradleException("Compose SwiftUI: `${command.take(3).joinToString(" ")}` failed:\n$output")
        }
        logger.info(output)
        return output
    }

    internal companion object {
        /** Read by the IntelliJ plugin. */
        const val RESULTS_FILE_NAME = "results.json"

        /** The last render for agents: images, component trees, UI checks, comparisons. */
        const val REPORT_FILE_NAME = "report.md"

        /** Host of each device name of the last render (`""`: the default one), read by the IntelliJ plugin. */
        const val DEVICES_FILE_NAME = "devices.json"

        /** `{"previews": [qualified names], "interactive": key}`, written by the IntelliJ plugin before each render. */
        const val IDE_REQUEST_FILE_NAME = "ide-request.json"
        const val HOST_NAME = "ComposeSwiftUIPreviewHost"

        /** The `device` of previews rendered on this Mac, and the name of its host in place of a device. */
        const val MAC_HOST = "mac"
        const val BUNDLE_ID = "dev.nucleusframework.composeswiftui.previewhost"

        private const val INTEGRATIONS = "integrations/"

        /** Previews composed at once by a host, each in its own window; and by each of several. */
        const val BATCH_SIZE = 24
        const val SHARED_BATCH_SIZE = 12

        /** Between the name of a host and the number of another one that shares its previews: `iPhone-17_2`. */
        const val SHARER = "_"
        const val SHARER_IDLE_SECONDS = 5 * 60
        const val POLL_MILLISECONDS = 5L

        /**
         * How many hosts render [previews]: each has its own main thread to lay them out, and takes about 200 MB. Beyond three
         * there is little left to gain, and the Mac is also used for something else.
         */
        fun hostCount(previews: Int, processors: Int) = (previews / 12).coerceAtMost(processors / 3).coerceIn(1, 3)

        const val LAUNCH_TIMEOUT_MINUTES = 5L

        /** Longest time without a rendered preview before the host is considered blocked. */
        const val STALL_SECONDS = 30L

        /** The same for a suspect rendered alone. */
        const val ALONE_STALL_SECONDS = 10L
        fun infoPlist(bundleId: String) = """
            |<?xml version="1.0" encoding="UTF-8"?>
            |<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            |<plist version="1.0">
            |<dict>
            |    <key>CFBundleIdentifier</key><string>$bundleId</string>
            |    <key>CFBundleExecutable</key><string>$HOST_NAME</string>
            |    <key>CFBundleName</key><string>Previews</string>
            |    <key>CFBundlePackageType</key><string>APPL</string>
            |    <key>CFBundleVersion</key><string>1</string>
            |    <key>CFBundleShortVersionString</key><string>1.0</string>
            |    <key>CFBundleSupportedPlatforms</key><array><string>iPhoneSimulator</string></array>
            |    <key>MinimumOSVersion</key><string>17.0</string>
            |    <key>UIDeviceFamily</key><array><integer>1</integer><integer>2</integer></array>
            |    <key>UILaunchScreen</key><dict/>
            |    <key>CADisableMinimumFrameDurationOnPhone</key><true/>
            |</dict>
            |</plist>
            |""".trimMargin()

        /** A background app (`LSUIElement`): no Dock icon, and it never takes the focus while rendering. */
        fun macInfoPlist(bundleId: String) = """
            |<?xml version="1.0" encoding="UTF-8"?>
            |<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            |<plist version="1.0">
            |<dict>
            |    <key>CFBundleIdentifier</key><string>$bundleId</string>
            |    <key>CFBundleExecutable</key><string>$HOST_NAME</string>
            |    <key>CFBundleName</key><string>Previews</string>
            |    <key>CFBundlePackageType</key><string>APPL</string>
            |    <key>CFBundleVersion</key><string>1</string>
            |    <key>CFBundleShortVersionString</key><string>1.0</string>
            |    <key>CFBundleSupportedPlatforms</key><array><string>MacOSX</string></array>
            |    <key>LSMinimumSystemVersion</key><string>14.0</string>
            |    <key>LSUIElement</key><true/>
            |    <key>NSHighResolutionCapable</key><true/>
            |    <key>NSPrincipalClass</key><string>NSApplication</string>
            |</dict>
            |</plist>
            |""".trimMargin()
    }
}

/** Where a preview host runs. */
internal enum class HostPlatform { IOS, MAC }

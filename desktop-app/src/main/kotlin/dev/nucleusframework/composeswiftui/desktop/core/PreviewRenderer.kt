package dev.nucleusframework.composeswiftui.desktop.core

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

interface PreviewRenderListener {
    fun renderingStarted(module: PreviewModule, ids: Set<String>) {}
    fun renderingProgress(module: PreviewModule, step: String) {}
    fun renderingFinished(module: PreviewModule, ids: Set<String>, outcome: RenderOutcome) {}
    fun logLine(module: PreviewModule, line: String) {}
}

/**
 * Coordinates preview rendering per module: at most one Gradle render runs per module at a time,
 * overlapping requests coalesce, and unchanged builds re-render instantly on the running host.
 */
class PreviewRenderer(private val gradle: GradleRunner = GradleRunner()) {
    private class State {
        var running: Set<String>? = null
        var startedAt = 0L
        var callbacks = ArrayList<(RenderOutcome) -> Unit>()
        var pending: MutableSet<String>? = null
        var pendingCallbacks = ArrayList<(RenderOutcome) -> Unit>()
    }

    private val states = HashMap<PreviewModule, State>()
    private val codeChangedAt = ConcurrentHashMap<String, Long>()
    private val builtAt = ConcurrentHashMap<PreviewModule, Long>()
    private val withoutConfigurationCache = Collections.newSetFromMap(ConcurrentHashMap<PreviewModule, Boolean>())
    private val listeners = CopyOnWriteArrayList<PreviewRenderListener>()
    private val pool = Executors.newCachedThreadPool { Thread(it, "CSUI-Render").apply { isDaemon = true } }

    fun addListener(listener: PreviewRenderListener) {
        listeners += listener
    }

    fun removeListener(listener: PreviewRenderListener) {
        listeners -= listener
    }

    fun markCodeChanged(path: String) {
        val now = System.currentTimeMillis()
        val roots = (codeChangedAt.keys + synchronized(this) { states.keys.map { it.rootProjectPath } }).toSet()
        roots.filter { path.startsWith(it) }.forEach { codeChangedAt[it] = now }
        // Also record the project dir if no root matched yet.
        if (roots.none { path.startsWith(it) }) {
            codeChangedAt[File(path).parent ?: path] = now
        }
    }

    fun lastBuiltAt(module: PreviewModule): Long = builtAt[module] ?: 0L

    fun isRendering(module: PreviewModule): Boolean = synchronized(this) { states[module]?.running != null }

    fun render(module: PreviewModule, ids: Set<String>, forceBuild: Boolean = false, then: ((RenderOutcome) -> Unit)? = null) {
        synchronized(this) {
            val state = states.getOrPut(module) { State() }
            if (state.running != null) {
                then?.let { state.pendingCallbacks += it }
                val pending = state.pending
                state.pending = when {
                    pending == null -> ids.toMutableSet()
                    pending.isEmpty() || ids.isEmpty() -> mutableSetOf()
                    else -> pending.apply { addAll(ids) }
                }
                return
            }
            state.running = ids
            state.startedAt = System.currentTimeMillis()
            then?.let { state.callbacks += it }
            codeChangedAt.putIfAbsent(module.rootProjectPath, 0L)
        }
        DesktopLog.info("Rendering ${ids.ifEmpty { setOf("all") }} of ${module.gradlePath}")
        listeners.forEach { it.renderingStarted(module, ids) }
        val started = System.nanoTime()
        val code = codeChangedAt[module.rootProjectPath] ?: Long.MAX_VALUE
        val built = builtAt[module] ?: Long.MIN_VALUE
        if (!forceBuild && code < built && ids.isNotEmpty()) {
            listeners.forEach { it.renderingProgress(module, "Rendering on the simulator or Mac…") }
            pool.execute {
                val done = PreviewHostClient(module).render(ids, emptyList(), SettingsStore.current.settleMs)
                if (done) {
                    finished(module, ids, RenderOutcome(true, emptyList(), (System.nanoTime() - started) / 1_000_000, built = false))
                } else {
                    build(module, ids, started)
                }
            }
            return
        }
        build(module, ids, started)
    }

    private fun build(module: PreviewModule, ids: Set<String>, started: Long) {
        val buildStart = System.currentTimeMillis()
        writeRequest(module, ids, interactive = null)
        listeners.forEach { it.renderingProgress(module, "Starting Gradle…") }
        val progress = { taskPath: String ->
            listeners.forEach { it.logLine(module, "> Task $taskPath") }
            val step = when {
                ":compileKotlin" in taskPath -> "Compiling Kotlin…"
                ":link" in taskPath -> "Linking the framework…"
                ":renderComposeSwiftUIPreviews" in taskPath -> "Rendering on the simulator or Mac…"
                else -> null
            }
            if (step != null) listeners.forEach { it.renderingProgress(module, step) }
        }
        runGradle(module, progress) { success, output ->
            if (success) builtAt[module] = buildStart
            val outcome = RenderOutcome(success, if (success) emptyList() else problems(output), (System.nanoTime() - started) / 1_000_000)
            finished(module, ids, outcome)
        }
    }

    private fun runGradle(module: PreviewModule, progress: (String) -> Unit, done: (Boolean, String) -> Unit) {
        val arguments = properties(module)
        gradle.run(module, "renderComposeSwiftUIPreviews", arguments, progress) { success, output ->
            if (!success && "--configuration-cache" in arguments && "configuration cache" in output.lowercase()) {
                withoutConfigurationCache += module
                gradle.run(module, "renderComposeSwiftUIPreviews", properties(module), progress, done)
            } else {
                done(success, output)
            }
        }
    }

    fun runInteractive(module: PreviewModule, key: String, onDone: (Boolean, String) -> Unit = { _, _ -> }) {
        writeRequest(module, setOf(key.substringBefore('~').substringBefore('#')), interactive = key)
        runGradle(module, {}, onDone)
    }

    fun runTasks(
        rootProjectPath: String,
        tasks: List<String>,
        arguments: List<String>,
        progress: (String) -> Unit,
        done: (Boolean, String) -> Unit,
    ) = gradle.runTasks(rootProjectPath, tasks, arguments, progress, done)

    private fun properties(module: PreviewModule): List<String> = buildList {
        val settings = SettingsStore.current
        if (settings.incrementalNative) add("-Pkotlin.incremental.native=true")
        add("-PcomposeSwiftUI.previewSettleMs=${settings.settleMs}")
        if (settings.configurationCache && module !in withoutConfigurationCache) {
            add("--configuration-cache")
            add("-Dorg.gradle.configuration-cache.problems=warn")
        }
    }

    private fun writeRequest(module: PreviewModule, ids: Set<String>, interactive: String?) {
        val request = JsonObject().apply {
            add("previews", JsonArray().apply { ids.sorted().forEach(::add) })
            interactive?.let { addProperty("interactive", it) }
        }
        File(module.moduleDir, "build/composeSwiftUI/previewHost").apply { mkdirs() }
            .resolve("ide-request.json").writeText(request.toString())
    }

    private fun finished(module: PreviewModule, ids: Set<String>, outcome: RenderOutcome) {
        DesktopLog.info("Rendered ${module.gradlePath}: success=${outcome.success} in ${outcome.milliseconds} ms")
        val (again, callbacks, nextCallbacks) = synchronized(this) {
            val state = states.getValue(module)
            val ran = state.running.orEmpty()
            state.running = null
            val callbacks = state.callbacks.also { state.callbacks = ArrayList() }
            val next = state.pendingCallbacks.also { state.pendingCallbacks = ArrayList() }
            val pending = state.pending.also { state.pending = null }
            val covered = pending != null && (ran.isEmpty() || (pending.isNotEmpty() && ran.containsAll(pending)))
            val unchanged = (codeChangedAt[module.rootProjectPath] ?: Long.MAX_VALUE) < state.startedAt
            if (outcome.success && covered && unchanged) {
                Triple(null, callbacks + next, ArrayList())
            } else {
                Triple(pending, callbacks, next)
            }
        }
        listeners.forEach { it.renderingFinished(module, ids, outcome) }
        callbacks.forEach { it(outcome) }
        if (again != null) {
            render(module, again) { o -> nextCallbacks.forEach { it(o) } }
        }
    }

    companion object {
        private val kotlinError = Regex("""^e: (?:file://)?(.+?\.kts?):(\d+):(\d+):? (.*)$""")

        /** Kotlin compiler errors of the output, else Gradle's "What went wrong" explanation. */
        fun problems(output: String): List<BuildProblem> {
            val lines = output.lines()
            val errors = lines.mapNotNull { line ->
                kotlinError.find(line.trim())?.destructured?.let { (path, row, column, message) ->
                    BuildProblem(message, path, row.toInt(), column.toInt())
                }
            }.distinct()
            if (errors.isNotEmpty()) return errors
            val start = lines.indexOfFirst { it.startsWith("* What went wrong:") }
            if (start >= 0) {
                val explanation = lines.drop(start + 1).takeWhile { !it.startsWith("* Try:") }
                    .joinToString("\n").trim().removePrefix(">").trim()
                if (explanation.isNotEmpty()) return listOf(BuildProblem(explanation))
            }
            return listOf(BuildProblem("The render failed:\n" + lines.filter { it.isNotBlank() }.takeLast(15).joinToString("\n")))
        }
    }
}

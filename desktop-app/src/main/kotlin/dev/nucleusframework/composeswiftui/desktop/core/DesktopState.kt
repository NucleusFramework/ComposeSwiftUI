package dev.nucleusframework.composeswiftui.desktop.core

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.nucleusframework.composeswiftui.desktop.devices.DeviceGateway
import dev.nucleusframework.composeswiftui.desktop.mcp.HttpMcpServer
import dev.nucleusframework.composeswiftui.desktop.mcp.McpDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import dev.nucleusframework.composeswiftui.simulator.OwnSimulator
import java.io.File
import java.util.concurrent.Executors

enum class StudioTab(val label: String) {
    PREVIEWS("Previews"),
    INTERACTIVE("Interactive"),
    SIMULATOR("iOS Simulator"),
    BUILDS("Builds & Run"),
    MCP("MCP Server"),
    SETTINGS("Settings"),
}

data class InteractiveTarget(
    val module: PreviewModule,
    val key: String,
    val title: String,
    val sourceFile: File? = null,
)

/** Central reactive state controller shared by the Nucleus Desktop UI and the embedded MCP server. */
class DesktopState : AutoCloseable {
    private val pool = Executors.newCachedThreadPool { Thread(it, "CSUI-State").apply { isDaemon = true } }
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    val renderer = PreviewRenderer()
    val iosRunner = IosAppRunner()

    private fun onUi(block: () -> Unit) {
        uiScope.launch { block() }
    }

    var settings by mutableStateOf(SettingsStore.current)
        private set

    var activeTab by mutableStateOf(StudioTab.PREVIEWS)
    var projectRoot by mutableStateOf<File?>(null)
        private set
    val modules = mutableStateListOf<PreviewModule>()
    val previewFiles = mutableStateListOf<File>()
    var selectedFile by mutableStateOf<File?>(null)
    var selectedModule by mutableStateOf<PreviewModule?>(null)
    var navigator by mutableStateOf<SourceNavigator?>(null)

    val renderedPreviews = mutableStateListOf<RenderedPreview>()
    val problems = mutableStateListOf<BuildProblem>()
    var isRendering by mutableStateOf(false)
    var renderStep by mutableStateOf("")
    var lastRenderSummary by mutableStateOf("")
    var isOutOfDate by mutableStateOf(false)
    var toastMessage by mutableStateOf<String?>(null)

    var selectedGroup by mutableStateOf<String?>(null)
    var searchQuery by mutableStateOf("")
    var zoom by mutableStateOf(0.65f)
    var galleryIndex by mutableStateOf(0)
    var showInspectorForKey by mutableStateOf<String?>(null)

    var interactiveTarget by mutableStateOf<InteractiveTarget?>(null)

    val buildLogs = mutableStateListOf<String>()
    val mcpLogs = mutableStateListOf<String>()
    var mcpUrl by mutableStateOf<String?>(null)
        private set
    var isRunningIosApp by mutableStateOf(false)

    val xcodeProjects = mutableStateListOf<File>()

    private var watcher: ProjectWatcher? = null
    private val lastFileTexts = HashMap<String, String>()

    val mcpDispatcher = McpDispatcher(
        renderer = renderer,
        defaultProjectProvider = { projectRoot },
        serverVersion = "dev",
        onActivity = { entry -> appendMcpLog(entry) },
    )
    val mcpServer = HttpMcpServer(mcpDispatcher)

    private val devices = DeviceGateway({ settings.devicesToken }, { projectRoot })
    var devicesUrl by mutableStateOf<String?>(null)
        private set

    private val renderListener = object : PreviewRenderListener {
        override fun renderingStarted(module: PreviewModule, ids: Set<String>) {
            onUi {
                isRendering = true
                renderStep = "Starting render…"
            }
            appendBuildLog("Rendering ${ids.ifEmpty { setOf("all") }} in ${module.gradlePath}…")
        }

        override fun renderingProgress(module: PreviewModule, step: String) {
            onUi { renderStep = step }
        }

        override fun logLine(module: PreviewModule, line: String) {
            appendBuildLog(line)
        }

        override fun renderingFinished(module: PreviewModule, ids: Set<String>, outcome: RenderOutcome) {
            onUi {
                isRendering = false
                renderStep = ""
                problems.clear()
                problems.addAll(outcome.problems)
                if (outcome.success) {
                    isOutOfDate = false
                    lastRenderSummary = "Rendered in ${outcome.milliseconds} ms" + if (outcome.built) "" else " (live host)"
                    selectedFile?.let { file ->
                        pool.execute {
                            runCatching {
                                val text = file.readText()
                                BuiltSources.save(module, file.path, text)
                                lastFileTexts[file.path] = text
                            }
                        }
                    }
                } else {
                    lastRenderSummary = "Build failed (${outcome.milliseconds} ms)"
                    outcome.problems.forEach { p -> appendBuildLog("ERROR: ${p.path ?: ""}:${p.line}: ${p.message}") }
                }
            }
            refreshResults()
        }
    }

    init {
        renderer.addListener(renderListener)
        applyMcpSettings()
        val initial = settings.lastProject.takeIf { it.isNotBlank() }?.let(::File)?.takeIf(File::isDirectory)
        if (initial != null) openProject(initial)
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        settings = SettingsStore.update(transform)
        applyMcpSettings()
    }

    fun applyMcpSettings() {
        mcpServer.applySettings(settings.mcpEnabled, settings.mcpPort)
        mcpUrl = mcpServer.url
        if (settings.devicesEnabled) devices.start(settings.devicesPort) else devices.close()
        devicesUrl = devices.url
    }

    fun openProject(dir: File) {
        val canonical = runCatching { dir.canonicalFile }.getOrDefault(dir)
        if (!canonical.isDirectory) {
            notify("Folder not found: ${dir.path}")
            return
        }
        watcher?.close()
        projectRoot = canonical
        settings = SettingsStore.rememberProject(canonical.path)
        navigator = SourceNavigator(canonical)
        rescanProject()
        watcher = ProjectWatcher(canonical) { file -> handleFileChanged(file) }
    }

    fun rescanProject() {
        val root = projectRoot ?: return
        pool.execute {
            val foundModules = PreviewFiles.discoverModules(root)
            val foundFiles = SourceScanner.findPreviewFiles(root)
            val foundXcode = PreviewAgent.discoverXcodeProjects(root)
            onUi {
                modules.clear()
                modules.addAll(foundModules)
                previewFiles.clear()
                previewFiles.addAll(foundFiles)
                xcodeProjects.clear()
                xcodeProjects.addAll(foundXcode)
                if (selectedFile == null || selectedFile !in foundFiles) {
                    selectedFile = foundFiles.firstOrNull()
                }
                updateSelectedModule()
                refreshResults()
            }
        }
    }

    fun selectFile(file: File) {
        selectedFile = file
        selectedGroup = null
        galleryIndex = 0
        updateSelectedModule()
        refreshResults()
    }

    private fun updateSelectedModule() {
        val root = projectRoot ?: return
        val file = selectedFile
        selectedModule = if (file != null) PreviewFiles.moduleForFile(root, file) else modules.firstOrNull()
        navigator = SourceNavigator(root, selectedModule)
    }

    fun refreshResults() {
        val module = selectedModule ?: run {
            onUi { renderedPreviews.clear() }
            return
        }
        val file = selectedFile?.canonicalPath
        val fileSnapshot = selectedFile
        pool.execute {
            val all = PreviewFiles.results(module)
            val filtered = if (file != null) {
                all.filter { p ->
                    p.source.isNotBlank() && runCatching { File(p.source).canonicalPath == file }.getOrDefault(false)
                }.ifEmpty {
                    val ids = PreviewFiles.manifestIds(module, file).toSet() +
                        (fileSnapshot?.let { SourceScanner.previews(it).map { f -> f.fqName } }.orEmpty())
                    all.filter { it.id in ids }
                }
            } else {
                all
            }
            val sorted = filtered.sortedWith(compareBy({ it.id }, { PreviewAgent.variantOrder(it.key) }))
            val layouts = sorted.mapNotNull { PreviewLayoutData.read(File(module.previewsDir, "${it.key}.layout.json")) }
            if (layouts.isNotEmpty()) navigator?.prefetch(layouts)
            onUi {
                renderedPreviews.clear()
                renderedPreviews.addAll(sorted)
            }
        }
    }

    fun renderSelectedFile(forceBuild: Boolean = false) {
        val module = selectedModule ?: return notify("Select a Kotlin file inside a Gradle module first.")
        val file = selectedFile ?: return notify("Select a preview file first.")
        val ids = (SourceScanner.previews(file).map { it.fqName } + PreviewFiles.manifestIds(module, file.path)).toSet()
        if (ids.isEmpty()) return notify("No @Preview found in ${file.name}")
        renderer.render(module, ids, forceBuild = forceBuild)
    }

    fun renderAllInModule(forceBuild: Boolean = false) {
        val module = selectedModule ?: modules.firstOrNull() ?: return notify("No module found in this project.")
        renderer.render(module, emptySet(), forceBuild = forceBuild)
    }

    fun renderSingle(preview: RenderedPreview) {
        val module = selectedModule ?: return
        renderer.render(module, setOf(preview.id))
    }

    fun startInteractive(preview: RenderedPreview) {
        val module = selectedModule ?: return
        val sourceFile = preview.source.takeIf { it.isNotBlank() }?.let(::File) ?: selectedFile
        interactiveTarget = InteractiveTarget(module, preview.key, preview.title, sourceFile)
        activeTab = StudioTab.INTERACTIVE
    }

    fun runPreviewOnDevice(preview: RenderedPreview) {
        val module = selectedModule ?: return
        notify("Launching ${preview.title} on simulator / Mac…")
        renderer.runInteractive(module, preview.key) { ok, output ->
            if (!ok) {
                appendBuildLog(output.takeLast(3000))
                notify("Run Preview failed — check Builds & Run logs.")
            } else {
                notify("Preview launched on device.")
            }
        }
    }

    fun runAppleGradle(tasks: List<String>, arguments: List<String> = emptyList()) {
        val root = projectRoot ?: return notify("Open a project first.")
        if (tasks.isEmpty()) return
        appendBuildLog("$ ./gradlew ${tasks.joinToString(" ")} ${arguments.joinToString(" ")}".trim())
        renderer.runTasks(
            root.path,
            tasks,
            arguments,
            progress = { appendBuildLog("> Task $it") },
            done = { ok, output ->
                if (!ok) {
                    appendBuildLog(output.takeLast(4000))
                    notify("Gradle build failed.")
                } else {
                    appendBuildLog("BUILD SUCCESSFUL")
                    notify("Gradle build succeeded.")
                }
            },
        )
    }

    fun runIosApp(xcodeProject: String, scheme: String, configuration: String, simulator: String) {
        val root = projectRoot ?: return notify("Open a project first.")
        isRunningIosApp = true
        buildLogs.clear()
        appendBuildLog("Starting iOS App ($scheme · $configuration)…")
        iosRunner.start(
            projectRoot = root,
            xcodeProject = xcodeProject,
            scheme = scheme,
            configuration = configuration,
            simulator = simulator,
            onLine = {
                appendBuildLog(it)
                if (OwnSimulator.isOwn(simulator) && "simulator: listening on" in it) onUi { activeTab = StudioTab.SIMULATOR }
            },
            onExit = { code ->
                isRunningIosApp = false
                appendBuildLog("Process exited with code $code")
            },
        )
    }

    fun stopIosApp() {
        iosRunner.stop()
        isRunningIosApp = false
    }

    fun appendBuildLog(line: String) {
        val lines = line.lines()
        onUi {
            buildLogs.addAll(lines)
            while (buildLogs.size > 600) buildLogs.removeAt(0)
        }
    }

    fun appendMcpLog(line: String) {
        val stamped = "[${java.time.LocalTime.now().withNano(0)}] $line"
        onUi {
            mcpLogs.add(0, stamped)
            while (mcpLogs.size > 200) mcpLogs.removeAt(mcpLogs.lastIndex)
        }
    }

    fun notify(message: String) {
        onUi { toastMessage = message }
    }

    private fun handleFileChanged(file: File) {
        renderer.markCodeChanged(file.path)
        val module = projectRoot?.let { PreviewFiles.moduleForFile(it, file) } ?: return
        val isSelected = selectedFile?.canonicalPath == file.canonicalPath
        if (isSelected) onUi { isOutOfDate = true }

        // Try live literals first when only literals changed since the last build.
        val currentText = runCatching { file.readText() }.getOrNull() ?: return
        val compiledText = BuiltSources.load(module, file.path) ?: lastFileTexts[file.path]
        if (compiledText != null && compiledText != currentText) {
            val edits = LiteralDiff.edits(file.name, compiledText, currentText) { offset ->
                SourceScanner.functionAtOffset(currentText, offset)
            }
            if (edits != null && edits.isNotEmpty()) {
                val ids = (SourceScanner.previews(file).map { it.fqName } + PreviewFiles.manifestIds(module, file.path)).toSet()
                if (ids.isNotEmpty()) {
                    pool.execute {
                        if (PreviewHostClient(module).render(ids, edits, settings.settleMs)) {
                            lastFileTexts[file.path] = currentText
                            refreshResults()
                            onUi { isOutOfDate = false }
                        }
                    }
                    return
                }
            }
        }

        if (settings.autoRender == AutoRender.ON_SAVE || settings.autoRender == AutoRender.WHILE_TYPING) {
            if (isSelected) renderSelectedFile()
        }
    }

    override fun close() {
        watcher?.close()
        iosRunner.stop()
        mcpServer.close()
        devices.close()
        renderer.removeListener(renderListener)
        uiScope.cancel()
        pool.shutdownNow()
    }
}

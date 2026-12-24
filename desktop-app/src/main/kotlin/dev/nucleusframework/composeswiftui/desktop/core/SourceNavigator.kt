package dev.nucleusframework.composeswiftui.desktop.core

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Resolves source file names referenced in `<key>.layout.json` and opens them at the right line/column
 * in the user's configured external editor (VS Code, Cursor, Zed, IntelliJ IDEA, or system default).
 */
class SourceNavigator(private val projectRoot: File, private val module: PreviewModule? = null) {
    private val cache = ConcurrentHashMap<String, List<File>>()
    @Volatile
    private var indexed = false

    fun prefetch(layouts: Collection<PreviewLayoutData>) {
        if (!indexed) indexProject()
        val missing = layouts.flatMap { l -> l.nodes.flatMap { n -> n.calls.mapNotNull { it.file } } }.toSet() - cache.keys
        if (missing.isNotEmpty()) indexProject()
    }

    private fun indexProject() {
        val ignored = setOf("build", ".gradle", ".git", ".idea", ".kotlin", "node_modules", "DerivedData", "Pods", ".swiftpm")
        val map = HashMap<String, MutableList<File>>()
        if (projectRoot.isDirectory) {
            projectRoot.walkTopDown()
                .onEnter { it.name !in ignored }
                .filter { it.isFile && it.extension in setOf("kt", "kts", "swift") }
                .forEach { file -> map.getOrPut(file.name) { ArrayList() }.add(file) }
        }
        cache.clear()
        cache.putAll(map)
        indexed = true
    }

    fun resolve(calls: List<LayoutCall>): ResolvedCall? {
        if (!indexed) indexProject()
        val located = calls.mapNotNull { call -> call.file?.let { name -> call to cache[name].orEmpty() } }
        val moduleDir = module?.moduleDir
        if (moduleDir != null) {
            located.firstNotNullOfOrNull { (call, files) ->
                files.firstOrNull { it.path.startsWith(moduleDir) }?.let { ResolvedCall(call, it) }
            }?.let { return it }
        }
        return located.firstNotNullOfOrNull { (call, files) -> files.firstOrNull()?.let { ResolvedCall(call, it) } }
    }

    fun open(resolved: ResolvedCall) {
        openInEditor(resolved.file, resolved.call.line.coerceAtLeast(1), 1)
    }

    companion object {
        fun openInEditor(file: File, line: Int = 1, column: Int = 1): Boolean {
            val settings = SettingsStore.current
            val path = file.absolutePath
            val custom = settings.customEditorCommand.trim()
            val command: List<String> = when {
                custom.isNotEmpty() -> custom.split(Regex("""\s+""")).map {
                    it.replace("{file}", path).replace("{line}", line.toString()).replace("{column}", column.toString())
                }.let { parts ->
                    if (custom.contains("{file}")) parts else parts + path
                }
                else -> when (settings.externalEditor) {
                    ExternalEditor.VSCODE -> listOf("code", "--goto", "$path:$line:$column")
                    ExternalEditor.CURSOR -> listOf("cursor", "--goto", "$path:$line:$column")
                    ExternalEditor.ZED -> listOf("zed", "$path:$line:$column")
                    ExternalEditor.INTELLIJ -> listOf("idea", "--line", line.toString(), "--column", column.toString(), path)
                    ExternalEditor.AUTO -> autoDetectCommand(path, line, column)
                    ExternalEditor.SYSTEM -> systemOpenCommand(path)
                }
            }
            return runCatching {
                ProcessBuilder(command).redirectErrorStream(true).start()
                true
            }.onFailure { DesktopLog.warn("Could not open $path with $command", it) }.getOrDefault(false)
        }

        private fun autoDetectCommand(path: String, line: Int, column: Int): List<String> {
            for ((bin, args) in listOf(
                "cursor" to listOf("--goto", "$path:$line:$column"),
                "code" to listOf("--goto", "$path:$line:$column"),
                "zed" to listOf("$path:$line:$column"),
                "idea" to listOf("--line", line.toString(), path),
            )) {
                if (hasExecutable(bin)) return listOf(bin) + args
            }
            return systemOpenCommand(path)
        }

        private fun systemOpenCommand(path: String): List<String> = when {
            HostOs.isMac -> listOf("open", path)
            HostOs.isWindows -> listOf("cmd", "/c", "start", "", path)
            else -> listOf("xdg-open", path)
        }

        private fun hasExecutable(name: String): Boolean {
            val pathEnv = System.getenv("PATH").orEmpty()
            val exts = if (HostOs.isWindows) listOf(".exe", ".cmd", ".bat", "") else listOf("")
            return pathEnv.split(File.pathSeparator).any { dir ->
                exts.any { ext -> File(dir, "$name$ext").let { it.isFile && it.canExecute() } }
            }
        }
    }
}

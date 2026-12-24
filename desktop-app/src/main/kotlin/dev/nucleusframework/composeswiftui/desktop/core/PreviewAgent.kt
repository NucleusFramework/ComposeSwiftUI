package dev.nucleusframework.composeswiftui.desktop.core

import com.google.gson.Gson
import dev.nucleusframework.composeswiftui.analysis.ImageComparer
import dev.nucleusframework.composeswiftui.analysis.PreviewAnalysis
import dev.nucleusframework.composeswiftui.analysis.PreviewReport
import dev.nucleusframework.composeswiftui.analysis.ViewTree
import dev.nucleusframework.composeswiftui.analysis.VisualParity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** A request an agent got wrong (unknown file, no such preview): reported to it as is. */
class PreviewAgentException(message: String) : Exception(message)

/**
 * Pure-JVM implementation of all 9 Compose SwiftUI agent tools (same contract as `intellij-plugin`'s `PreviewAgent`),
 * usable both inside the desktop app and in headless MCP mode (`compose-swiftui-mcp`).
 */
class PreviewAgent(
    private val projectRoot: File,
    private val renderer: PreviewRenderer,
) {
    class Variant(val index: Int, val preview: RenderedPreview, val module: PreviewModule) {
        val image: File? get() = preview.file?.let { File(module.previewsDir, it) }?.takeIf { it.isFile }
        val layout: File get() = File(module.previewsDir, "${preview.key}.layout.json")
    }

    // ---- list ---------------------------------------------------------------------------------------------

    fun list(path: String): String {
        if (path.isBlank()) {
            val manifests = projectModules().filter { it.manifestFile.isFile }
            if (manifests.isEmpty()) {
                return "No preview found yet: render a file with previews first (render_swiftui_preview), or run the Gradle task generateComposeSwiftUIPreviews."
            }
            return manifests.joinToString("\n") { describe(it, null) }
        }
        val file = kotlinFile(path)
        val module = module(file)
        val declared = SourceScanner.previews(file, discoverMultipreviews(module)).map { it.fqName }
        val inManifest = PreviewFiles.manifestIds(module, file.path).toSet()
        return describe(module, file.path) + declared.filter { it !in inManifest }
            .joinToString("") { "$it: not built yet, render it to see its variants\n" }
    }

    private fun describe(module: PreviewModule, path: String?): String = buildString {
        @Suppress("UNCHECKED_CAST")
        val manifest = runCatching { Gson().fromJson(module.manifestFile.readText(), Map::class.java) as Map<String, Any?> }.getOrNull()
        @Suppress("UNCHECKED_CAST")
        val previews = (manifest?.get("previews") as? List<Map<String, Any?>>).orEmpty()
            .filter { path == null || runCatching { File(it["source"] as String).canonicalPath }.getOrNull() == File(path).canonicalPath }
        appendLine("Module ${module.gradlePath} (${previews.size} preview function(s)):")
        for (preview in previews) {
            appendLine(
                "${preview["functionName"]} (${preview["id"]}) in ${preview["source"]}" +
                    if (preview["parameterized"] == true) ", @PreviewParameter: one image per value" else "",
            )
            @Suppress("UNCHECKED_CAST")
            (preview["variants"] as List<Map<String, Any?>>).forEachIndexed { index, variant ->
                val settings = variant.filterKeys { it !in setOf("key", "title", "name") }
                    .filterValues { it != null && it != "" && it != 0.0 && it != false }
                    .entries.joinToString { "${it.key}=${it.value.toString().removeSuffix(".0")}" }
                appendLine("  variant $index: \"${variant["title"]}\"" + if (settings.isNotEmpty()) " [$settings]" else "")
            }
        }
    }

    // ---- render -------------------------------------------------------------------------------------------

    suspend fun render(path: String, composable: String, index: Int, expected: String = "", includeTree: Boolean = true): String {
        val file = kotlinFile(path)
        val module = module(file)
        val text = file.readText()
        val multipreviews = discoverMultipreviews(module)
        val functions = SourceScanner.functions(text, multipreviews)
        val function = composable.takeIf { it.isNotBlank() }?.let { name ->
            functions.firstOrNull { it.name == name } ?: throw PreviewAgentException("No top-level function $name in $path")
        }
        if (function != null && !function.isPreview) {
            if (function.hasRequiredParameters) {
                throw PreviewAgentException("$composable takes parameters: render it with render_swiftui_preview_code, calling it with sample values")
            }
            val call = if (function.packageName.isEmpty()) "$composable()" else "${function.packageName}.$composable()"
            return renderCode(
                "@Preview(name = \"$composable\")\n@Composable\nfun ${composable}AgentPreview() {\n    $call\n}\n",
                emptyList(),
                path,
                index,
                expected,
                includeTree,
            )
        }
        val ids = if (function != null) {
            listOf(function.fqName)
        } else {
            (functions.filter { it.isPreview }.map { it.fqName } + PreviewFiles.manifestIds(module, file.path)).distinct()
        }
        if (ids.isEmpty()) {
            throw PreviewAgentException("No @Preview in $path. Write one, or use render_swiftui_preview_code to try code without editing the file.")
        }
        return renderIds(module, ids, index, expected, includeTree)
    }

    suspend fun renderCode(
        code: String,
        composables: List<String>,
        contextPath: String,
        index: Int = -1,
        expected: String = "",
        includeTree: Boolean = true,
    ): String {
        val context = kotlinFile(contextPath)
        val module = module(context)
        val contextText = context.readText()
        val contextPackage = SourceScanner.packageName(contextText)
        val contextImports = SourceScanner.imports(contextText)
        val packageName = listOf(contextPackage, "agentscratch", "s${System.currentTimeMillis()}").filter { it.isNotEmpty() }.joinToString(".")
        val body = code.lines().filterNot { it.trimStart().startsWith("package ") }.joinToString("\n")
        val ownImports = body.lines().filter { it.trimStart().startsWith("import ") }.map { it.trim() }.toSet()
        val imports = (
            listOf("androidx.compose.runtime.*", "dev.nucleusframework.composeswiftui.*").map { "import $it" } +
                contextImports + listOfNotNull(contextPackage.takeIf { it.isNotEmpty() }?.let { "import $it.*" })
            ).filter { it !in ownImports }.distinct()
        val wrappers = if (Regex("""@Preview\b""").containsMatchIn(body)) "" else {
            if (composables.isEmpty()) throw PreviewAgentException("The code has no @Preview function: add one, or name the composables to render.")
            composables.joinToString("") { "\n@Preview(name = \"$it\")\n@Composable\nfun ${it}AgentPreview() {\n    $it()\n}\n" }
        }
        val source = "package $packageName\n\n" + (ownImports + imports).joinToString("\n") + "\n\n" +
            body.lines().filterNot { it.trimStart().startsWith("import ") }.joinToString("\n").trim() + "\n" + wrappers
        val ids = SourceScanner.functions(source, discoverMultipreviews(module)).filter { it.isPreview }.map { it.fqName }
        if (ids.isEmpty()) {
            throw PreviewAgentException("No renderable @Preview in the code: previews are top-level, start at the beginning of a line, are @Composable and not private.")
        }
        val dir = File(module.moduleDir, "build/$SCRATCH_DIR/${packageName.substringAfterLast('.')}")
        val scratch = File(dir, "AgentScratch.kt")
        dir.mkdirs()
        scratch.writeText(source)
        try {
            return "Scratch file (deleted after rendering): ${scratch.path}\n" + renderIds(module, ids, index, expected, includeTree, scratch)
        } finally {
            dir.deleteRecursively()
        }
    }

    private suspend fun renderIds(
        module: PreviewModule,
        ids: List<String>,
        index: Int,
        expected: String,
        includeTree: Boolean,
        scratch: File? = null,
    ): String {
        val outcome = renderNow(module, ids.toSet(), forceBuild = scratch != null)
        if (!outcome.success) {
            return buildString {
                appendLine("The build failed (${outcome.milliseconds} ms):")
                for (problem in outcome.problems) {
                    appendLine("- " + formatProblem(problem))
                }
                if (scratch != null) appendLine("\nThe scratch file was:\n```kotlin\n${scratch.readText()}```")
            }
        }
        val results = PreviewFiles.results(module).filter { it.id in ids }
            .sortedWith(compareBy({ ids.indexOf(it.id) }, { variantOrder(it.key) }))
        if (results.isEmpty()) {
            return "Nothing was rendered for ${ids.joinToString()} (the preview may not be in a source set compiled into every Apple framework)."
        }
        var variants = ids.flatMap { id -> results.filter { it.id == id }.mapIndexed { i, r -> Variant(i, r, module) } }
        if (index >= 0) {
            variants = ids.mapNotNull { id -> variants.filter { it.preview.id == id }.getOrNull(index) }
            if (variants.isEmpty()) throw PreviewAgentException("No variant $index: ${results.size} variant(s) rendered (indices from 0)")
        }
        val reference = expected.takeIf { it.isNotBlank() }?.let { resolve(it) }?.also {
            if (!it.isFile) throw PreviewAgentException("No image at $it")
        }
        return buildString {
            appendLine("Rendered in ${outcome.milliseconds} ms${if (outcome.built) "" else " (the running host, no build needed)"}.")
            appendLine()
            variants.forEachIndexed { i, variant -> append(describe(variant, reference.takeIf { i == 0 }, includeTree)) }
            if (reference != null && variants.size > 1) {
                appendLine("Only variant ${variants.first().index} was compared with the expected image: pass previewIndex to pick another.")
            }
        }
    }

    private fun describe(variant: Variant, expected: File? = null, includeTree: Boolean = true): String {
        val preview = variant.preview
        val image = variant.image
        val analysis = image?.let { analyze(variant, it, expected) }
        val header = "variant ${variant.index} of ${preview.id}, ${preview.width}×${preview.height} pt" +
            (preview.device.takeIf { it.isNotEmpty() }?.let { " on $it" } ?: "")
        return PreviewReport.markdown("${preview.title} ($header)", preview.key, image, preview.error, analysis, includeTree)
    }

    private fun analyze(variant: Variant, image: File, expected: File?): PreviewAnalysis {
        val tree = layoutTree(variant.layout)
        return PreviewReport.analyze(image, tree, expected, File(variant.module.previewsDir, "${variant.preview.key}.compare.png"))
    }

    private suspend fun renderNow(module: PreviewModule, ids: Set<String>, forceBuild: Boolean = false): RenderOutcome {
        val done = CompletableDeferred<RenderOutcome>()
        renderer.render(module, ids, forceBuild = forceBuild) { done.complete(it) }
        return done.await()
    }

    // ---- comparisons --------------------------------------------------------------------------------------

    fun compareImages(path1: String, path2: String, diffPath: String): String {
        val expected = ImageComparer.read(resolve(path1).also { if (!it.isFile) throw PreviewAgentException("No image at $it") })
        val actual = ImageComparer.read(resolve(path2).also { if (!it.isFile) throw PreviewAgentException("No image at $it") })
        val comparison = ImageComparer.compare(expected, actual)
        val diff = diffPath.takeIf { it.isNotBlank() }?.let(::resolve)?.also {
            ImageComparer.write(ImageComparer.sideBySide(expected, actual, ImageComparer.diffImage(expected, actual), comparison.regions), it)
        }
        return comparison.toJson(listOfNotNull(diff?.let { "diffImage" to it.path }).toMap()) + "\n\n" + comparison.format()
    }

    fun verifyParity(before: String, after: String, report: String, threshold: Double): String {
        val beforeDir = resolve(before).also { if (!it.isDirectory) throw PreviewAgentException("No folder at $it") }
        val afterDir = resolve(after).also { if (!it.isDirectory) throw PreviewAgentException("No folder at $it") }
        val reportFile = resolve(report.ifBlank { "build/composeSwiftUI/parity/report.md" })
        val pairs = VisualParity.verify(beforeDir, afterDir, reportFile, threshold)
        val compared = pairs.filter { it.comparison != null }
        return "{\"pairs\":${compared.size},\"matches\":${compared.count { it.matches(threshold) }},\"mismatches\":${compared.count { !it.matches(threshold) }}," +
            "\"unpaired\":${pairs.size - compared.size},\"report\":\"${reportFile.path.replace("\\", "\\\\").replace("\"", "\\\"")}\"}\n\n" + reportFile.readText()
    }

    // ---- Apple builds (iOS & macOS) -----------------------------------------------------------------------

    suspend fun runAppleGradle(
        tasks: List<String>,
        arguments: List<String> = emptyList(),
        rootProjectPath: String = "",
    ): String {
        val shell = MacHosts.shell() ?: throw PreviewAgentException(MacHosts.NO_MAC)
        val taskList = tasks.map { it.trim() }.filter { it.isNotEmpty() }
        if (taskList.isEmpty()) {
            throw PreviewAgentException("Pass at least one Gradle task (e.g. :shared:compileKotlinIosSimulatorArm64 or :shared:compileKotlinMacosArm64).")
        }
        val rootDir = if (rootProjectPath.isNotBlank()) resolve(rootProjectPath).canonicalFile else projectRoot.canonicalFile
        if (!rootDir.isDirectory) throw PreviewAgentException("No directory at $rootDir")
        val hasGradleBuild = listOf("gradlew", "gradlew.bat", "settings.gradle.kts", "settings.gradle").any { File(rootDir, it).isFile }
        if (!hasGradleBuild) {
            throw PreviewAgentException("No Gradle build found at $rootDir (missing gradlew or settings.gradle[.kts]). Pass rootProjectPath.")
        }

        val started = System.nanoTime()
        val done = CompletableDeferred<Pair<Boolean, String>>()
        renderer.runTasks(rootDir.path, taskList, arguments.map { it.trim() }.filter { it.isNotEmpty() }, {}) { success, output ->
            done.complete(success to output)
        }
        val (success, output) = done.await()
        val ms = (System.nanoTime() - started) / 1_000_000
        val host = MacHosts.label(shell)
        return if (success) {
            buildString {
                appendLine("Gradle build succeeded on $host in $ms ms.")
                appendLine("Tasks: ${taskList.joinToString(" ")}")
                val tail = tailLines(output, maxLines = 40, maxChars = 4000)
                if (tail.isNotEmpty()) {
                    appendLine()
                    append(tail)
                }
            }
        } else {
            buildString {
                appendLine("Gradle build failed on $host ($ms ms):")
                for (problem in PreviewRenderer.problems(output)) {
                    appendLine("- " + formatProblem(problem))
                }
                val tail = tailLines(output, maxLines = 60, maxChars = 6000)
                if (tail.isNotEmpty()) {
                    appendLine()
                    appendLine("Output (tail):")
                    append(tail)
                }
            }
        }
    }

    suspend fun buildXcodeProject(
        xcodeProject: String = "",
        scheme: String = "",
        platform: String = "ios",
        configuration: String = "Debug",
        action: String = "build",
        destination: String = "",
    ): String {
        val shell = MacHosts.shell() ?: throw PreviewAgentException(MacHosts.NO_MAC)
        val normalizedAction = action.trim().ifEmpty { "build" }
        if (normalizedAction !in XCODE_ACTIONS) {
            throw PreviewAgentException("Unsupported xcodebuild action '$normalizedAction'. Use one of: ${XCODE_ACTIONS.joinToString()}.")
        }
        val normalizedPlatform = platform.trim().lowercase().ifEmpty { "ios" }
        if (destination.isBlank() && normalizedPlatform !in XCODE_PLATFORMS) {
            throw PreviewAgentException("Unsupported platform '$platform'. Use 'ios', 'macos', or 'ios-device' (or pass destination).")
        }

        val base = projectRoot.canonicalFile
        val localFile = if (xcodeProject.isNotBlank()) {
            resolve(xcodeProject).canonicalFile.also {
                if (!it.exists() || (!it.name.endsWith(".xcodeproj") && !it.name.endsWith(".xcworkspace"))) {
                    throw PreviewAgentException("No .xcodeproj or .xcworkspace at $it")
                }
            }
        } else {
            val found = discoverXcodeProjects(base)
            when (found.size) {
                0 -> throw PreviewAgentException("No .xcodeproj or .xcworkspace found in ${base.path}. Pass xcodeProject.")
                1 -> found.single()
                else -> throw PreviewAgentException(
                    "Multiple Xcode projects found: ${found.joinToString { it.relativeTo(base).path }}. Pass xcodeProject.",
                )
            }
        }

        val kind = if (localFile.name.endsWith(".xcworkspace")) "-workspace" else "-project"
        val resolvedScheme = scheme.trim().ifEmpty { localFile.nameWithoutExtension }
        val resolvedConfig = configuration.trim().ifEmpty { "Debug" }
        val localPath = localFile.path
        val syncRoot = if (localPath == base.path || localPath.startsWith(base.path + File.separator)) base.path else localFile.parent

        val started = System.nanoTime()
        val (success, output) = withContext(Dispatchers.IO) {
            val workspace = MacHosts.workspace(syncRoot)
            if (workspace != null) {
                val upload = workspace.upload()
                if (!upload.success) {
                    throw PreviewAgentException("Couldn't copy the project to the Mac:\n${upload.output}")
                }
            }
            val remotePath = workspace?.toRemote(localPath) ?: localPath
            val derivedData = "${shell.home}/.compose-swiftui/DerivedData/${Integer.toHexString(localPath.hashCode())}"
            val buildLock = workspace?.buildLock ?: "${shell.home}/.compose-swiftui/locks/${Integer.toHexString(base.path.hashCode())}.lock"
            val destinationSetup = when {
                destination.isNotBlank() -> "dest=${shellQuote(destination.trim())}"
                normalizedPlatform == "macos" -> "dest='platform=macOS'"
                normalizedPlatform == "ios-device" -> "dest='generic/platform=iOS'"
                else -> """
                    udid=${'$'}(xcrun simctl list devices booted | grep -v 'Compose SwiftUI Previews' | grep -oE '[0-9A-F-]{36}' | head -1)
                    [[ -z ${'$'}udid ]] && udid=${'$'}(xcrun simctl list devices available | grep -E '^ +iPhone' | head -1 | grep -oE '[0-9A-F-]{36}')
                    if [[ -n ${'$'}udid ]]; then
                      dest="id=${'$'}udid"
                      if [[ ${shellQuote(normalizedAction)} == "test" ]]; then
                        xcrun simctl boot ${'$'}udid 2>/dev/null; xcrun simctl bootstatus ${'$'}udid -b >/dev/null
                      fi
                    elif [[ ${shellQuote(normalizedAction)} == "test" ]]; then
                      echo "No iOS simulator available for xcodebuild test"; exit 1
                    else
                      dest='generic/platform=iOS Simulator'
                    fi
                """.trimIndent()
            }
            val command = """
                mkdir -p ${shellQuote(derivedData)} ${shellQuote(File(buildLock).parent)} &&
                $destinationSetup &&
                lockf -k ${shellQuote(buildLock)} xcodebuild $kind ${shellQuote(remotePath)} -scheme ${shellQuote(resolvedScheme)} \
                  -configuration ${shellQuote(resolvedConfig)} -destination "${'$'}dest" -derivedDataPath ${shellQuote(derivedData)} ${shellQuote(normalizedAction)} 2>&1
            """.trimIndent()
            val result = shell.run(command, timeoutSeconds = 600)
            result.success to (workspace?.toLocalText(result.output) ?: result.output)
        }

        val ms = (System.nanoTime() - started) / 1_000_000
        val host = MacHosts.label(shell)
        val targetLabel = destination.trim().ifEmpty { normalizedPlatform }
        return if (success) {
            buildString {
                appendLine("Xcode $normalizedAction succeeded on $host in $ms ms.")
                appendLine("Project: ${localFile.name}, scheme: $resolvedScheme, configuration: $resolvedConfig, destination: $targetLabel")
                val summary = xcodeSuccessSummary(output)
                if (summary.isNotEmpty()) {
                    appendLine()
                    append(summary)
                }
            }
        } else {
            buildString {
                appendLine("Xcode $normalizedAction failed on $host ($ms ms):")
                for (problem in xcodeProblems(output)) {
                    appendLine("- " + formatProblem(problem))
                }
                val tail = tailLines(output, maxLines = 60, maxChars = 6000)
                if (tail.isNotEmpty()) {
                    appendLine()
                    appendLine("Output (tail):")
                    append(tail)
                }
            }
        }
    }

    // ---- helpers ------------------------------------------------------------------------------------------

    private fun formatProblem(problem: BuildProblem): String =
        (problem.path?.let { if (problem.column > 0) "$it:${problem.line}:${problem.column}: " else "$it:${problem.line}: " } ?: "") +
            problem.message

    private fun resolve(path: String): File {
        val file = File(path)
        return if (file.isAbsolute) file else File(projectRoot, path)
    }

    private fun kotlinFile(path: String): File =
        resolve(path).takeIf { it.isFile && it.extension == "kt" }
            ?: throw PreviewAgentException("No Kotlin file at ${resolve(path)}")

    private fun module(file: File): PreviewModule =
        PreviewFiles.moduleForFile(projectRoot, file)
            ?: throw PreviewAgentException("${file.path} is not in a Gradle module under ${projectRoot.path}")

    private fun projectModules(): List<PreviewModule> = PreviewFiles.discoverModules(projectRoot)

    private fun discoverMultipreviews(module: PreviewModule): Set<String> {
        val ignored = setOf("build", ".gradle", ".git", ".idea", ".kotlin", "node_modules")
        return File(module.moduleDir).walkTopDown()
            .onEnter { it.name !in ignored }
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file -> runCatching { SourceScanner.multipreviews(file.readText()) }.getOrDefault(emptySet()) }
            .toSet()
    }

    companion object {
        const val SCRATCH_DIR = "composeSwiftUI/scratch"

        private val XCODE_ACTIONS = setOf("build", "build-for-testing", "test")
        private val XCODE_PLATFORMS = setOf("ios", "macos", "ios-device")
        private val XCODE_IGNORED_DIRS = setOf("build", ".gradle", ".git", ".idea", ".kotlin", "node_modules", "Pods", "DerivedData", ".swiftpm")
        private val swiftOrClangError = Regex("""^(.+?):(\d+):(\d+): error: (.*)$""")
        private val fileLineError = Regex("""^(.+?):(\d+): error: (.*)$""")
        private val kotlinError = Regex("""^e: (?:file://)?(.+?\.kts?):(\d+):(\d+):? (.*)$""")

        fun variantOrder(key: String): Int {
            val variant = key.substringAfter('~', "0").substringBefore('#').toIntOrNull() ?: 0
            val value = key.substringAfter('#', "0").toIntOrNull() ?: 0
            return variant * 10_000 + value
        }

        @Suppress("UNCHECKED_CAST")
        fun layoutTree(file: File): ViewTree? = file.takeIf { it.isFile }?.let {
            runCatching { ViewTree.parse(Gson().fromJson(it.readText(), Map::class.java) as Map<String, Any?>) }.getOrNull()
        }

        fun discoverXcodeProjects(root: File): List<File> {
            val found = ArrayList<File>()
            fun walk(dir: File) {
                for (child in dir.listFiles().orEmpty().sortedBy { it.name }) {
                    if (!child.isDirectory) continue
                    when {
                        child.name.endsWith(".xcodeproj") || child.name.endsWith(".xcworkspace") -> found += child
                        child.name in XCODE_IGNORED_DIRS -> continue
                        else -> walk(child)
                    }
                }
            }
            walk(root)
            val workspaces = found.filter { it.name.endsWith(".xcworkspace") }
                .map { it.parentFile.canonicalPath to it.nameWithoutExtension }.toSet()
            return found.filterNot {
                it.name.endsWith(".xcodeproj") && (it.parentFile.canonicalPath to it.nameWithoutExtension) in workspaces
            }
        }

        fun xcodeProblems(output: String): List<BuildProblem> {
            val errors = ArrayList<BuildProblem>()
            for (raw in output.lines()) {
                val line = raw.trim()
                when {
                    line.startsWith("e: ") -> kotlinError.find(line)?.destructured?.let { (path, row, col, msg) ->
                        errors += BuildProblem(msg, path, row.toInt(), col.toInt())
                    }
                    line.startsWith("xcodebuild: error:") ->
                        errors += BuildProblem(line.removePrefix("xcodebuild: error:").trim())
                    ": error: " in line -> {
                        swiftOrClangError.find(line)?.destructured?.let { (path, row, col, msg) ->
                            errors += BuildProblem(msg, path, row.toInt(), col.toInt())
                        } ?: fileLineError.find(line)?.destructured?.let { (path, row, msg) ->
                            errors += BuildProblem(msg, path, row.toInt(), 0)
                        }
                    }
                    (line.startsWith("ld: ") && "error" in line.lowercase()) || line.startsWith("Undefined symbols") ->
                        errors += BuildProblem(line)
                }
            }
            val unique = errors.distinct()
            if (unique.isNotEmpty()) return unique
            return PreviewRenderer.problems(output)
        }

        private fun xcodeSuccessSummary(output: String): String {
            val highlights = output.lines().map { it.trim() }.filter {
                it.startsWith("** ") || it.startsWith("Executed ") || it.startsWith("Test Suite ")
            }
            return if (highlights.isNotEmpty()) highlights.takeLast(20).joinToString("\n")
            else tailLines(output, maxLines = 15, maxChars = 2000)
        }

        private fun tailLines(output: String, maxLines: Int, maxChars: Int): String {
            val nonBlank = output.lines().filter { it.isNotBlank() }
            if (nonBlank.isEmpty()) return ""
            val joined = nonBlank.takeLast(maxLines).joinToString("\n")
            return if (joined.length <= maxChars) joined else "…\n" + joined.takeLast(maxChars)
        }
    }
}

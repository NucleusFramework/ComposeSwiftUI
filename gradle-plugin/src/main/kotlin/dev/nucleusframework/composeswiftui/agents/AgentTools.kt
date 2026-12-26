package dev.nucleusframework.composeswiftui.agents

import com.google.gson.Gson
import dev.nucleusframework.composeswiftui.analysis.ImageComparer
import dev.nucleusframework.composeswiftui.analysis.PreviewReport
import dev.nucleusframework.composeswiftui.analysis.ViewTree
import dev.nucleusframework.composeswiftui.analysis.VisualParity
import dev.nucleusframework.composeswiftui.gradle.PreviewScanner
import dev.nucleusframework.composeswiftui.mac.Mac
import dev.nucleusframework.composeswiftui.mac.NO_MAC
import dev.nucleusframework.composeswiftui.mac.findXcodeApps
import dev.nucleusframework.composeswiftui.mac.schemeOf
import dev.nucleusframework.composeswiftui.mac.shellQuote
import java.io.File
import java.util.UUID

/** What the tools of [McpTools] do, in the project [root]. The answers are for an agent: text, and paths of images. */
internal class AgentTools(private val root: File, private val mac: Mac?, builds: AppleBuilds?, private val progress: (String) -> Unit) {
    private val apple by lazy { builds ?: throw AgentException(NO_MAC.replaceFirstChar(Char::uppercase)) }

    fun list(path: String): String {
        if (path.isBlank()) {
            return PreviewModule.built(root).joinToString("\n") { describe(it, null) }.ifEmpty {
                "No preview found yet: render a file with previews first (render_swiftui_preview), or run the Gradle task generateComposeSwiftUIPreviews."
            }
        }
        val file = kotlinFile(path)
        val module = module(file)
        val built = module.manifest().map { it["id"] }.toSet()
        return describe(module, file) + module.previews().filter { File(it.source) == file && it.qualifiedName !in built }
            .joinToString("") { "${it.qualifiedName}: not built yet, render it to see its variants\n" }
    }

    private fun describe(module: PreviewModule, file: File?): String = buildString {
        val previews = module.manifest().filter { file == null || File(it["source"].toString()).canonicalFile == file }
        appendLine("Module ${module.path} (${previews.size} preview function(s)):")
        for (preview in previews) {
            appendLine("${preview["functionName"]} (${preview["id"]}) in ${preview["source"]}" + if (preview["parameterized"] == true) ", @PreviewParameter: one image per value" else "")
            (preview["variants"] as List<*>).filterIsInstance<Map<*, *>>().forEachIndexed { index, variant ->
                val settings = variant.filterKeys { it !in setOf("key", "title", "name") }.filterValues { it != null && it != "" && it != 0.0 && it != false }
                    .entries.joinToString { "${it.key}=${it.value.toString().removeSuffix(".0")}" }
                appendLine("  variant $index: \"${variant["title"]}\"" + if (settings.isNotEmpty()) " [$settings]" else "")
            }
        }
    }

    fun render(path: String, composable: String, index: Int, expected: String = "", includeTree: Boolean = true): String {
        val file = kotlinFile(path)
        val module = module(file)
        val previews = module.previews().filter { File(it.source) == file }
        if (composable.isBlank()) {
            if (previews.isEmpty()) throw AgentException("No @Preview in $path. Write one, or use render_swiftui_preview_code to try code without editing the file.")
            return render(module, previews.map { it.qualifiedName }, index, expected, includeTree)
        }
        previews.firstOrNull { it.functionName == composable }?.let { return render(module, listOf(it.qualifiedName), index, expected, includeTree) }
        // Not a preview: one is written for it.
        val scanned = PreviewScanner.scanFile(file.readText())
        val function = scanned.functions.firstOrNull { it.name == composable && it.annotations.any { (name, _) -> name == "Composable" } }
            ?: throw AgentException("No top-level @Composable function $composable in $path, or it is private")
        if (function.requiredParameters > 0) {
            throw AgentException("$composable takes parameters: render it with render_swiftui_preview_code, calling it with sample values")
        }
        return renderCode("", listOf(composable), path, index, expected, includeTree)
    }

    fun renderCode(code: String, composables: List<String>, contextPath: String, index: Int = -1, expected: String = "", includeTree: Boolean = true): String {
        val context = kotlinFile(contextPath)
        val module = module(context)
        val name = "s${UUID.randomUUID().toString().take(8)}"
        val source = scratch(code, composables, context.readText(), name)
        val folder = module.directory.resolve("build/composeSwiftUI/scratch/$name")
        val file = folder.resolve("AgentScratch.kt")
        val ids = module.previews(file.path to source).filter { it.source == file.path }.map { it.qualifiedName }
        if (ids.isEmpty()) throw AgentException("No renderable @Preview in the code: previews are top-level, start at the beginning of a line, are @Composable and not private.")
        return apple.lending(module.root, folder) {
            folder.mkdirs()
            file.writeText(source)
            render(module, ids, index, expected, includeTree, file)
        }
    }

    /** Alone in the project until the images are read: the request and the results are the same files for every call. */
    private fun render(module: PreviewModule, ids: List<String>, index: Int, expected: String, includeTree: Boolean, scratch: File? = null): String = apple.alone(module.root) {
        val reference = expected.takeIf(String::isNotBlank)?.let(::image)
        module.request.parentFile.mkdirs()
        module.request.writeText(Gson().toJson(mapOf("previews" to ids)))
        fun build(vararg more: String) = apple.gradle(
            module.root, listOf(module.task("renderComposeSwiftUIPreviews")), listOf("-Pkotlin.incremental.native=true") + more,
            listOfNotNull(module.request, scratch), listOf(module.images, module.generated), progress,
        )
        val result = try {
            build("--configuration-cache", "-Dorg.gradle.configuration-cache.problems=warn").let {
                // Some builds can't have one.
                if (!AppleBuilds.refusesConfigurationCache(it)) return@let it
                module.request.writeText(Gson().toJson(mapOf("previews" to ids)))
                build()
            }
        } finally {
            module.request.delete()
        }
        if (!result.success) {
            return@alone failure("The build failed", result) + scratch?.let { "\nThe scratch file was:\n```kotlin\n${it.readText()}```" }.orEmpty()
        }
        val variants = module.results().filter { it["id"] in ids }.groupBy { it["id"] }
            .mapValues { (_, all) -> all.sortedWith(compareBy({ number(it["key"], '~') }, { number(it["key"], '#') })).withIndex().toList() }
        if (variants.isEmpty()) return@alone "Nothing was rendered for ${ids.joinToString()} (the preview may not be in a source set compiled into every Apple framework)."
        val shown = ids.flatMap { variants[it].orEmpty() }.filter { index < 0 || it.index == index }
        if (shown.isEmpty()) throw AgentException("No variant $index: ${variants.values.maxOf { it.size }} variant(s) rendered (indices from 0)")
        buildString {
            appendLine("Rendered in ${result.milliseconds} ms on ${apple.host}.\n")
            shown.forEachIndexed { i, (number, preview) -> append(describe(module, number, preview, reference.takeIf { i == 0 }, includeTree)) }
            if (reference != null && shown.size > 1) appendLine("Only the first variant was compared with the expected image: pass previewIndex to pick another.")
        }
    }

    private fun number(key: Any?, after: Char) = key.toString().substringAfterLast(after, "").takeWhile(Char::isDigit).toIntOrNull() ?: 0

    private fun describe(module: PreviewModule, index: Int, preview: Map<String, Any?>, expected: File?, includeTree: Boolean): String {
        fun text(name: String) = preview[name]?.toString().orEmpty()
        val key = text("key")
        val image = text("file").takeIf(String::isNotEmpty)?.let(module.images::resolve)?.takeIf(File::isFile)
        @Suppress("UNCHECKED_CAST")
        val tree = runCatching { ViewTree.parse(Gson().fromJson(module.images.resolve("$key.layout.json").readText(), Map::class.java) as Map<String, Any?>) }.getOrNull()
        val analysis = image?.let { PreviewReport.analyze(it, tree, expected, module.images.resolve("$key.compare.png")) }
        val size = listOf("width", "height").joinToString("×") { text(it).removeSuffix(".0") }
        val title = "${text("title")} (variant $index of ${text("id")}, $size pt${text("device").let { if (it.isEmpty()) "" else " on $it" }})"
        return PreviewReport.markdown(title, key, image, text("error").ifEmpty { null }, analysis, includeTree)
    }

    fun compareImages(path1: String, path2: String, diffPath: String): String {
        val expected = ImageComparer.read(image(path1))
        val actual = ImageComparer.read(image(path2))
        val comparison = ImageComparer.compare(expected, actual)
        val diff = diffPath.takeIf(String::isNotBlank)?.let(::resolve)?.also {
            ImageComparer.write(ImageComparer.sideBySide(expected, actual, ImageComparer.diffImage(expected, actual), comparison.regions), it)
        }
        return comparison.toJson(listOfNotNull(diff?.let { "diffImage" to it.path }).toMap()) + "\n\n" + comparison.format()
    }

    fun verifyParity(before: String, after: String, report: String, threshold: Double): String {
        fun folder(path: String) = resolve(path).also { if (!it.isDirectory) throw AgentException("No folder at $it") }
        val file = resolve(report.ifBlank { "build/composeSwiftUI/parity/report.md" })
        val pairs = VisualParity.verify(folder(before), folder(after), file, threshold)
        val compared = pairs.filter { it.comparison != null }
        val counts = mapOf(
            "pairs" to compared.size, "matches" to compared.count { it.matches(threshold) }, "mismatches" to compared.count { !it.matches(threshold) },
            "unpaired" to pairs.size - compared.size, "report" to file.path,
        )
        return Gson().toJson(counts) + "\n\n" + file.readText()
    }

    fun gradle(tasks: List<String>, arguments: List<String>, folder: String): String {
        val build = if (folder.isBlank()) root else resolve(folder).canonicalFile
        if (!PreviewModule.isBuild(build) && !build.resolve("gradlew").isFile) throw AgentException("No Gradle build at $build. Pass rootProjectPath.")
        val result = apple.gradle(build, tasks.map(String::trim).filter(String::isNotEmpty), arguments.map(String::trim).filter(String::isNotEmpty), progress = progress)
        return if (result.success) "Gradle build succeeded on ${apple.host} in ${result.milliseconds} ms.\n\n" + AppleBuilds.tail(result.output, 40, 4000)
        else failure("Gradle build failed", result)
    }

    fun xcode(path: String, scheme: String, platform: String, configuration: String, action: String, destination: String): String {
        if (action !in setOf("build", "build-for-testing", "test")) throw AgentException("Unsupported action \"$action\": build, build-for-testing or test.")
        val found = findXcodeApps(root)
        val project = when {
            path.isNotBlank() -> resolve(path).canonicalFile.takeIf { it.isDirectory && it.extension in setOf("xcodeproj", "xcworkspace") }
                ?: throw AgentException("No .xcodeproj or .xcworkspace at ${resolve(path)}")
            found.isEmpty() -> throw AgentException("No .xcodeproj or .xcworkspace in $root. Pass xcodeProject.")
            found.size > 1 -> throw AgentException("Several Xcode projects: ${found.joinToString { it.relativeTo(root).path }}. Pass xcodeProject.")
            else -> found.single()
        }
        val target = when {
            destination.isNotBlank() -> "dest=${shellQuote(destination)}"
            platform == "macos" -> "dest='platform=macOS'"
            platform == "ios-device" -> "dest='generic/platform=iOS'"
            platform != "ios" -> throw AgentException("Unsupported platform \"$platform\": ios, macos or ios-device, or pass destination.")
            // For the processor of the Mac only: a Kotlin module often has no target for the other one.
            action != "test" -> "dest='generic/platform=iOS Simulator'; settings=(ARCHS=\$(uname -m) ONLY_ACTIVE_ARCH=NO)"
            // Tests need a simulator of Xcode: a booted one, else the first iPhone.
            else -> """
                udid=${'$'}(xcrun simctl list devices booted | grep -oE '[0-9A-F-]{36}' | head -1)
                [[ -z ${'$'}udid ]] && udid=${'$'}(xcrun simctl list devices available | grep -E '^ +iPhone' | head -1 | grep -oE '[0-9A-F-]{36}')
                [[ -z ${'$'}udid ]] && { echo "xcodebuild: error: No iOS simulator for the tests"; exit 1; }
                dest="id=${'$'}udid"
            """.trimIndent()
        }
        val chosen = scheme.ifBlank { schemeOf(project) }
        val result = apple.xcode(root, project, chosen, configuration.ifBlank { "Debug" }, action, target, progress)
        if (!result.success) return failure("Xcode $action of ${project.name}, scheme $chosen, failed", result)
        val summary = result.output.lines().map(String::trim).filter { it.startsWith("** ") || it.startsWith("Executed ") || it.startsWith("Test Suite ") }.takeLast(20)
        return "Xcode $action of ${project.name}, scheme $chosen, succeeded on ${apple.host} in ${result.milliseconds} ms.\n" + summary.joinToString("\n")
    }

    private fun failure(what: String, result: BuildResult) = "$what on ${apple.host} (${result.milliseconds} ms):\n" +
        AppleBuilds.problems(result.output).joinToString("\n") { "- $it" } + "\n\nEnd of the output:\n" + AppleBuilds.tail(result.output, 40, 4000)

    private fun resolve(path: String) = File(path).let { if (it.isAbsolute) it else root.resolve(path) }
    private fun image(path: String) = resolve(path).also { if (!it.isFile) throw AgentException("No image at $it") }
    private fun kotlinFile(path: String) = resolve(path).takeIf { it.isFile && it.extension == "kt" }?.canonicalFile ?: throw AgentException("No Kotlin file at ${resolve(path)}")
    private fun module(file: File) = PreviewModule.of(file) ?: throw AgentException("$file is not in a module of a Gradle build")

    companion object {
        /** The file with [code], or with previews of [composables], as if it were in the package of [context]. */
        internal fun scratch(code: String, composables: List<String>, context: String, name: String): String {
            val scanned = PreviewScanner.scanFile(context)
            fun imports(text: String) = text.lines().map(String::trim).filter { it.startsWith("import ") }
            val own = imports(code)
            val body = code.lines().filterNot { it.startsWith("package ") || it.trimStart().startsWith("import ") }.joinToString("\n").trim()
            val wrapped = if (Regex("""@Preview\w*""").containsMatchIn(body)) "" else {
                if (composables.isEmpty()) throw AgentException("The code has no @Preview function: add one, or name the composables to render.")
                composables.joinToString("") { "\n@Preview(name = \"$it\")\n@Composable\nfun ${it}AgentPreview() {\n    $it()\n}\n" }
            }
            val here = scanned.packageName.split('.').filter(String::isNotEmpty).joinToString(".") { "`$it`" }
            val all = own + listOf("import androidx.compose.runtime.*", "import dev.nucleusframework.composeswiftui.*") + imports(context) +
                listOfNotNull(here.takeIf(String::isNotEmpty)?.let { "import $it.*" })
            return "package ${listOf(here, "agentscratch", name).filter(String::isNotEmpty).joinToString(".")}\n\n${all.distinct().joinToString("\n")}\n\n$body\n$wrapped"
        }
    }
}

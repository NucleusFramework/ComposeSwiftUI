package dev.nucleusframework.composeswiftui.desktop.core

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.awt.image.BufferedImage
import java.io.File
import java.lang.ref.SoftReference
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO

/** Operating system helpers without AWT dependency. */
object HostOs {
    private val osName = System.getProperty("os.name").orEmpty().lowercase()
    val isMac: Boolean = "mac" in osName || "darwin" in osName
    val isWindows: Boolean = "win" in osName
    val isLinux: Boolean = "nux" in osName || "nix" in osName
}

/** A Gradle module that applies the Compose SwiftUI plugin. */
data class PreviewModule(val rootProjectPath: String, val moduleDir: String, val gradlePath: String) {
    /** Images and `results.json`, written by `renderComposeSwiftUIPreviews`. */
    val previewsDir: File get() = File(moduleDir, "build/composeSwiftUI/previews")

    /** Every preview of the module and where it is declared, written by `generateComposeSwiftUIPreviews`. */
    val manifestFile: File get() = File(moduleDir, "build/generated/composeSwiftUI/previews/previews.json")

    fun taskPath(task: String): String = if (gradlePath == ":") ":$task" else "$gradlePath:$task"
}

/** One rendered (or failed) preview variant, from `results.json`. */
data class RenderedPreview(
    val key: String,
    val id: String,
    val title: String,
    val group: String,
    val source: String,
    val device: String,
    val file: String?,
    val width: Int,
    val height: Int,
    val milliseconds: Int,
    val error: String?,
)

/** A compiler error or a Gradle failure of a render, with its location when it has one. */
data class BuildProblem(val message: String, val path: String? = null, val line: Int = 0, val column: Int = 0)

/** How a render ended. */
data class RenderOutcome(
    val success: Boolean,
    val problems: List<BuildProblem>,
    val milliseconds: Long,
    /** Gradle compiled the code (false: the running host rendered the last build). */
    val built: Boolean = true,
)

/** A call that produced a view: [function] called at [offset] of [file] (a file name), on 1-based [line]. */
data class LayoutCall(val function: String?, val file: String?, val line: Int, val offset: Int, val length: Int)

/** A view of a preview: its frame in points, and the calls that produced it, innermost first. */
data class LayoutNode(val x: Double, val y: Double, val width: Double, val height: Double, val calls: List<LayoutCall>) {
    val area: Double get() = width * height
    fun contains(px: Double, py: Double): Boolean = px >= x && py >= y && px < x + width && py < y + height
}

/** The views of a preview (`<key>.layout.json`, or the live preview's `inspect` answer), in points. */
class PreviewLayoutData(val width: Double, val height: Double, val nodes: List<LayoutNode>) {
    fun nodeAt(x: Double, y: Double, navigator: SourceNavigator): Pair<LayoutNode, ResolvedCall>? =
        nodes.filter { it.contains(x, y) }.sortedBy { it.area }
            .firstNotNullOfOrNull { node -> navigator.resolve(node.calls)?.let { node to it } }

    companion object {
        fun read(file: File): PreviewLayoutData? =
            if (file.isFile) runCatching { parse(JsonParser.parseString(file.readText()).asJsonObject) }.getOrNull() else null

        fun parse(json: JsonObject): PreviewLayoutData = PreviewLayoutData(
            json.get("width").asDouble,
            json.get("height").asDouble,
            json.getAsJsonArray("nodes").map { it.asJsonObject }.map { node ->
                LayoutNode(
                    node.get("x").asDouble,
                    node.get("y").asDouble,
                    node.get("width").asDouble,
                    node.get("height").asDouble,
                    node.getAsJsonArray("calls").map { it.asJsonObject }.map { call ->
                        LayoutCall(
                            call.get("function")?.takeIf { !it.isJsonNull }?.asString,
                            call.get("file")?.takeIf { !it.isJsonNull }?.asString,
                            call.get("line").asInt,
                            call.get("offset").asInt,
                            call.get("length").asInt,
                        )
                    },
                )
            },
        )
    }
}

/** A call located in a project file. */
data class ResolvedCall(val call: LayoutCall, val file: File) {
    val label: String get() = "${call.function ?: "view"} · ${file.name}:${call.line}"
}

/** A literal edited in the code since the last build. */
data class LiteralEdit(
    val file: String,
    val offset: Int,
    val function: String?,
    val kind: String,
    val old: String,
    val new: String,
) {
    fun toJson(): JsonObject = JsonObject().apply {
        addProperty("file", file)
        addProperty("offset", offset)
        addProperty("function", function)
        addProperty("kind", kind)
        addProperty("old", old)
        addProperty("new", new)
    }
}

/** Reads `results.json`, `previews.json` and cached preview images. */
object PreviewFiles {
    private val images = ConcurrentHashMap<String, SoftReference<BufferedImage>>()

    fun results(module: PreviewModule): List<RenderedPreview> = readJson(File(module.previewsDir, "results.json"))
        ?.getAsJsonArray("previews")
        ?.map { it.asJsonObject }
        ?.map {
            RenderedPreview(
                key = it.string("key"),
                id = it.string("id"),
                title = it.string("title"),
                group = it.string("group"),
                source = it.string("source"),
                device = it.string("device"),
                file = it.string("file").ifEmpty { null },
                width = it.int("width"),
                height = it.int("height"),
                milliseconds = it.int("milliseconds"),
                error = it.string("error").ifEmpty { null },
            )
        }
        .orEmpty()

    /** Qualified names of the previews declared in [path], by the last Gradle run. */
    fun manifestIds(module: PreviewModule, path: String): List<String> {
        val target = File(path).canonicalPath
        return readJson(module.manifestFile)
            ?.getAsJsonArray("previews")
            ?.map { it.asJsonObject }
            ?.filter { runCatching { File(it.string("source")).canonicalPath }.getOrNull() == target }
            ?.map { it.string("id") }
            .orEmpty()
    }

    /** Groups of every preview of the module, from the manifest. */
    fun manifestGroups(module: PreviewModule): Map<String, String> = readJson(module.manifestFile)
        ?.getAsJsonArray("previews")
        ?.flatMap { preview ->
            preview.asJsonObject.getAsJsonArray("variants").map {
                it.asJsonObject.let { v -> v.string("key") to v.string("group") }
            }
        }
        ?.toMap()
        .orEmpty()

    /** The image, decoded once per version of the file. */
    fun image(file: File): BufferedImage? {
        if (!file.isFile) return null
        val key = "${file.path}:${file.lastModified()}:${file.length()}"
        images[key]?.get()?.let { return it }
        return runCatching { ImageIO.read(file) }.getOrNull()?.also { images[key] = SoftReference(it) }
    }

    /** Finds all modules under [projectRoot] that have a `previews.json` manifest or apply the Compose SwiftUI plugin. */
    fun discoverModules(projectRoot: File): List<PreviewModule> {
        if (!projectRoot.isDirectory) return emptyList()
        val root = projectRoot.canonicalFile
        val ignored = setOf(".git", ".gradle", ".idea", "node_modules", ".kotlin", "DerivedData", "Pods", ".swiftpm")
        val byDir = LinkedHashMap<String, PreviewModule>()

        // 1. Modules that already generated a previews manifest (fastest & most accurate).
        root.walkTopDown()
            .onEnter { it.name !in ignored && (it.name != "build" || it == root) }
            .maxDepth(5)
            .filter { File(it, "build/generated/composeSwiftUI/previews/previews.json").isFile }
            .forEach { dir ->
                val module = toModule(root, dir)
                byDir[dir.canonicalPath] = module
            }

        // 2. Also detect modules whose build.gradle[.kts] mentions compose-swiftui / composeSwiftUI.
        root.walkTopDown()
            .onEnter { it.name !in ignored && it.name != "build" }
            .maxDepth(5)
            .filter {
                val buildFile = File(it, "build.gradle.kts").takeIf(File::isFile) ?: File(it, "build.gradle").takeIf(File::isFile)
                buildFile != null && dirIsPluginModule(buildFile)
            }
            .forEach { dir ->
                val canonical = dir.canonicalPath
                if (canonical !in byDir) byDir[canonical] = toModule(root, dir)
            }

        return byDir.values.sortedBy { it.gradlePath }
    }

    /** Resolves the innermost [PreviewModule] containing [file] within [projectRoot]. */
    fun moduleForFile(projectRoot: File, file: File): PreviewModule? {
        val target = file.canonicalFile
        val discovered = discoverModules(projectRoot)
        discovered.filter { target.path.startsWith(File(it.moduleDir).canonicalPath + File.separator) || target == File(it.moduleDir).canonicalFile }
            .maxByOrNull { it.moduleDir.length }
            ?.let { return it }

        // Fallback: walk up to the nearest build.gradle[.kts] inside projectRoot.
        val root = projectRoot.canonicalFile
        var dir: File? = if (target.isDirectory) target else target.parentFile
        while (dir != null && (dir == root || dir.path.startsWith(root.path + File.separator))) {
            if (File(dir, "build.gradle.kts").isFile || File(dir, "build.gradle").isFile) {
                return toModule(root, dir)
            }
            if (dir == root) break
            dir = dir.parentFile
        }
        return null
    }

    private fun toModule(root: File, dir: File): PreviewModule {
        val rel = dir.canonicalFile.relativeTo(root).invariantSeparatorsPath
        val gradlePath = if (rel.isEmpty()) ":" else ":" + rel.replace('/', ':')
        val gradleRoot = findGradleRoot(root, dir.canonicalFile)
        val relFromGradleRoot = dir.canonicalFile.relativeTo(gradleRoot).invariantSeparatorsPath
        val resolvedGradlePath = if (relFromGradleRoot.isEmpty()) ":" else ":" + relFromGradleRoot.replace('/', ':')
        return PreviewModule(gradleRoot.path, dir.canonicalPath, resolvedGradlePath.ifEmpty { gradlePath })
    }

    private fun findGradleRoot(projectRoot: File, moduleDir: File): File {
        var dir: File? = moduleDir
        while (dir != null && (dir == projectRoot || dir.path.startsWith(projectRoot.path + File.separator))) {
            if (File(dir, "settings.gradle.kts").isFile || File(dir, "settings.gradle").isFile) {
                return dir
            }
            if (dir == projectRoot) break
            dir = dir.parentFile
        }
        return projectRoot
    }

    private fun dirIsPluginModule(buildFile: File): Boolean = runCatching {
        val text = buildFile.readText()
        "compose-swiftui" in text || "composeSwiftUI" in text
    }.getOrDefault(false)

    private fun readJson(file: File): JsonObject? =
        if (file.isFile) runCatching { JsonParser.parseString(file.readText()).asJsonObject }.getOrNull() else null

    private fun JsonObject.string(name: String): String = get(name)?.takeIf { !it.isJsonNull }?.asString.orEmpty()
    private fun JsonObject.int(name: String): Int = get(name)?.takeIf { !it.isJsonNull }?.asInt ?: 0
}

package dev.nucleusframework.composeswiftui.agents

import com.google.gson.Gson
import dev.nucleusframework.composeswiftui.gradle.PreviewFunction
import dev.nucleusframework.composeswiftui.gradle.PreviewScanner
import java.io.File

/** A Gradle module with the Compose SwiftUI plugin, or that could have it. */
internal class PreviewModule(val root: File, val directory: File) {
    val path: String = ":" + directory.relativeTo(root).invariantSeparatorsPath.replace('/', ':')

    /** Images and `results.json`, written by `renderComposeSwiftUIPreviews`. */
    val images: File get() = directory.resolve("build/composeSwiftUI/previews")

    /** The folder of `previews.json`, written by `generateComposeSwiftUIPreviews`. */
    val generated: File get() = directory.resolve("build/generated/composeSwiftUI/previews")
    val request: File get() = directory.resolve("build/composeSwiftUI/previewHost/ide-request.json")

    fun task(name: String) = if (path == ":") ":$name" else "$path:$name"

    /** The previews of the sources, and of [more], a path and its text: what a build will find. */
    fun previews(more: Pair<String, String>? = null): List<PreviewFunction> = PreviewScanner.scanAll(
        directory.walkTopDown().onEnter { it == directory || it.name !in SKIPPED }.filter { it.isFile && it.extension == "kt" }
            .map { it.path to it.readText() }.toList() + listOfNotNull(more),
    )

    /** Every preview and its variants, of the last build. */
    fun manifest(): List<Map<String, Any?>> = list(generated.resolve("previews.json"))

    fun results(): List<Map<String, Any?>> = list(images.resolve("results.json"))

    @Suppress("UNCHECKED_CAST")
    private fun list(file: File) = runCatching { (Gson().fromJson(file.readText(), Map::class.java) as Map<String, Any?>)["previews"] as List<Map<String, Any?>> }.getOrDefault(emptyList())

    companion object {
        val SKIPPED = setOf("build", ".gradle", ".git", ".idea", ".kotlin", "node_modules", "Pods", "DerivedData", ".swiftpm")

        private fun File.has(vararg names: String) = names.any { resolve(it).isFile }
        fun isBuild(folder: File) = folder.has("settings.gradle.kts", "settings.gradle")

        /** The module with [file]: the first folder over it with a build script, in the first one with settings. */
        fun of(file: File): PreviewModule? {
            val folders = generateSequence(file.canonicalFile.parentFile) { it.parentFile }
            val module = folders.firstOrNull { it.has("build.gradle.kts", "build.gradle") } ?: return null
            val root = generateSequence(module) { it.parentFile }.firstOrNull(::isBuild) ?: return null
            return PreviewModule(root, module)
        }

        /** The modules of [root] that have built their previews. */
        fun built(root: File): List<PreviewModule> = root.walkTopDown().maxDepth(6).onEnter { it == root || it.name !in SKIPPED }
            .filter { it.isDirectory && it.resolve("build/generated/composeSwiftUI/previews/previews.json").isFile }
            .mapNotNull { of(it.resolve("build.gradle.kts")) }.toList()
    }
}

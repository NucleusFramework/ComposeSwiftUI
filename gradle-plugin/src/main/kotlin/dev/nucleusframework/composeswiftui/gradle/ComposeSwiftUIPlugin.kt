package dev.nucleusframework.composeswiftui.gradle

import dev.nucleusframework.composeswiftui.devices.DeviceGateway
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.TaskProvider
import org.gradle.work.DisableCachingByDefault
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.mpp.Framework
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType
import org.jetbrains.kotlin.konan.target.Family
import java.io.File

private val SKIPPED_DIRS = setOf("build", "DerivedData", "Pods", "ComposeSwiftUI", "ComposeSwiftUIIntegrations")
private val BUNDLE_EXTENSIONS = setOf("xcodeproj", "xcworkspace", "app", "framework", "bundle")

/** The `.xcassets` folders of the app's sources, not looking into build outputs, the renderer or other bundles. */
internal fun appAssetCatalogs(dir: File, depth: Int = 0): List<File> =
    dir.listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }.flatMap {
        when {
            it.extension == "xcassets" -> listOf(it)
            depth < 3 && it.name !in SKIPPED_DIRS && it.extension !in BUNDLE_EXTENSIONS -> appAssetCatalogs(it, depth + 1)
            else -> emptyList()
        }
    }

/** `composeSwiftUI { }` configuration (everything is optional). */
abstract class ComposeSwiftUIExtension {
    /**
     * Where the Swift renderer is written. Default: `$SRCROOT/ComposeSwiftUI` when Gradle runs from an
     * Xcode build phase, otherwise `<root>/iosApp/ComposeSwiftUI`.
     */
    abstract val swiftOutputDir: DirectoryProperty

    /** Kotlin framework imported by the renderer. Default: `baseName` of the first Apple framework. */
    abstract val frameworkName: Property<String>

    /** Library version added to `commonMain` (`appleMain` when the module has non-Apple targets). Default: the plugin version. */
    abstract val libraryVersion: Property<String>

    /**
     * Device of Xcode used by `renderComposeSwiftUIPreviews`, by name (or a simulator of that model, by name or UDID), or
     * `"mac"` to render on this Mac. No simulator is booted. Default: `iPhone 17`; the Mac in a module without an iOS
     * simulator target.
     */
    abstract val previewDevice: Property<String>

    /**
     * Opt-in framework renderers written to `ComposeSwiftUIIntegrations`, by file name without `.swift`
     * (`listOf("MapKit", "Charts", "HealthKitUI")`). Default: all of them. Listing only the ones the app uses keeps
     * the folder free of frameworks it doesn't link, so the whole folder can be added to the target.
     */
    abstract val integrations: ListProperty<String>

    /**
     * The app's asset catalogs (`.xcassets`) the previews use, so named colors and images (`Color("Brand")`,
     * `Image("logo")`) render as in the app. Default: the ones in the folder of [swiftOutputDir] (the app's sources),
     * when nothing is set.
     */
    abstract val previewAssetCatalogs: ConfigurableFileCollection

    /**
     * Rewrites the renderer on every Xcode build (`embedAndSign…AppleFrameworkForXcode`). Default: true. Set to false to
     * keep a renderer under version control that only changes when you run `syncComposeSwiftUIRenderer` (after
     * upgrading the library: a renderer older than the library may not know its newest views).
     */
    abstract val syncRendererOnBuild: Property<Boolean>

    /** Build type of the frameworks in the Swift package of `assembleComposeSwiftUIPackage`: `release` (default) or `debug`. */
    abstract val packageBuildType: Property<String>

    /**
     * The `.xcodeproj` or `.xcworkspace` of the app that `runComposeSwiftUISimulator` builds and runs, from the root of
     * the build. Default: the one in the folder of the renderer's app.
     */
    abstract val xcodeProject: Property<String>

    /** The scheme `runComposeSwiftUISimulator` builds. Default: the only one, or the one named like the project. */
    abstract val xcodeScheme: Property<String>

    /** The device of `runComposeSwiftUISimulator`: any iPhone or iPad of Xcode, by name. Default: `iPhone 17`. */
    abstract val simulatorDevice: Property<String>
}

/**
 * Compose SwiftUI in one line: adds `dev.nucleusframework:compose-swiftui`, applies the Compose
 * compiler, exports the library from every Apple framework, and writes the Swift renderer into the
 * Xcode project on every `embedAndSign…AppleFrameworkForXcode` run (the build phase of KMP apps).
 */
class ComposeSwiftUIPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val extension = project.extensions.create("composeSwiftUI", ComposeSwiftUIExtension::class.java)
        extension.libraryVersion.convention(BuildConfig.LIBRARY_VERSION)
        extension.packageBuildType.convention("release")
        extension.syncRendererOnBuild.convention(true)

        project.pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
            applyComposeCompiler(project)
            val kotlin = project.extensions.getByType(KotlinMultiplatformExtension::class.java)
            val coordinates = extension.libraryVersion.map { "dev.nucleusframework:compose-swiftui:$it" }

            // The library is published for Apple targets only: a module that also targets Android or the JVM gets it
            // in `appleMain` (or each Apple target's main source set without the default hierarchy).
            project.afterEvaluate {
                val apple = kotlin.targets.withType(KotlinNativeTarget::class.java).filter { it.konanTarget.family.isAppleFamily }
                val others = kotlin.targets.filter { it.platformType != KotlinPlatformType.common && it !in apple }
                val sourceSets = when {
                    others.isEmpty() -> listOf(kotlin.sourceSets.getByName("commonMain"))
                    else -> listOfNotNull(kotlin.sourceSets.findByName("appleMain"))
                        .ifEmpty { apple.map { it.compilations.getByName(KotlinCompilation.MAIN_COMPILATION_NAME).defaultSourceSet } }
                }
                sourceSets.forEach { sourceSet -> sourceSet.dependencies { api(coordinates.get()) } }
            }
            kotlin.targets.withType(KotlinNativeTarget::class.java).configureEach { target ->
                if (target.konanTarget.family.isAppleFamily) {
                    target.binaries.withType(Framework::class.java).configureEach { framework ->
                        // the Swift renderer uses the runtime classes through the app's framework
                        framework.export(coordinates.get())
                    }
                }
            }

            registerComposeUiDefaults(project, kotlin)
            registerSwiftPackage(project, kotlin, extension)
            val previews = registerPreviews(project, kotlin)
            registerSimulator(project, extension)
            registerT3Simulator(project, extension)
            registerMcpServer(project)
            registerPreviewRendering(project, kotlin, extension, previews)
            registerPreviewList(project, previews)
            val sync = project.tasks.register("syncComposeSwiftUIRenderer", SyncComposeSwiftUIRendererTask::class.java) { task ->
                task.group = "compose swiftui"
                task.description = "Writes the Compose SwiftUI renderer (Swift sources) into the Xcode project."
                task.outputDirectory.set(extension.swiftOutputDir.orElse(defaultOutputDir(project)))
                task.frameworkName.set(extension.frameworkName.orElse(project.provider { firstFrameworkName(kotlin) }))
                task.previewsSwiftFile.set(previews.flatMap { it.swiftOutputFile })
                task.integrations.set(extension.integrations)
            }
            // Before Xcode, which lists the files of the app when its build starts: a file of a new version would be missed.
            project.tasks.named("runComposeSwiftUISimulator", RunComposeSwiftUISimulatorTask::class.java) { task ->
                task.dependsOn(extension.syncRendererOnBuild.map { if (it && !task.app.isPresent) listOf(sync) else emptyList() })
            }
            // Runs with the KMP Xcode build phase, so the renderer always matches the library version.
            project.tasks.configureEach { task ->
                if ((task.name.startsWith("embedAndSign") && task.name.endsWith("AppleFrameworkForXcode")) ||
                    task.name == "embedSwiftExportForXcode"
                ) {
                    task.dependsOn(extension.syncRendererOnBuild.map { if (it) listOf(sync) else emptyList() })
                }
            }
        }
    }

    /**
     * `@Preview` support: the generated Kotlin file is compiled into every Apple framework (one copy per target,
     * so no source directory is shared between source sets), and the Swift file is copied by the sync task.
     */
    private fun registerPreviews(project: Project, kotlin: KotlinMultiplatformExtension) =
        project.tasks.register("generateComposeSwiftUIPreviews", GenerateComposeSwiftUIPreviewsTask::class.java) { task ->
            task.group = "compose swiftui"
            task.description = "Generates the Kotlin and Swift code that shows the @Preview composables in Xcode."
            task.sources.from(project.provider { previewSourceDirs(project, kotlin) + scratchDirs(project) })
            task.targetNames.set(project.provider { appleMainCompilations(kotlin).map { it.target.name } })
            task.kotlinOutputDirectory.set(project.layout.buildDirectory.dir("generated/composeSwiftUI/previews/kotlin"))
            task.swiftOutputFile.set(
                project.layout.buildDirectory.file("generated/composeSwiftUI/previews/${PreviewCodegen.SWIFT_FILE_NAME}"),
            )
            task.manifestFile.set(
                project.layout.buildDirectory.file("generated/composeSwiftUI/previews/${PreviewCodegen.MANIFEST_FILE_NAME}"),
            )
        }.also { previews ->
            kotlin.targets.withType(KotlinNativeTarget::class.java).configureEach { target ->
                if (target.konanTarget.family.isAppleFamily) {
                    target.compilations.named(KotlinCompilation.MAIN_COMPILATION_NAME) { compilation ->
                        compilation.defaultSourceSet.kotlin.srcDir(previews.flatMap { it.kotlinOutputDirectory.dir(target.name) })
                        // Scratch previews: throwaway code an agent renders without touching the sources.
                        compilation.defaultSourceSet.kotlin.srcDir(project.provider { scratchDirs(project) })
                    }
                }
            }
        }

    /**
     * `renderComposeSwiftUIPreviews`, run by the IntelliJ plugin. Uses the debug framework of the simulator target, and
     * that of the macOS target for the previews rendered on the Mac: only linked when some preview goes there, since
     * linking a framework is the slow part of a render.
     */
    private fun registerPreviewRendering(
        project: Project,
        kotlin: KotlinMultiplatformExtension,
        extension: ComposeSwiftUIExtension,
        previews: TaskProvider<GenerateComposeSwiftUIPreviewsTask>,
    ) {
        // The `device` arguments written in the preview sources: re-read on each build, without breaking the configuration cache.
        val sourceDevices = project.providers.of(PreviewDevicesSource::class.java) { spec ->
            spec.parameters.sources.from(project.provider { previewSourceDirs(project, kotlin) + scratchDirs(project) })
        }
        val platforms = project.provider {
            val ios = previewFramework(kotlin, HostPlatform.IOS)
            val mac = previewFramework(kotlin, HostPlatform.MAC)
            if (ios == null && mac == null) {
                throw GradleException(
                    "Compose SwiftUI previews need the `${previewTargetName(HostPlatform.IOS)}()` or " +
                        "`${previewTargetName(HostPlatform.MAC)}()` target with a debug framework binary: `binaries.framework { }`.",
                )
            }
            // A preview without `device` renders on `previewDevice`, else on the simulator, else on the Mac.
            val default = extension.previewDevice.orNull.orEmpty().ifEmpty { if (ios == null) MAC_DEVICE else "" }
            val devices = sourceDevices.get() + default
            PreviewFrameworks(
                ios = ios?.takeIf { devices.any { !it.equals(MAC_DEVICE, ignoreCase = true) } },
                mac = mac?.takeIf { devices.any { it.equals(MAC_DEVICE, ignoreCase = true) } },
            )
        }
        // A null mapping is an absent provider: the task's framework properties stay unset.
        val framework = platforms.map { it.ios }
        val macFramework = platforms.map { it.mac }
        project.tasks.register("renderComposeSwiftUIPreviews", RenderComposeSwiftUIPreviewsTask::class.java) { task ->
            val rootDir = project.rootDir
            val projectDir = project.projectDir
            task.group = "compose swiftui"
            task.description = "Renders the @Preview composables to PNG with the SwiftUI of iOS or of the Mac."
            task.dependsOn(platforms.map { listOfNotNull(it.ios?.linkTaskProvider, it.mac?.linkTaskProvider) })
            task.frameworkDirectory.set(project.layout.dir(framework.map { it.outputFile }))
            task.frameworkName.set(framework.map { it.baseName })
            task.staticFramework.set(framework.map { it.isStatic })
            task.linkerOpts.set(framework.map { if (it.isStatic) it.linkerOpts else emptyList() }.orElse(emptyList()))
            task.macFrameworkDirectory.set(project.layout.dir(macFramework.map { it.outputFile }))
            task.macFrameworkName.set(macFramework.map { it.baseName })
            task.macStaticFramework.set(macFramework.map { it.isStatic })
            task.macLinkerOpts.set(macFramework.map { if (it.isStatic) it.linkerOpts else emptyList() }.orElse(emptyList()))
            task.manifestFile.set(previews.flatMap { it.manifestFile })
            task.device.set(extension.previewDevice)
            task.integrations.set(extension.integrations)
            // Set by the IDE plugin: the previews of the open file, or one preview to run interactively.
            task.previewFilter.set(
                project.providers.gradleProperty("composeSwiftUI.previews")
                    .map { it.split(',').map(String::trim).filter(String::isNotEmpty) }
                    .orElse(emptyList()),
            )
            task.interactivePreview.set(project.providers.gradleProperty("composeSwiftUI.interactivePreview"))
            // For agents on the command line: the previews of some files, and the image(s) to compare them with.
            task.previewFiles.set(
                project.providers.gradleProperty("composeSwiftUI.previewFile")
                    .map { it.split(',').map(String::trim).filter(String::isNotEmpty).map { path -> userFile(rootDir, projectDir, path).canonicalPath } }
                    .orElse(emptyList()),
            )
            task.golden.set(project.providers.gradleProperty("composeSwiftUI.golden").map { userFile(rootDir, projectDir, it).absolutePath })
            task.settleMilliseconds.set(
                project.providers.gradleProperty("composeSwiftUI.previewSettleMs").map(String::toInt).orElse(1500),
            )
            // Compose Multiplatform resources, when the module uses them (the app bundle must carry them).
            // Wire the task's outputs, not the task itself: a Task can't be stored in the configuration cache.
            fun resources(of: org.gradle.api.provider.Provider<Framework>) = project.provider {
                val target = of.orNull?.target ?: return@provider project.files()
                // The module's own, and those of the modules it uses, which only the second task gathers.
                val names = listOf("assemble${target.name.replaceFirstChar { it.uppercase() }}MainResources", "${target.name}AggregateResources")
                project.files(names.filter { it in project.tasks.names }.map { project.tasks.named(it).get().outputs.files })
            }
            task.composeResources.from(resources(framework))
            // The ones set, else those of the app's sources: the folder the renderer is written to. Nothing here
            // captures the project, for the configuration cache.
            task.assetCatalogs.from(
                extension.previewAssetCatalogs.elements.zip(extension.swiftOutputDir.orElse(defaultOutputDir(project))) { set, renderer ->
                    if (set.isNotEmpty()) set.map { it.asFile } else appAssetCatalogs(renderer.asFile.parentFile)
                },
            )
            task.macComposeResources.from(resources(macFramework))
            task.workDirectory.set(project.layout.buildDirectory.dir("composeSwiftUI/previewHost"))
            task.outputDirectory.set(project.layout.buildDirectory.dir(PREVIEW_IMAGES_DIR))
        }
    }

    /** `runComposeSwiftUISimulator`: the app in a window of the Mac, without booting a simulator. */
    private fun registerSimulator(project: Project, extension: ComposeSwiftUIExtension) {
        project.tasks.register("runComposeSwiftUISimulator", RunComposeSwiftUISimulatorTask::class.java) { task ->
            val rootDir = project.rootDir
            val projectDir = project.projectDir
            fun property(name: String) = project.providers.gradleProperty("composeSwiftUI.$name")
            task.group = "compose swiftui"
            task.description = "Runs the app in a window of the Mac, without booting a simulator."
            task.app.set(property("app").map { userFile(rootDir, projectDir, it).absolutePath })
            task.xcodeProject.set(extension.xcodeProject.map { userFile(rootDir, projectDir, it).absolutePath })
            task.searchDirectory.set(project.layout.dir(extension.swiftOutputDir.orElse(defaultOutputDir(project)).map { it.asFile.parentFile }))
            task.scheme.set(property("xcodeScheme").orElse(extension.xcodeScheme))
            task.configuration.set(property("xcodeConfiguration").orElse("Debug"))
            task.device.set(property("simulatorDevice").orElse(extension.simulatorDevice).orElse("iPhone 17"))
            task.style.set(property("simulatorStyle").orElse("light"))
            task.language.set(property("simulatorLanguage"))
            // For agents and scripts: `;` between the commands, and no window.
            task.commands.set(
                property("simulatorCommands").map { it.split(';', '\n').map(String::trim).filter(String::isNotEmpty) }.orElse(emptyList()),
            )
            task.headless.set(property("simulatorHeadless").map(String::toBoolean).orElse(false))
            task.commandDirectory.set(rootDir)
            task.workDirectory.set(project.layout.buildDirectory.dir("composeSwiftUI/simulator"))
            task.outputs.upToDateWhen { false }
        }
    }

    /** `t3Simulator`: the simulators of Compose SwiftUI in the Device panel of T3 Code. */
    private fun registerT3Simulator(project: Project, extension: ComposeSwiftUIExtension) {
        project.tasks.register("t3Simulator", T3SimulatorTask::class.java) { task ->
            val rootDir = project.rootDir
            val projectDir = project.projectDir
            fun property(name: String) = project.providers.gradleProperty("composeSwiftUI.$name")
            task.group = "compose swiftui"
            task.description = "Shows the simulators in the Device panel of T3 Code, until it is stopped."
            task.remoteMac.set(property("remoteMac"))
            task.port.set(property("t3Port").map(String::toInt).orElse(DeviceGateway.DEFAULT_PORT))
            task.rootDirectory.set(rootDir)
            task.xcodeProject.set(extension.xcodeProject.map { userFile(rootDir, projectDir, it).absolutePath })
            task.scheme.set(property("xcodeScheme").orElse(extension.xcodeScheme))
            task.outputs.upToDateWhen { false }
        }
    }

    /** `composeSwiftUIMcpServer`: the previews and the Apple builds, for a coding agent. */
    private fun registerMcpServer(project: Project) {
        project.tasks.register("composeSwiftUIMcpServer", ComposeSwiftUIMcpServerTask::class.java) { task ->
            task.group = "compose swiftui"
            task.description = "Serves the previews and the Apple builds to the coding agent that starts it (MCP)."
            task.remoteMac.set(project.providers.gradleProperty("composeSwiftUI.remoteMac"))
            task.rootDirectory.set(project.rootDir)
            task.outputs.upToDateWhen { false }
        }
    }

    /** `listComposeSwiftUIPreviews`: every preview and its variants, for agents on the command line. */
    private fun registerPreviewList(project: Project, previews: TaskProvider<GenerateComposeSwiftUIPreviewsTask>) {
        project.tasks.register("listComposeSwiftUIPreviews", ListComposeSwiftUIPreviewsTask::class.java) { task ->
            val rootDir = project.rootDir
            val projectDir = project.projectDir
            task.group = "compose swiftui"
            task.description = "Lists the @Preview composables and their variants (-PcomposeSwiftUI.previewFile, -PcomposeSwiftUI.format=json)."
            task.manifestFile.set(previews.flatMap { it.manifestFile })
            task.previewFiles.set(
                project.providers.gradleProperty("composeSwiftUI.previewFile")
                    .map { it.split(',').map(String::trim).filter(String::isNotEmpty).map { path -> userFile(rootDir, projectDir, path).canonicalPath } }
                    .orElse(emptyList()),
            )
            task.format.set(project.providers.gradleProperty("composeSwiftUI.format").orElse("text"))
        }
    }

    private class PreviewFrameworks(val ios: Framework?, val mac: Framework?)

    private fun previewTargetName(platform: HostPlatform): String {
        val arm64 = System.getProperty("os.arch") == "aarch64"
        return when (platform) {
            HostPlatform.IOS -> if (arm64) "iosSimulatorArm64" else "iosX64"
            HostPlatform.MAC -> if (arm64) "macosArm64" else "macosX64"
        }
    }

    /** The debug framework the previews of [platform] render with, if the module has the target of this Mac. */
    private fun previewFramework(kotlin: KotlinMultiplatformExtension, platform: HostPlatform): Framework? {
        val targetName = previewTargetName(platform)
        val target = kotlin.targets.findByName(targetName) as? KotlinNativeTarget ?: return null
        return target.binaries.withType(Framework::class.java).firstOrNull { it.buildType == NativeBuildType.DEBUG }
            ?: throw GradleException("Compose SwiftUI previews need a debug framework on `$targetName`: `binaries.framework { }`.")
    }

    /**
     * Hand-written source directories compiled into every Apple framework (e.g. `commonMain`, `appleMain`,
     * `iosMain` for an iOS-only app), so a preview found there can be called from each target. Generated
     * directories (under the build directory) are skipped.
     */
    private fun previewSourceDirs(project: Project, kotlin: KotlinMultiplatformExtension): List<File> {
        val sourceSets = appleMainCompilations(kotlin)
            .map { it.allKotlinSourceSets.toSet() }
            .reduceOrNull { shared, sourceSet -> shared intersect sourceSet }
            .orEmpty()
        val buildDir = project.layout.buildDirectory.get().asFile
        return sourceSets.flatMap { it.kotlin.srcDirs }.filter { !it.startsWith(buildDir) }.sorted()
    }

    /**
     * The scratch directory of agents' throwaway previews, except in Xcode Release builds: a scratch file left behind
     * never ships. An empty directory adds no input, so builds with and without it share their compilations.
     */
    private fun scratchDirs(project: Project): List<File> =
        if (project.providers.environmentVariable("CONFIGURATION").orNull == "Release") emptyList() else listOf(project.layout.buildDirectory.dir(SCRATCH_DIR).get().asFile)

    private fun appleMainCompilations(kotlin: KotlinMultiplatformExtension) =
        kotlin.targets.withType(KotlinNativeTarget::class.java)
            .filter { it.konanTarget.family.isAppleFamily }
            .map { it.compilations.getByName(KotlinCompilation.MAIN_COMPILATION_NAME) }

    private fun applyComposeCompiler(project: Project) {
        try {
            project.pluginManager.apply("org.jetbrains.kotlin.plugin.compose")
        } catch (e: Exception) {
            throw GradleException(
                "Compose SwiftUI needs the Compose compiler plugin: add `kotlin(\"plugin.compose\")` " +
                    "(same version as Kotlin) to the plugins block of ${project.path}.",
                e,
            )
        }
        // Source information lets the IDE previews go from a view to its code and patch literals without a build.
        // Off in Xcode Release builds only, so Xcode Debug and the IDE share their compilations. A value set in
        // `composeCompiler { }` wins. (Reflection: the user's build may load the Compose plugin in another class loader.)
        val composeCompiler = project.extensions.findByName("composeCompiler") ?: return
        @Suppress("UNCHECKED_CAST")
        val includeSourceInformation = runCatching {
            composeCompiler.javaClass.getMethod("getIncludeSourceInformation").invoke(composeCompiler) as Property<Boolean>
        }.getOrNull() ?: return
        includeSourceInformation.convention(
            project.providers.environmentVariable("CONFIGURATION").map { it != "Release" }.orElse(true),
        )
    }

    private fun defaultOutputDir(project: Project) = project.layout.dir(
        project.provider {
            val srcRoot = System.getenv("SRCROOT")
            if (srcRoot != null) File(srcRoot, "ComposeSwiftUI") else project.rootDir.resolve("iosApp/ComposeSwiftUI")
        },
    )

    private fun firstFrameworkName(kotlin: KotlinMultiplatformExtension): String =
        kotlin.targets.withType(KotlinNativeTarget::class.java)
            .filter { it.konanTarget.family.isAppleFamily }
            .flatMap { it.binaries.withType(Framework::class.java) }
            .firstOrNull()?.baseName
            ?: throw GradleException(
                "Compose SwiftUI: no Apple framework binary found. Declare one, e.g. " +
                    "`iosArm64 { binaries.framework { baseName = \"Shared\" } }`, or set composeSwiftUI.frameworkName.",
            )

    internal companion object {
        /** Read by the IntelliJ plugin: keep in sync with `PreviewImages` there. */
        const val PREVIEW_IMAGES_DIR = "composeSwiftUI/previews"

        /** Scratch previews (under the build directory): compiled into the frameworks and scanned like the sources. */
        const val SCRATCH_DIR = "composeSwiftUI/scratch"

        /** `@Preview(device = "mac")`: rendered on this Mac. */
        const val MAC_DEVICE = RenderComposeSwiftUIPreviewsTask.MAC_HOST
    }

    private val Family.isAppleFamily: Boolean
        get() = this == Family.IOS || this == Family.OSX || this == Family.TVOS || this == Family.WATCHOS
}

/** Copies the renderer sources embedded in the plugin and writes `KotlinModule.swift`. */
@DisableCachingByDefault(because = "Writes into the Xcode project, outside the build directory")
abstract class SyncComposeSwiftUIRendererTask : DefaultTask() {
    @get:Internal
    abstract val outputDirectory: DirectoryProperty

    @get:Input
    abstract val frameworkName: Property<String>

    /** `ComposeSwiftUIPreviews.swift`, written next to the renderer. */
    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val previewsSwiftFile: RegularFileProperty

    @get:Input
    val rendererVersion: String = BuildConfig.LIBRARY_VERSION

    /** Integration files to write (names without `.swift`); empty: all. */
    @get:Input
    @get:Optional
    abstract val integrations: ListProperty<String>

    @TaskAction
    fun sync() {
        val out = outputDirectory.get().asFile
        val all = RendererResources.files()
        val files = all.filterNot { it.startsWith(INTEGRATIONS) }

        out.mkdirs()
        val wanted = files.toSet() + setOf("KotlinModule.swift", README, PreviewCodegen.SWIFT_FILE_NAME)
        // Remove files of an older renderer version (only inside our own folder).
        out.walkBottomUp().filter { it.isFile }.forEach { file ->
            if (file.relativeTo(out).invariantSeparatorsPath !in wanted) file.delete()
        }
        for (rel in files) {
            val bytes = RendererResources.read(rel)
            val target = out.resolve(rel)
            if (!target.exists() || !target.readBytes().contentEquals(bytes)) {
                target.parentFile.mkdirs()
                target.writeBytes(bytes)
            }
        }
        // Opt-in framework renderers, next to the renderer: add only the ones the app uses to its target.
        val integrationsOut = out.resolveSibling("ComposeSwiftUIIntegrations")
        val available = all.filter { it.startsWith(INTEGRATIONS) }
        val selected = integrations.orNull.orEmpty().toSet()
        val unknown = selected - available.map { it.removePrefix(INTEGRATIONS).removeSuffix(".swift") }.toSet()
        if (unknown.isNotEmpty()) {
            throw GradleException("Unknown Compose SwiftUI integrations $unknown; available: " +
                available.joinToString { it.removePrefix(INTEGRATIONS).removeSuffix(".swift") })
        }
        val written = available.filter { selected.isEmpty() || it.removePrefix(INTEGRATIONS).removeSuffix(".swift") in selected }
        // Integrations left out of the selection (or from older versions) go away; other files are the user's.
        val ours = available.map { it.removePrefix(INTEGRATIONS) }.toSet() + RETIRED_INTEGRATIONS
        integrationsOut.listFiles().orEmpty()
            .filter { it.name in ours && "$INTEGRATIONS${it.name}" !in written }
            .forEach { it.delete() }
        for (rel in written) {
            val bytes = RendererResources.read(rel)
            val target = integrationsOut.resolve(rel.removePrefix(INTEGRATIONS))
            if (!target.exists() || !target.readBytes().contentEquals(bytes)) {
                target.parentFile.mkdirs()
                target.writeBytes(bytes)
            }
        }
        writeIfChanged(out.resolve("KotlinModule.swift"), "@_exported import ${frameworkName.get()}\n")
        // The listed integrations are registered by ComposeGenerated.setUp(): no register…() call to write by hand.
        writeIfChanged(out.resolve(IntegrationsRegistration.FILE), IntegrationsRegistration.swift(written.map { rel ->
            rel.removePrefix(INTEGRATIONS).removeSuffix(".swift") to RendererResources.read(rel).decodeToString()
        }.takeIf { selected.isNotEmpty() }.orEmpty()))
        warnAboutMissingXcodeReferences(out)
        previewsSwiftFile.orNull?.asFile?.let { writeIfChanged(out.resolve(PreviewCodegen.SWIFT_FILE_NAME), it.readText()) }
        writeIfChanged(
            out.resolve(README),
            "Generated by the dev.nucleusframework.compose-swiftui Gradle plugin ($rendererVersion).\n" +
                "Do not edit: this folder is rewritten on every build. Add it once to your app target in Xcode.\n",
        )
        logger.lifecycle("Compose SwiftUI renderer $rendererVersion synced to $out (framework ${frameworkName.get()})")
    }

    private fun writeIfChanged(file: File, text: String) {
        if (!file.exists() || file.readText() != text) file.writeText(text)
    }

    /**
     * An Xcode project that lists the renderer's files one by one (instead of a synchronized folder) misses the files a
     * new version adds: name them, so the build doesn't fail later with an obscure "Cannot find … in scope".
     */
    private fun warnAboutMissingXcodeReferences(out: File) {
        val missing = XcodeProjects.missingRendererFiles(out)
        if (missing.isNotEmpty()) {
            logger.warn(
                "Compose SwiftUI: the Xcode project doesn't reference these renderer files: ${missing.joinToString()}. " +
                    "Add them to the app target, or turn the ComposeSwiftUI group into a folder (right-click › " +
                    "Convert to Folder) so new files are picked up automatically.",
            )
        }
    }

    private companion object {
        const val README = "README.txt"
        const val INTEGRATIONS = "integrations/"

        /** Integration files of older versions, split into one file per framework since. */
        val RETIRED_INTEGRATIONS = setOf("AppServices.swift", "SystemServices.swift")
    }
}

/**
 * Finds the `@Preview @Composable` functions and generates `ComposeSwiftUIPreviews` (Kotlin, one file per Apple
 * target) and `ComposeSwiftUIPreviews.swift` (the `#Preview`s and the gallery, copied into the Xcode project by
 * [SyncComposeSwiftUIRendererTask]). Files are still generated when there is no preview.
 */
@CacheableTask
abstract class GenerateComposeSwiftUIPreviewsTask : DefaultTask() {
    // Absolute: the manifest records where each preview is declared, for the IDE.
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.ABSOLUTE)
    abstract val sources: ConfigurableFileCollection

    @get:Input
    abstract val targetNames: ListProperty<String>

    @get:OutputDirectory
    abstract val kotlinOutputDirectory: DirectoryProperty

    @get:OutputFile
    abstract val swiftOutputFile: RegularFileProperty

    /** Previews and their variants, read by the host app that renders them (see [RenderComposeSwiftUIPreviewsTask]). */
    @get:OutputFile
    abstract val manifestFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val previews = PreviewScanner.scanAll(
            sources.asFileTree.matching { it.include("**/*.kt") }.files.sorted().map { it.path to it.readText() },
        )
        val entries = PreviewScanner.entries(previews)

        val kotlinRoot = kotlinOutputDirectory.get().asFile
        kotlinRoot.deleteRecursively()
        val kotlinCode = PreviewCodegen.kotlin(entries)
        for (target in targetNames.get()) {
            kotlinRoot.resolve("$target/${PreviewCodegen.OBJECT_NAME}.kt").apply { parentFile.mkdirs() }.writeText(kotlinCode)
        }
        swiftOutputFile.get().asFile.apply { parentFile.mkdirs() }.writeText(PreviewCodegen.swift(entries))
        manifestFile.get().asFile.apply { parentFile.mkdirs() }.writeText(PreviewCodegen.manifest(entries))
        logger.info("Compose SwiftUI: ${entries.size} preview(s): ${entries.joinToString { it.function.qualifiedName }}")
    }
}

/**
 * A path given on the command line: absolute, or relative to the root project (where `gradlew` runs) or to the module.
 * Takes the folders, not the project, which the configuration cache can't store.
 */
private fun userFile(rootDir: File, projectDir: File, path: String): File {
    val file = File(path)
    if (file.isAbsolute) return file
    return rootDir.resolve(path).takeIf { it.exists() } ?: projectDir.resolve(path)
}

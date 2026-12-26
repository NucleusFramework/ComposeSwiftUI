package dev.nucleusframework.composeswiftui.gradle

import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * Runs the iOS app in a window of this Mac, without booting a simulator: the app built for the iOS Simulator runs as a
 * plain process, on the UIKit and the SwiftUI of the simulator runtime installed with Xcode. See `SimulatorHost.m` and
 * `SimulatorDevice.m`, compiled here on the first run.
 *
 * The app is [app] when set, else the one of the Xcode project, built first with `xcodebuild`.
 */
@DisableCachingByDefault(because = "Runs an app in a window")
abstract class RunComposeSwiftUISimulatorTask : DefaultTask() {
    /** An `.app` already built for the iOS Simulator. */
    @get:Input
    @get:Optional
    abstract val app: Property<String>

    /** The `.xcodeproj` or `.xcworkspace`. Default: the one found beside the renderer. */
    @get:Input
    @get:Optional
    abstract val xcodeProject: Property<String>

    /** The folders where the Xcode project is looked for. */
    @get:Internal
    abstract val searchDirectory: DirectoryProperty

    /** The scheme to build. Default: the project's only one, or the one named like it. */
    @get:Input
    @get:Optional
    abstract val scheme: Property<String>

    @get:Input
    abstract val configuration: Property<String>

    /** A device of Xcode, by name: `iPhone 17`, `iPad Pro 11-inch (M5)`… */
    @get:Input
    abstract val device: Property<String>

    /** `light` or `dark`. */
    @get:Input
    abstract val style: Property<String>

    /** The language of the device, e.g. `he` or `fr-FR`. Default: the Mac's. */
    @get:Input
    @get:Optional
    abstract val language: Property<String>

    /** What to do instead of leaving the app to the user, e.g. `wait 2000`, `tap 200 400`, `screenshot a.png`. */
    @get:Input
    abstract val commands: ListProperty<String>

    /** No window: for [commands] on a Mac used for something else. */
    @get:Input
    abstract val headless: Property<Boolean>

    /** Relative paths of the commands start here. */
    @get:Internal
    abstract val commandDirectory: DirectoryProperty

    @get:Internal
    abstract val workDirectory: DirectoryProperty

    @TaskAction
    fun run() {
        if (style.get() !in setOf("light", "dark")) throw GradleException("Compose SwiftUI: simulatorStyle is \"light\" or \"dark\", not \"${style.get()}\"")
        val work = workDirectory.get().asFile.apply { mkdirs() }
        val simulator = MacSimulator.install()
        val bundle = app.orNull?.let(::File) ?: build(work)
        if (!bundle.resolve("Info.plist").isFile) throw GradleException("Compose SwiftUI: not an iOS app: $bundle")

        val command = buildList {
            addAll(simulator.command(bundle, device.get()) + listOf("--style", style.get()))
            addAll(listOf("--data", work.resolve("data/${bundle.nameWithoutExtension}").path))
            language.orNull?.let { addAll(listOf("--language", it)) }
            if (headless.get()) add("--headless")
        }
        logger.lifecycle("Compose SwiftUI: ${bundle.name} on ${device.get()}")
        follow(command)
    }

    /** Runs the window until it is closed, with the [commands] if there are some. */
    private fun follow(command: List<String>) {
        val process = ProcessBuilder(command).directory(commandDirectory.get().asFile).redirectErrorStream(true).start()
        try {
            val input = process.outputStream.bufferedWriter()
            if (commands.get().isNotEmpty()) {
                runCatching { (commands.get() + "quit").forEach { input.write(it + "\n") }; input.flush() }
            }
            // Not on this thread: cancelling the build interrupts `waitFor`, but not a read.
            val output = thread(name = "simulator-output") {
                runCatching { process.inputStream.bufferedReader().forEachLine { if (isWorthShowing(it)) logger.lifecycle(it) else logger.info(it) } }
            }
            val status = process.waitFor()
            output.join()
            if (status != 0) throw GradleException("Compose SwiftUI: the app ended with status $status")
        } finally {
            // Also when the build is cancelled: the processes of the simulator end with their host.
            process.destroy()
        }
    }

    /** Builds the app of the Xcode project for the simulator, in a folder of this task: Xcode's own builds are left alone. */
    private fun build(work: File): File {
        val project = xcodeProject.orNull?.let(::File) ?: findXcodeProject(searchDirectory.get().asFile)
            ?: throw GradleException(
                "Compose SwiftUI: no Xcode project in ${searchDirectory.get().asFile}. Set `composeSwiftUI { xcodeProject }`, or " +
                    "`-PcomposeSwiftUI.app=<path>` to an app built for the simulator.",
            )
        val open = arrayOf(if (project.extension == "xcworkspace") "-workspace" else "-project", project.path)
        val scheme = scheme.orNull ?: chooseScheme(exec(work, "xcodebuild", *open, "-list", "-json"), project.nameWithoutExtension)
        val derived = work.resolve("xcode")
        logger.lifecycle("Compose SwiftUI: building ${project.name}, scheme $scheme")
        exec(
            project.absoluteFile.parentFile, "xcodebuild", *open, "-scheme", scheme, "-configuration", configuration.get(), "-sdk", "iphonesimulator",
            "-destination", "generic/platform=iOS Simulator", "-derivedDataPath", derived.path, "ARCHS=arm64", "ONLY_ACTIVE_ARCH=NO",
            "ENABLE_DEBUG_DYLIB=NO", "CODE_SIGN_IDENTITY=-", "-quiet", "build",
        )
        val products = derived.resolve("Build/Products/${configuration.get()}-iphonesimulator")
        // The app itself, not the apps of its tests: the last one built.
        return products.listFiles { file -> file.extension == "app" && !file.name.endsWith("-Runner.app") }?.maxByOrNull { it.lastModified() }
            ?: throw GradleException("Compose SwiftUI: the scheme $scheme builds no app in $products")
    }

    private fun exec(directory: File, vararg command: String): String {
        logger.info(command.joinToString(" "))
        return runTool(directory, *command)
    }
}

/** The simulator of this Mac: an app for the iOS Simulator run as a plain process, by `SimulatorHost.m` and `SimulatorDevice.m`. */
internal class MacSimulator private constructor(private val runtime: String, private val host: File, private val library: File) {
    /** Runs [app] on [device], a device of Xcode by name. */
    fun command(app: File, device: String): List<String> = listOf(host.path, runtime, library.path, app.path, "--device", device)

    companion object {
        private const val RESOURCES = "dev/nucleusframework/composeswiftui/simulator"
        private val SOURCES = listOf("SimulatorDevice.m", "SimulatorHost.m")
        private val DEVICE_TYPES = File("/Library/Developer/CoreSimulator/Profiles/DeviceTypes")
        const val DEFAULT_DEVICE = "iPhone 17"

        /** Compiles the two programs for this Xcode, once per version: `clang` takes a few seconds. All projects share them. */
        fun install(): MacSimulator {
            if (!System.getProperty("os.name").startsWith("Mac")) throw GradleException("Compose SwiftUI: the simulator only runs on a Mac")
            if (System.getProperty("os.arch") != "aarch64") throw GradleException("Compose SwiftUI: the simulator needs a Mac with Apple silicon")
            val shared = File(System.getProperty("user.home"), ".compose-swiftui/simulator").apply { mkdirs() }
            val (runtime, xcode) = runtimeAndXcode(shared)
            val sources = SOURCES.associateWith { name ->
                MacSimulator::class.java.classLoader.getResourceAsStream("$RESOURCES/$name")!!.use { it.readBytes() }
            }
            val digest = MessageDigest.getInstance("SHA-256")
            sources.values.forEach(digest::update)
            digest.update(xcode.toByteArray())
            val directory = shared.resolve(digest.digest().joinToString("") { "%02x".format(it) }.take(16))
            val host = directory.resolve("SimulatorHost")
            val library = directory.resolve("SimulatorDevice.dylib")
            // Several builds can need it at once: whole, or not there.
            RandomAccessFile(shared.resolve("lock"), "rw").channel.use { channel ->
                synchronized(this) {
                    channel.lock().use {
                        if (!host.isFile || !library.isFile) compile(directory, sources, host, library)
                    }
                }
            }
            return MacSimulator(runtime, host, library)
        }

        /**
         * The files of the runtime and the version of Xcode. Asking for them takes half a second: the answer is kept as long as
         * neither Xcode nor its runtimes change.
         */
        private fun runtimeAndXcode(shared: File): Pair<String, String> {
            val simulators = File("/Library/Developer/CoreSimulator")
            val xcode = System.getenv("DEVELOPER_DIR")?.let(::File) ?: File("/var/db/xcode_select_link")
            val stamp = listOf(xcode.resolve("../version.plist"), simulators.resolve("Images/images.plist"), simulators.resolve("Volumes"), simulators.resolve("Profiles/Runtimes"))
                .joinToString(";") { file -> "${runCatching { file.canonicalPath }.getOrDefault(file.path)}:${file.lastModified()}" }
            val kept = shared.resolve("runtime.txt")
            val lines = runCatching { kept.readLines() }.getOrDefault(emptyList())
            if (lines.size == 3 && lines[0] == stamp && File(lines[1]).isDirectory) return lines[1] to lines[2]
            val runtime = runtimeRoot(runTool(shared, "xcrun", "simctl", "list", "runtimes", "-j"))
                ?: throw GradleException("Compose SwiftUI: Xcode has no iOS simulator runtime. Install one in Xcode > Settings > Components.")
            val version = runTool(shared, "xcodebuild", "-version").trim().replace("\n", " ")
            // In one move: several builds can write it at once.
            val new = File.createTempFile("runtime", null, shared).apply { writeText("$stamp\n$runtime\n$version\n") }
            java.nio.file.Files.move(new.toPath(), kept.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            return runtime to version
        }

        private fun compile(directory: File, sources: Map<String, ByteArray>, host: File, library: File) {
            directory.mkdirs()
            sources.forEach { (name, bytes) -> directory.resolve(name).writeBytes(bytes) }
            val quiet = arrayOf("-fobjc-arc", "-fmodules", "-O1", "-w")
            runTool(
                directory, "xcrun", "--sdk", "iphonesimulator", "clang", "-dynamiclib", *quiet, "-target", "arm64-apple-ios18.0-simulator",
                "-undefined", "dynamic_lookup", "SimulatorDevice.m", *frameworks("UIKit", "Metal", "QuartzCore", "IOSurface"), "-o", library.name,
            )
            runTool(directory, "xcrun", "--sdk", "macosx", "clang", *quiet, "SimulatorHost.m", *frameworks("Cocoa", "Metal", "QuartzCore", "IOSurface"), "-o", host.name)
        }

        private fun frameworks(vararg names: String) = names.flatMap { listOf("-framework", it) }.toTypedArray()

        /**
         * The device of Xcode called [wanted]: by its name, its [fileName], or the name or UDID of a simulator of that model.
         * Without one, [DEFAULT_DEVICE], or the newest iPhone of an Xcode that doesn't have it.
         */
        fun device(wanted: String?): String {
            val names = DEVICE_TYPES.list().orEmpty().filter { it.endsWith(".simdevicetype") }.map { it.removeSuffix(".simdevicetype") }
            return chooseDevice(wanted, names) { runTool(DEVICE_TYPES, "xcrun", "simctl", "list", "devices", "-j") }
        }
    }
}

/** The device [name] in the names of files, which the IDE also writes in shell commands: `iPad-mini-A17-Pro`. */
internal fun fileName(name: String) = name.split(Regex("[^A-Za-z0-9]+")).filter(String::isNotEmpty).joinToString("-")

/** See [MacSimulator.device]; [simulators] is the output of `simctl list devices -j`, asked for when no name matches. */
internal fun chooseDevice(wanted: String?, names: List<String>, simulators: () -> String): String {
    if (wanted == null) {
        return names.firstOrNull { it == MacSimulator.DEFAULT_DEVICE }
            ?: names.mapNotNull { name -> Regex("""iPhone (\d+)""").matchEntire(name)?.let { it.groupValues[1].toInt() to name } }.maxByOrNull { it.first }?.second
            ?: throw GradleException("Compose SwiftUI: Xcode has no iPhone. Install an iOS runtime in Xcode > Settings > Components.")
    }
    names.firstOrNull { it.equals(wanted, ignoreCase = true) }?.let { return it }
    names.firstOrNull { fileName(it) == wanted }?.let { return it }
    val json = simulators()
    val devices = (JsonSlurper().parseText(json.substring(json.indexOf('{').coerceAtLeast(0))) as Map<*, *>)["devices"] as? Map<*, *>
    val type = devices.orEmpty().values.flatMap { it as List<*> }.filterIsInstance<Map<*, *>>()
        .lastOrNull { it["name"] == wanted || it["udid"] == wanted }?.get("deviceTypeIdentifier")?.toString()?.substringAfterLast('.')
    // `iPhone-18-Pro` for `iPhone 18 Pro`.
    return names.firstOrNull { type != null && fileName(it) == fileName(type) }
        ?: throw GradleException("Compose SwiftUI: Xcode has no device \"$wanted\". It has: ${names.filter { it.startsWith("iP") }.sorted().joinToString()}")
}

private fun runTool(directory: File, vararg command: String): String {
    val process = ProcessBuilder(*command).directory(directory).redirectErrorStream(true)
        .apply { forgetXcodeBuild(environment()) }
        .start()
    try {
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        if (process.waitFor() != 0) throw GradleException("Compose SwiftUI: `${command.take(3).joinToString(" ")}` failed:\n$output")
        return output
    } finally {
        process.destroy()
    }
}

/**
 * A Gradle daemon started by the build phase of an Xcode project keeps its hundreds of variables, which `xcodebuild` takes
 * for build settings: only those that are not Xcode's stay.
 */
internal fun forgetXcodeBuild(environment: MutableMap<String, String>) {
    if ("XCODE_VERSION_ACTUAL" !in environment) return
    environment.keys.retainAll { name -> name in KEPT_VARIABLES || KEPT_PREFIXES.any(name::startsWith) }
}

private val KEPT_VARIABLES = setOf("HOME", "PATH", "USER", "LOGNAME", "SHELL", "TMPDIR", "LANG", "DEVELOPER_DIR", "JAVA_HOME", "ANDROID_HOME", "ANDROID_SDK_ROOT")
private val KEPT_PREFIXES = listOf("LC_", "GRADLE_", "ORG_GRADLE_", "SSH_")

/** Apple's frameworks complain of the services a booted simulator has and this one doesn't: only for `--info`. */
internal fun isWorthShowing(line: String) = NOISE.none { it in line }

private val NOISE = listOf(
    "is implemented in both", "nwi_state: registration failed", "Unable to bootstrap_check_in()", "simulator graphics quality override",
)

/** The files of the newest iOS runtime in the output of `simctl list runtimes -j`. */
internal fun runtimeRoot(json: String): String? {
    // A warning can come first, on the error stream.
    val runtimes = (JsonSlurper().parseText(json.substring(json.indexOf('{').coerceAtLeast(0))) as Map<*, *>)["runtimes"] as? List<*>
    return runtimes.orEmpty().filterIsInstance<Map<*, *>>()
        .filter { it["platform"] == "iOS" && it["isAvailable"] == true && it["runtimeRoot"] != null }
        .maxWithOrNull(compareBy(versionOrder) { it["version"].toString() })
        ?.get("runtimeRoot") as String?
}

private val versionOrder = Comparator<String> { a, b ->
    val x = a.split('.').map { it.toIntOrNull() ?: 0 }
    val y = b.split('.').map { it.toIntOrNull() ?: 0 }
    (0 until maxOf(x.size, y.size)).firstNotNullOfOrNull { i -> x.getOrElse(i) { 0 }.compareTo(y.getOrElse(i) { 0 }).takeIf { it != 0 } } ?: 0
}

/** The workspace, else the project, in [directory] or a folder of it. */
internal fun findXcodeProject(directory: File): File? {
    val folders = listOf(directory) + directory.listFiles { file -> file.isDirectory && file.extension.isEmpty() && !file.isHidden }.orEmpty().sorted()
    return folders.firstNotNullOfOrNull { folder ->
        val files = folder.listFiles().orEmpty().sorted()
        files.firstOrNull { it.extension == "xcworkspace" } ?: files.firstOrNull { it.extension == "xcodeproj" }
    }
}

/** The scheme to build, from the output of `xcodebuild -list -json`. */
internal fun chooseScheme(json: String, projectName: String): String {
    val list = JsonSlurper().parseText(json.substring(json.indexOf('{').coerceAtLeast(0))) as Map<*, *>
    val schemes = ((list["workspace"] ?: list["project"]) as? Map<*, *>)?.get("schemes") as? List<*>
    val names = schemes.orEmpty().map { it.toString() }
    return names.singleOrNull() ?: names.firstOrNull { it == projectName }
        ?: throw GradleException("Compose SwiftUI: which scheme? Set `composeSwiftUI { xcodeScheme }` to one of: ${names.joinToString(", ")}")
}

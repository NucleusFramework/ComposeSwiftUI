package dev.nucleusframework.composeswiftui.devices

import dev.nucleusframework.composeswiftui.gradle.forgetXcodeBuild
import dev.nucleusframework.composeswiftui.simulator.OwnSimulator
import org.gradle.api.logging.Logging
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal val deviceLog = Logging.getLogger("dev.nucleusframework.composeswiftui.devices")

/** Exit code and output (stdout and stderr together) of a command. */
internal data class ShellResult(val exitCode: Int, val output: String) {
    val success: Boolean get() = exitCode == 0
}

/**
 * Where the Apple tools run: this Mac, or the one reached with `ssh [remote]` (an alias of `~/.ssh/config` or `user@host`,
 * with key authentication). Commands run in a login zsh, to find Homebrew, the JDK and Xcode. OpenSSH keeps one connection
 * for all of them.
 */
internal class Mac(val remote: String?) {
    private val ssh = listOf(
        "ssh", "-o", "ControlMaster=auto", "-o", "ControlPath=${File(System.getProperty("java.io.tmpdir"), "csui-ssh-%C")}", "-o", "ControlPersist=600",
        "-o", "BatchMode=yes", "-o", "ConnectTimeout=10", "-o", "ServerAliveInterval=15",
    )

    val home: String by lazy { if (remote == null) System.getProperty("user.home") else run("print -r -- \$HOME").output.trim() }

    fun start(command: String): Process {
        val line = if (remote == null) listOf("/bin/zsh", "-lc", command) else ssh + listOf(remote, "/bin/zsh -lc ${shellQuote(command)}")
        return ProcessBuilder(line).redirectErrorStream(true).apply { forgetXcodeBuild(environment()) }.start()
    }

    fun run(command: String, input: ByteArray? = null, timeoutSeconds: Long = 120): ShellResult = finish(start(command), input, timeoutSeconds)

    /** Makes the [port] of the Mac one of this computer. */
    fun forward(port: Int): AutoCloseable {
        if (remote == null) return AutoCloseable {}
        fun control(operation: String) = finish(
            ProcessBuilder(ssh + listOf("-O", operation, "-L", "$port:127.0.0.1:$port", remote)).redirectErrorStream(true).start(), null, 30,
        )
        run("true", timeoutSeconds = 30)
        control("forward")
        return AutoCloseable { control("cancel") }
    }

    /** Copies the folder [local] to the folder [distant] of the Mac, except what is built, and what git ignores there. */
    fun upload(local: File, distant: String): ShellResult {
        run("mkdir -p ${shellQuote(distant)}", timeoutSeconds = 30).takeIf { !it.success }?.let { return it }
        val command = listOf("rsync", "-a", "-e", ssh.joinToString(" "), "--delete") + EXCLUDES.flatMap { listOf("--exclude", it) } +
            gitIgnored(local).flatMap { listOf("--filter", "P $it") } + listOf("$local/", "$remote:$distant/")
        return finish(ProcessBuilder(command).redirectErrorStream(true).start(), null, 600)
    }

    private fun finish(process: Process, input: ByteArray?, timeoutSeconds: Long): ShellResult {
        val output = StringBuilder()
        val reader = thread(isDaemon = true) { runCatching { output.append(process.inputStream.bufferedReader().readText()) } }
        runCatching { process.outputStream.use { stream -> input?.let(stream::write) } }
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1000)
            return ShellResult(-1, "$output\n(timed out after $timeoutSeconds s)")
        }
        reader.join()
        return ShellResult(process.exitValue(), output.toString())
    }

    companion object {
        const val BUILD_LOCK = ".compose-swiftui-build.lock"
        private val EXCLUDES = listOf(
            "build/", ".gradle/", ".kotlin/", ".idea/", ".git/", "*.iml", ".DS_Store", "local.properties", BUILD_LOCK,
            "xcuserdata/", "DerivedData/", ".swiftpm/", "Pods/",
        )
        private val SKIPPED = setOf("build", ".gradle", ".git", ".kotlin", ".idea", "node_modules", "DerivedData")

        /** The files git ignores, which the builds on the Mac write there: not to be deleted by a copy. */
        internal fun gitIgnored(root: File): List<String> = root.walkTopDown().onEnter { it == root || it.name !in SKIPPED }
            .filter { it.isFile && it.name == ".gitignore" }
            .flatMap { file ->
                val dir = file.parentFile.relativeTo(root).invariantSeparatorsPath.let { if (it.isEmpty()) "" else "/$it" }
                file.readLines().map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("!") }.flatMap { pattern ->
                    val path = pattern.removePrefix("/")
                    if ('/' in pattern.trimEnd('/')) listOf("$dir/$path") else listOf("$dir/$path", "$dir/**/$path")
                }
            }.distinct().toList()
    }
}

/** Quotes [text] as one zsh word. */
internal fun shellQuote(text: String): String = "'" + text.replace("'", "'\\''") + "'"

/** An Xcode project and its scheme with the app. */
internal class XcodeApp(val project: File, val scheme: String)

/** The iOS app of [root]: the one of its first Xcode project, a workspace before the project of its name. */
internal fun findXcodeApp(root: File): XcodeApp? {
    val skipped = setOf("build", ".gradle", ".git", ".idea", ".kotlin", "node_modules", "Pods", "DerivedData", ".swiftpm")
    fun walk(directory: File): Sequence<File> = directory.listFiles().orEmpty().filter(File::isDirectory).sortedBy { it.name }.asSequence().flatMap { child ->
        when {
            child.extension == "xcodeproj" || child.extension == "xcworkspace" -> sequenceOf(child)
            child.name in skipped -> emptySequence()
            else -> walk(child)
        }
    }
    val first = walk(root).firstOrNull() ?: return null
    val project = File(first.parentFile, "${first.nameWithoutExtension}.xcworkspace").takeIf(File::isDirectory) ?: first
    return XcodeApp(project, schemeOf(project))
}

/** The shared scheme named like [project], or the first one. */
internal fun schemeOf(project: File): String {
    val shared = File(project, "xcshareddata/xcschemes").list().orEmpty().filter { it.endsWith(".xcscheme") }.map { it.removeSuffix(".xcscheme") }.sorted()
    return project.nameWithoutExtension.takeIf { it in shared || shared.isEmpty() } ?: shared.first()
}

/** Builds an iOS app on [mac] and runs it on a simulator of its own, until [stop]. */
internal class DeviceApp(private val mac: Mac) {
    @Volatile private var process: Process? = null
    @Volatile private var run = 0

    /**
     * The app keeps its files in the folder [data]. [served] is given the port of the Mac its screen is on. Returns once it
     * has ended, with the exit code.
     */
    fun run(root: File, app: XcodeApp, device: String, data: String, onLine: (String) -> Unit, served: (Int) -> Unit): Int {
        val mine = synchronized(this) { stop(); run }
        val project = app.project.canonicalFile
        // The whole repository: the build can use folders beside the one of Gradle.
        val base = if (project.startsWith(root.canonicalFile)) root.canonicalFile else project.parentFile
        val copied = generateSequence(base) { it.parentFile }.firstOrNull { File(it, ".git").exists() } ?: base
        val distant = "${mac.home}/.compose-swiftui/projects/${copied.name.replace(Regex("[^A-Za-z0-9._-]"), "_")}-${Integer.toHexString(copied.path.hashCode())}"
        if (mac.remote != null) {
            onLine("Copying the project to ${mac.remote}…")
            val copy = mac.upload(copied, distant)
            if (!copy.success) { onLine("The copy failed:\n${copy.output}"); return copy.exitCode }
        }
        val path = if (mac.remote == null) project.path else "$distant/${project.relativeTo(copied).invariantSeparatorsPath}"
        val derivedData = "${mac.home}/.compose-swiftui/DerivedData/${Integer.toHexString(project.path.hashCode())}"
        val lock = if (mac.remote != null) "$distant/${Mac.BUILD_LOCK}" else "${mac.home}/.compose-swiftui/locks/${Integer.toHexString(base.path.hashCode())}.lock"
        val port = ServerSocket(0).use { it.localPort }
        val simulator = OwnSimulator.install { command, input -> mac.run(command, input).let { it.exitCode to it.output } }
        val folder = "${mac.home}/.compose-swiftui/devices/$data"
        val script = OwnSimulator.runFunction(simulator, device, port, path, app.scheme, "Debug", derivedData, lock, folder) + "\n" + """
            exec 3<&0
            ( cat <&3 >/dev/null 2>&1
              # Leaves the app as Home does, for it to save what it has to.
              pkill -f ${shellQuote("[S]imulatorHost .*--data $folder/")} && sleep 3
              pkill -P ${'$'}${'$'} ) </dev/null >/dev/null 2>&1 &
            watcher=${'$'}!
            run; code=${'$'}?
            pkill -P ${'$'}watcher; kill ${'$'}watcher 2>/dev/null
            exit ${'$'}code
        """.trimIndent()
        val started = synchronized(this) {
            // Stopped while the project was being copied.
            if (mine != run) return -1
            mac.start("mkdir -p ${shellQuote(derivedData)} ${shellQuote(lock.substringBeforeLast('/'))} && $script").also { process = it }
        }
        runCatching {
            started.inputStream.bufferedReader().forEachLine { line ->
                if ("simulator: listening on $port" in line) served(port)
                onLine(if (mac.remote == null) line else line.replace(distant, copied.path))
            }
        }
        return runCatching { started.waitFor() }.getOrDefault(-1)
    }

    @Synchronized
    fun stop() {
        run++
        val running = process ?: return
        process = null
        runCatching { running.outputStream.close() }
        running.destroy()
    }
}

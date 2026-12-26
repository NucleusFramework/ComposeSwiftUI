package dev.nucleusframework.composeswiftui.mac

import dev.nucleusframework.composeswiftui.gradle.forgetXcodeBuild
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The Mac called [remote], else this computer when it is one. */
internal fun macOf(remote: String?): Mac? {
    val name = remote?.trim()?.takeIf(String::isNotEmpty)
    return if (name != null || System.getProperty("os.name").startsWith("Mac")) Mac(name) else null
}

internal val NO_MAC: String get() = "this needs a Mac. Say which one in ${File(System.getProperty("user.home"), ".gradle/gradle.properties")}, " +
    "as `ssh` takes it:\ncomposeSwiftUI.remoteMac=user@my-mac.local"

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

    /** Asked again when it couldn't be read. */
    val home: String by lazy {
        if (remote == null) return@lazy System.getProperty("user.home")
        val answer = run("print -r -- \$HOME")
        answer.output.trim().lines().last().takeIf { answer.success && it.startsWith("/") } ?: throw IOException("The Mac $remote can't be reached: ${answer.output.trim()}")
    }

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
        for (step in listOf({ run("true", timeoutSeconds = 30) }, { control("forward") })) {
            step().let { if (!it.success) throw IOException("The port $port of $remote can't be reached: ${it.output.trim()}") }
        }
        return AutoCloseable { control("cancel") }
    }

    /** `rsync` from [source] to [target], one of them on the Mac, written with [distant]. */
    fun copy(options: List<String>, source: String, target: String): ShellResult =
        finish(ProcessBuilder(listOf("rsync", "-a", "-e", ssh.joinToString(" ")) + options + listOf(source, target)).redirectErrorStream(true).start(), null, 600)

    fun distant(path: String) = "$remote:$path"

    private fun finish(process: Process, input: ByteArray?, timeoutSeconds: Long): ShellResult {
        val output = StringBuilder()
        val reader = thread(isDaemon = true) { runCatching { output.append(process.inputStream.bufferedReader().readText()) } }
        // Beside the wait: a command that doesn't read would hold it past its time.
        if (input == null) runCatching { process.outputStream.close() }
        else thread(isDaemon = true) { runCatching { process.outputStream.use { it.write(input) } } }
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1000)
            return ShellResult(-1, "$output\n(timed out after $timeoutSeconds s)")
        }
        reader.join()
        return ShellResult(process.exitValue(), output.toString())
    }
}

/**
 * The files of the Gradle build or the Xcode project in [folder], as the Mac sees them: the same ones on this Mac, a copy of the
 * whole repository on another, as a build can use folders beside its own.
 */
internal class MacCopy(val mac: Mac, folder: File) {
    private val here = folder.canonicalFile
    private val copied = if (mac.remote == null) here else generateSequence(here) { it.parentFile }.firstOrNull { File(it, ".git").exists() } ?: here

    /** The folder of the copy on the Mac. */
    private val there: String by lazy {
        "${mac.home}/.compose-swiftui/projects/${copied.name.replace(Regex("[^A-Za-z0-9._-]"), "_")}-${Integer.toHexString(copied.path.hashCode())}"
    }

    /** `/tmp` is a link on a Mac: the compilers can name the files by their real path. */
    private val realThere: String by lazy {
        mac.run("cd ${shellQuote(there)} && pwd -P", timeoutSeconds = 30).takeIf { it.success }?.output?.trim()?.takeIf { it.startsWith("/") } ?: there
    }

    /** Taken with `lockf` by what builds there: one build at a time. */
    val lock: String get() = if (mac.remote != null) "$there/$BUILD_LOCK" else "${mac.home}/.compose-swiftui/locks/${Integer.toHexString(here.path.hashCode())}.lock"

    fun onMac(file: File): String = if (mac.remote == null) file.path else file.canonicalFile.relativeTo(copied).invariantSeparatorsPath.let { if (it.isEmpty()) there else "$there/$it" }

    /** [text] of the Mac with the paths of here. */
    fun toHere(text: String): String = if (mac.remote == null) text else text.replace(there, copied.path).replace(realThere, copied.path)

    /** Sends what changed, except what is built. What git ignores isn't deleted there: the builds on the Mac write it. */
    @Synchronized
    fun send(): ShellResult {
        if (mac.remote == null) return ShellResult(0, "")
        mac.run("mkdir -p ${shellQuote(there)}", timeoutSeconds = 30).takeIf { !it.success }?.let { return it }
        val options = listOf("--delete") + EXCLUDES.flatMap { listOf("--exclude", it) } + gitIgnored(copied).flatMap { listOf("--filter", "P $it") }
        return mac.copy(options, "${copied.path}/", mac.distant("$there/"))
    }

    /** Sends one [file], also of those [send] leaves. */
    fun send(file: File): ShellResult {
        if (mac.remote == null) return ShellResult(0, "")
        val path = onMac(file)
        return mac.run("mkdir -p ${shellQuote(path.substringBeforeLast('/'))} && cat > ${shellQuote(path)}", file.readBytes(), 30)
    }

    /** Deletes on the Mac what was sent there, when it is a copy. */
    fun forget(file: File): ShellResult =
        if (mac.remote == null) ShellResult(0, "") else mac.run("rm -rf ${shellQuote(onMac(file))}", timeoutSeconds = 30)

    /** Brings the folder [folder] back from the Mac, with the paths of here in its texts. Empties it when the Mac has none. */
    fun bring(folder: File): ShellResult {
        if (mac.remote == null) return ShellResult(0, "")
        folder.mkdirs()
        val result = mac.copy(listOf("--delete"), mac.distant("${onMac(folder)}/"), "${folder.path}/")
        if (!result.success && "No such file or directory" in result.output) {
            folder.listFiles().orEmpty().forEach(File::deleteRecursively)
            return ShellResult(0, "")
        }
        folder.listFiles { file -> file.extension in setOf("json", "txt", "md") }.orEmpty().forEach { file ->
            val text = file.readText()
            toHere(text).takeIf { it != text }?.let(file::writeText)
        }
        return result
    }

    companion object {
        private const val BUILD_LOCK = ".compose-swiftui-build.lock"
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

/** The Xcode projects of [root]; a workspace stands for the project of its name beside it. */
internal fun findXcodeApps(root: File): List<File> {
    val skipped = setOf("build", ".gradle", ".git", ".idea", ".kotlin", "node_modules", "Pods", "DerivedData", ".swiftpm")
    fun walk(directory: File): List<File> = directory.listFiles().orEmpty().filter(File::isDirectory).sortedBy { it.name }.flatMap { child ->
        when {
            child.extension == "xcodeproj" || child.extension == "xcworkspace" -> listOf(child)
            child.name in skipped -> emptyList()
            else -> walk(child)
        }
    }
    val found = walk(root)
    return found.filterNot { it.extension == "xcodeproj" && it.resolveSibling("${it.nameWithoutExtension}.xcworkspace") in found }
}

/** The iOS app of [root]: the one of its first Xcode project. */
internal fun findXcodeApp(root: File): XcodeApp? = findXcodeApps(root).firstOrNull()?.let { XcodeApp(it, schemeOf(it)) }

/** The shared scheme named like [project], or the first one. */
internal fun schemeOf(project: File): String {
    val shared = File(project, "xcshareddata/xcschemes").list().orEmpty().filter { it.endsWith(".xcscheme") }.map { it.removeSuffix(".xcscheme") }.sorted()
    return project.nameWithoutExtension.takeIf { it in shared || shared.isEmpty() } ?: shared.first()
}

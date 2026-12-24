package dev.nucleusframework.composeswiftui.desktop.core

import java.io.File
import java.util.concurrent.TimeUnit

/** Exit code and output (stdout and stderr together) of a command. */
data class ShellResult(val exitCode: Int, val output: String) {
    val success: Boolean get() = exitCode == 0
}

/**
 * Where the Apple tools run: this Mac ([LocalMacShell]), or a Mac reached over SSH from Linux or Windows
 * ([SshMacShell]). Commands run in a login zsh shell so they find Homebrew, JDK, and Xcode on `PATH`.
 */
interface MacShell {
    val isRemote: Boolean
    val home: String

    fun run(command: String, input: ByteArray? = null, timeoutSeconds: Long = 120): ShellResult
    fun start(command: String): Process
    fun forward(port: Int): AutoCloseable
}

/** The Apple tools on this Mac. */
object LocalMacShell : MacShell {
    override val isRemote = false
    override val home: String = System.getProperty("user.home")

    override fun run(command: String, input: ByteArray?, timeoutSeconds: Long): ShellResult =
        start(command).waitForResult(input, timeoutSeconds)

    override fun start(command: String): Process =
        ProcessBuilder("/bin/zsh", "-lc", command).redirectErrorStream(true).start()

    override fun forward(port: Int): AutoCloseable = AutoCloseable {}
}

/**
 * The Apple tools of a Mac reached with `ssh [destination]` (an alias of `~/.ssh/config` or `user@host`, with key
 * authentication). OpenSSH connection sharing keeps one connection warm for commands and port forwards.
 */
class SshMacShell(val destination: String) : MacShell {
    override val isRemote = true

    private val controlPath = File(System.getProperty("java.io.tmpdir"), "csui-ssh-%C").path

    val sshOptions: List<String> = listOf(
        "-o", "ControlMaster=auto",
        "-o", "ControlPath=$controlPath",
        "-o", "ControlPersist=600",
        "-o", "BatchMode=yes",
        "-o", "ConnectTimeout=10",
        "-o", "ServerAliveInterval=15",
    )

    val rsyncShell: String get() = (listOf("ssh") + sshOptions).joinToString(" ")

    override fun run(command: String, input: ByteArray?, timeoutSeconds: Long): ShellResult =
        start(command).waitForResult(input, timeoutSeconds)

    override fun start(command: String): Process =
        ProcessBuilder(listOf("ssh") + sshOptions + listOf(destination, "/bin/zsh -lc ${shellQuote(command)}"))
            .redirectErrorStream(true)
            .start()

    override fun forward(port: Int): AutoCloseable {
        val spec = "$port:127.0.0.1:$port"
        run("true", timeoutSeconds = 30)
        control("forward", spec)
        return AutoCloseable { control("cancel", spec) }
    }

    private fun control(operation: String, spec: String) {
        ProcessBuilder(listOf("ssh") + sshOptions + listOf("-O", operation, "-L", spec, destination))
            .redirectErrorStream(true)
            .start()
            .waitForResult(null, 30)
    }

    override val home: String by lazy { run("print -r -- \$HOME").output.trim() }

    /** Checks that the Mac answers, returning macOS and Xcode versions or the error. */
    fun check(): ShellResult = run("sw_vers -productVersion && xcodebuild -version | head -1", timeoutSeconds = 30)
}

internal fun Process.waitForResult(input: ByteArray?, timeoutSeconds: Long): ShellResult {
    val output = StringBuilder()
    val reader = Thread { output.append(inputStream.bufferedReader().readText()) }.apply { isDaemon = true; start() }
    runCatching { outputStream.use { stream -> input?.let(stream::write) } }
    if (!waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
        destroyForcibly()
        reader.join(1000)
        return ShellResult(-1, output.toString() + "\n(timed out after $timeoutSeconds s)")
    }
    reader.join()
    return ShellResult(exitValue(), output.toString())
}

/** Quotes [text] as one zsh word. */
fun shellQuote(text: String): String = "'" + text.replace("'", "'\\''") + "'"

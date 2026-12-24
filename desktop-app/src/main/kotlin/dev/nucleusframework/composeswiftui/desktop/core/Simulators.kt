package dev.nucleusframework.composeswiftui.desktop.core

import com.google.gson.JsonParser
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** An iOS simulator on the local or remote Mac. */
data class Simulator(val udid: String, val name: String, val runtime: String, val state: String) {
    val booted: Boolean get() = state == "Booted"

    override fun toString(): String = "$name ($runtime)" + if (booted) " — booted" else ""
}

/** Manages iOS simulators through `xcrun simctl` and the native helpers (`simbutton`, `simstream`). */
class Simulators(private val shell: MacShell) {
    fun list(): List<Simulator> {
        val result = shell.run("xcrun simctl list devices available -j", timeoutSeconds = 60)
        if (!result.success) error(result.output.trim())
        val start = result.output.indexOf('{')
        if (start < 0) return emptyList()
        val devices = JsonParser.parseString(result.output.substring(start)).asJsonObject.getAsJsonObject("devices")
        return devices.entrySet().flatMap { (runtime, list) ->
            val label = Regex("""(\w+?)-(\d+)-(\d+)""").find(runtime.substringAfterLast('.'))
                ?.destructured?.let { (os, major, minor) -> "$os $major.$minor" } ?: runtime.substringAfterLast('.')
            list.asJsonArray.map { it.asJsonObject }.map {
                Simulator(it.get("udid").asString, it.get("name").asString, label, it.get("state").asString)
            }
        }.filter { it.runtime.startsWith("iOS") || it.runtime.startsWith("iPadOS") }
            .sortedWith(
                compareByDescending<Simulator> { it.booted }
                    .thenBy { it.name == PREVIEWS_SIMULATOR }
                    .thenByDescending { it.runtime }
                    .thenBy { it.name },
            )
    }

    fun boot(udid: String): ShellResult =
        shell.run("xcrun simctl boot ${shellQuote(udid)} 2>/dev/null; xcrun simctl bootstatus ${shellQuote(udid)} -b", timeoutSeconds = 300)

    fun shutdown(udid: String): ShellResult = shell.run("xcrun simctl shutdown ${shellQuote(udid)}", timeoutSeconds = 120)

    enum class Button(val usage: Int) {
        LOCK(0x30),
        VOLUME_UP(0xE9),
        VOLUME_DOWN(0xEA),
    }

    fun press(udid: String, button: Button) {
        val binary = installButtonHelper(shell)
        val result = shell.run("${shellQuote(binary)} ${shellQuote(udid)} c ${Integer.toHexString(button.usage)}", timeoutSeconds = 30)
        if (!result.success) error(result.output.trim().ifEmpty { "Couldn't press the button" })
    }

    fun rotate(udid: String, left: Boolean): ShellResult =
        shell.run("xcrun devicectl device orientation rotate --device ${shellQuote(udid)} ${if (left) "left" else "right"}", timeoutSeconds = 30)

    fun shake(udid: String): ShellResult =
        shell.run("xcrun simctl spawn ${shellQuote(udid)} notifyutil -p com.apple.UIKit.SimulatorShake", timeoutSeconds = 30)

    fun isDark(udid: String): Boolean =
        shell.run("xcrun simctl ui ${shellQuote(udid)} appearance", timeoutSeconds = 30).output.trim() == "dark"

    fun setDark(udid: String, dark: Boolean): ShellResult =
        shell.run("xcrun simctl ui ${shellQuote(udid)} appearance ${if (dark) "dark" else "light"}", timeoutSeconds = 30)

    fun screenshot(udid: String, display: Int? = null): ByteArray {
        val option = display?.let { "--display=$it " }.orEmpty()
        val result = shell.run(
            "d=\$(mktemp -d) && xcrun simctl io ${shellQuote(udid)} screenshot $option--type=png \"\$d/s.png\" >/dev/null 2>&1 && base64 < \"\$d/s.png\"; rm -rf \"\$d\"",
            timeoutSeconds = 60,
        )
        val png = Base64.getMimeDecoder().decode(result.output.trim())
        if (png.size < 8) error("Couldn't take the screenshot")
        return png
    }

    private companion object {
        const val PREVIEWS_SIMULATOR = "Compose SwiftUI Previews"
    }
}

private fun helperResource(name: String): String =
    Simulators::class.java.getResource("/dev/nucleusframework/composeswiftui/remote/$name")!!.readText()

private fun sha256Short(vararg texts: String): String =
    MessageDigest.getInstance("SHA-256").digest(texts.joinToString("\u0000").toByteArray())
        .joinToString("") { "%02x".format(it) }.take(16)

private fun installButtonHelper(shell: MacShell): String {
    val source = helperResource("simbutton.swift")
    val api = helperResource("CoreDevice.swiftinterface")
    val dir = "${shell.home}/.compose-swiftui/bin"
    val binary = "$dir/simbutton-${sha256Short(source, api)}"
    val module = "$binary.stub/CoreDevice.swiftmodule"
    val frameworks = "/Library/Developer/PrivateFrameworks"
    val write = """
        [[ -x ${shellQuote(binary)} ]] && exit 0
        mkdir -p ${shellQuote(module)} && printf %s ${shellQuote(api)} > ${shellQuote("$module/arm64-apple-macos.swiftinterface")} &&
        cp ${shellQuote("$module/arm64-apple-macos.swiftinterface")} ${shellQuote("$module/x86_64-apple-macos.swiftinterface")} &&
        cat > ${shellQuote("$binary.swift")} &&
        xcrun swiftc -O -I ${shellQuote("$binary.stub")} -F $frameworks -framework CoreDevice -framework CoreDeviceUtilities \
          -Xlinker -rpath -Xlinker $frameworks ${shellQuote("$binary.swift")} -o ${shellQuote(binary)}
    """.trimIndent()
    val result = shell.run(write, source.toByteArray(), timeoutSeconds = 300)
    if (!result.success) error("Couldn't build the button helper on the Mac:\n${result.output}")
    return binary
}

/** Streams a booted simulator screen over loopback TCP (forwarded over SSH when using a remote Mac). */
class SimulatorStream private constructor(
    val port: Int,
    private val process: Process,
    private val forward: AutoCloseable,
) : AutoCloseable {
    val isAlive: Boolean get() = process.isAlive

    override fun close() {
        runCatching { forward.close() }
        runCatching { process.outputStream.close() }
        process.destroy()
    }

    companion object {
        private val source: String by lazy { helperResource("simstream.m") }

        fun install(shell: MacShell): String {
            val dir = "${shell.home}/.compose-swiftui/bin"
            val binary = "$dir/simstream-${sha256Short(source)}"
            val command = """
                [[ -x ${shellQuote(binary)} ]] && exit 0
                mkdir -p ${shellQuote(dir)} && cat > ${shellQuote("$binary.m")} &&
                clang -fobjc-arc -O2 -Wno-deprecated-declarations -framework Foundation -framework AppKit -framework IOSurface \
                  -framework CoreImage -framework ImageIO ${shellQuote("$binary.m")} -o ${shellQuote(binary)}
            """.trimIndent()
            val result = shell.run(command, source.toByteArray(), timeoutSeconds = 180)
            if (!result.success) error("Couldn't build the simulator streamer on the Mac:\n${result.output}")
            return binary
        }

        fun start(shell: MacShell, udid: String): SimulatorStream {
            val binary = install(shell)
            val port = ServerSocket(0).use { it.localPort }
            val process = shell.start("${shellQuote(binary)} ${shellQuote(udid)} $port 0.75 & pid=\$!; cat >/dev/null; kill \$pid 2>/dev/null")
            val reader = process.inputStream.bufferedReader()
            val printed = StringBuilder()
            val listening = CompletableFuture<Boolean>()
            Thread {
                runCatching {
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (!listening.isDone) printed.appendLine(line)
                        if ("listening on" in line) listening.complete(true)
                    }
                }
                listening.complete(false)
            }.apply { isDaemon = true }.start()
            if (!runCatching { listening.get(60, TimeUnit.SECONDS) }.getOrDefault(false)) {
                runCatching { process.outputStream.close() }
                process.destroy()
                error("The simulator stream didn't start: ${printed.toString().trim()}")
            }
            val forward = shell.forward(port)
            DesktopLog.info("Streaming simulator $udid on port $port")
            return SimulatorStream(port, process, forward)
        }
    }
}

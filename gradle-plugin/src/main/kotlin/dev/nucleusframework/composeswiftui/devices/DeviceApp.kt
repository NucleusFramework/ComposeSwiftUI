package dev.nucleusframework.composeswiftui.devices

import dev.nucleusframework.composeswiftui.mac.Mac
import dev.nucleusframework.composeswiftui.mac.MacCopy
import dev.nucleusframework.composeswiftui.mac.XcodeApp
import dev.nucleusframework.composeswiftui.mac.shellQuote
import dev.nucleusframework.composeswiftui.simulator.OwnSimulator
import java.io.File
import java.net.ServerSocket

/** Builds an iOS app on [mac] and runs it on a simulator of its own, until [stop]. */
internal class DeviceApp(private val mac: Mac) {
    @Volatile private var process: Process? = null
    @Volatile private var run = 0

    /**
     * The app keeps its files in the folder [data]. [served] is given the port of the Mac its screen is on. Returns once it
     * has ended, with the exit code. It doesn't start, nor ends the one that runs, once it isn't [wanted].
     */
    fun run(root: File, app: XcodeApp, device: String, data: String, wanted: () -> Boolean, onLine: (String) -> Unit, served: (Int) -> Unit): Int {
        val mine = synchronized(this) { if (!wanted()) return -1; stop(); run }
        val project = app.project.canonicalFile
        val copy = MacCopy(mac, if (project.startsWith(root.canonicalFile)) root else project.parentFile)
        if (mac.remote != null) {
            onLine("Copying the project to ${mac.remote}…")
            val sent = copy.send()
            if (!sent.success) { onLine("The copy failed:\n${sent.output}"); return sent.exitCode }
        }
        val derivedData = "${mac.home}/.compose-swiftui/DerivedData/${Integer.toHexString(project.path.hashCode())}"
        val port = ServerSocket(0).use { it.localPort }
        val simulator = OwnSimulator.install { command, input -> mac.run(command, input).let { it.exitCode to it.output } }
        val folder = "${mac.home}/.compose-swiftui/devices/$data"
        val script = OwnSimulator.runFunction(simulator, device, port, copy.onMac(project), app.scheme, "Debug", derivedData, copy.lock, folder, elements = true) + "\n" + """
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
            if (mine != run || !wanted()) return -1
            mac.start("mkdir -p ${shellQuote(derivedData)} ${shellQuote(copy.lock.substringBeforeLast('/'))} && $script").also { process = it }
        }
        runCatching {
            started.inputStream.bufferedReader().forEachLine { line ->
                if ("simulator: listening on $port" in line) served(port)
                onLine(copy.toHere(line))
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

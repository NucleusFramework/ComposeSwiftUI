package dev.nucleusframework.composeswiftui.desktop.core

import dev.nucleusframework.composeswiftui.simulator.OwnSimulator
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.Executors

/** Builds, installs, and launches an Xcode iOS app on the simulator (local or remote Mac), streaming logs. */
class IosAppRunner {
    private val pool = Executors.newCachedThreadPool { Thread(it, "CSUI-IosRun").apply { isDaemon = true } }
    @Volatile
    private var process: Process? = null

    val isRunning: Boolean get() = process?.isAlive == true

    /**
     * With [served], the app is on a simulator of its own instead of the one of Studio's window: its files are in the folder
     * [data], and [served] is given the port of the Mac its screen is on.
     */
    fun start(
        projectRoot: File,
        xcodeProject: String,
        scheme: String,
        configuration: String,
        simulator: String,
        onLine: (String) -> Unit,
        onExit: (Int) -> Unit,
        data: String = "",
        served: ((Int) -> Unit)? = null,
    ) {
        stop()
        pool.execute {
            val shell = MacHosts.shell()
            if (shell == null) {
                onLine(MacHosts.NO_MAC)
                onExit(-1)
                return@execute
            }
            val base = projectRoot.canonicalPath
            val local = File(xcodeProject).let { if (it.isAbsolute) it else File(base, xcodeProject) }.canonicalPath
            val workspace = MacHosts.workspace(if (local.startsWith("$base${File.separator}")) base else File(local).parent)
            if (workspace != null) {
                onLine("Syncing project to ${workspace.shell.destination}…")
                val upload = workspace.upload()
                if (!upload.success) {
                    onLine("Sync failed:\n${upload.output}")
                    onExit(upload.exitCode)
                    return@execute
                }
            }
            val path = workspace?.toRemote(local) ?: local
            val kind = if (xcodeProject.endsWith(".xcworkspace")) "-workspace" else "-project"
            val resolvedScheme = scheme.ifBlank { File(xcodeProject).nameWithoutExtension }
            val resolvedConfig = configuration.ifBlank { "Debug" }
            val derivedData = "${shell.home}/.compose-swiftui/DerivedData/${Integer.toHexString(local.hashCode())}"
            val buildLock = workspace?.buildLock ?: "${shell.home}/.compose-swiftui/locks/${Integer.toHexString(base.hashCode())}.lock"
            val own = simulator.takeIf(OwnSimulator::isOwn)?.let { id ->
                OwnSimulator.Running(ServerSocket(0).use { it.localPort }, OwnSimulator.deviceOf(id), ::stop)
            }
            val installed = runCatching { if (own == null) null else Simulators(shell).installOwn() }.getOrElse {
                onLine(it.message ?: it.toString())
                onExit(-1)
                return@execute
            }
            val dataFolder = if (served == null) "$derivedData/simulator-data" else "${shell.home}/.compose-swiftui/devices/$data"
            val runOnXcodes = """
                run() {
                  udid=${shellQuote(simulator)}
                  if [[ -n ${'$'}udid && ! ${'$'}udid =~ ^[0-9A-F-]{36}${'$'} ]]; then
                    udid=${'$'}(xcrun simctl list devices available | grep -F " ${'$'}udid (" | head -1 | grep -oE '[0-9A-F-]{36}')
                  fi
                  [[ -z ${'$'}udid ]] && udid=${'$'}(xcrun simctl list devices booted | grep -v 'Compose SwiftUI Previews' | grep -oE '[0-9A-F-]{36}' | head -1)
                  [[ -z ${'$'}udid ]] && udid=${'$'}(xcrun simctl list devices available | grep -E '^ +iPhone' | head -1 | grep -oE '[0-9A-F-]{36}')
                  [[ -z ${'$'}udid ]] && { echo "No iOS simulator"; return 1; }
                  echo "Simulator ${'$'}udid"
                  xcrun simctl boot ${'$'}udid 2>/dev/null; xcrun simctl bootstatus ${'$'}udid -b >/dev/null
                  echo "Building $resolvedScheme…"
                  lockf -k ${shellQuote(buildLock)} xcodebuild $kind ${shellQuote(path)} -scheme ${shellQuote(resolvedScheme)} -configuration ${shellQuote(resolvedConfig)} \
                    -destination "id=${'$'}udid" -derivedDataPath ${shellQuote(derivedData)} build 2>&1 \
                    | grep --line-buffered -E '(error|warning):|^\*\* |^Ld |^CompileSwift |^PhaseScriptExecution |> Task :'
                  (( ${'$'}{pipestatus[1]} == 0 )) || { echo "The build failed"; return 1; }
                  app=${'$'}(ls -d ${shellQuote(derivedData)}/Build/Products/${shellQuote(resolvedConfig)}-iphonesimulator/*.app 2>/dev/null | head -1)
                  [[ -z ${'$'}app ]] && { echo "The build produced no app"; return 1; }
                  bundle=${'$'}(/usr/libexec/PlistBuddy -c 'Print CFBundleIdentifier' "${'$'}app/Info.plist")
                  echo "Installing ${'$'}bundle…"
                  xcrun simctl install ${'$'}udid "${'$'}app" || return 1
                  echo "${'$'}udid ${'$'}bundle" > ${shellQuote("$derivedData/running")}
                  xcrun simctl launch --console-pty --terminate-running-process ${'$'}udid ${'$'}bundle
                }
            """.trimIndent()
            val run = if (own == null) runOnXcodes else {
                OwnSimulator.runFunction(installed!!, own.device, own.port, path, resolvedScheme, resolvedConfig, derivedData, buildLock, dataFolder)
            }
            val script = run + "\n" + """
                rm -f ${shellQuote("$derivedData/running")}
                exec 3<&0
                ( cat <&3 >/dev/null 2>&1
                  read -r udid bundle < ${shellQuote("$derivedData/running")} && xcrun simctl terminate ${'$'}udid ${'$'}bundle
                  # Leaves the app as Home does, for it to save what it has to.
                  pkill -f ${shellQuote("[S]imulatorHost .*--data $dataFolder/")} && sleep 3
                  ${if (served == null) "" else ": "}pkill -f ${shellQuote("xcodebuild .*-derivedDataPath $derivedData")}
                  pkill -P ${'$'}${'$'} ) </dev/null >/dev/null 2>&1 &
                watcher=${'$'}!
                run; code=${'$'}?
                pkill -P ${'$'}watcher; kill ${'$'}watcher 2>/dev/null
                exit ${'$'}code
            """.trimIndent()
            val proc = shell.start("mkdir -p ${shellQuote(derivedData)} ${shellQuote(File(buildLock).parent)} && $script")
            process = proc
            runCatching {
                proc.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        own?.let { if (served == null) OwnSimulator.heard(line, it) else if ("simulator: listening on ${it.port}" in line) served(it.port) }
                        onLine(workspace?.toLocalText(line) ?: line)
                    }
                }
            }
            val code = runCatching { proc.waitFor() }.getOrDefault(-1)
            if (served == null) own?.let(OwnSimulator::ended)
            if (process === proc) process = null
            onExit(code)
        }
    }

    fun stop() {
        val p = process ?: return
        process = null
        runCatching { p.outputStream.close() }
        p.destroy()
    }
}

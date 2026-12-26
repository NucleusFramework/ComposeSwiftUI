package dev.nucleusframework.composeswiftui.simulator

import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The simulator of Compose SwiftUI in an IDE: the app is a plain process of the Mac (`SimulatorHost.m`), with nothing to
 * boot, and its screen comes over a connection. Its devices are listed beside Xcode's simulators, under an [id] in place
 * of a UDID.
 *
 * Commands run on the Mac with `run`: a zsh command line and its standard input, to its exit code and output.
 */
object OwnSimulator {
    /** Shown where a simulator of Xcode has its version of iOS. */
    const val RUNTIME = "Compose SwiftUI"
    private const val PREFIX = "compose-swiftui:"
    private const val RESOURCES = "/dev/nucleusframework/composeswiftui/simulator"

    /** The text sizes of the device, smallest first, as its `textsize` command takes them. */
    val TEXT_SIZES = listOf(
        "XS", "S", "M", "L", "XL", "XXL", "XXXL",
        "AccessibilityM", "AccessibilityL", "AccessibilityXL", "AccessibilityXXL", "AccessibilityXXXL",
    )

    fun id(device: String) = PREFIX + device

    fun isOwn(id: String) = id.startsWith(PREFIX)

    fun deviceOf(id: String) = id.removePrefix(PREFIX)

    /** An app on this simulator, started by this IDE: its screen is on [port] of the Mac. */
    class Running(val port: Int, @Volatile var device: String, val stop: () -> Unit)

    @Volatile var running: Running? = null
        private set

    /** Called, on any thread, when an app starts or ends. */
    val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** Follows the output of [runFunction]: the app is there once its screen is served. */
    fun heard(line: String, app: Running) {
        if ("simulator: listening on ${app.port}" !in line || running === app) return
        running = app
        listeners.forEach { it() }
    }

    fun ended(app: Running) {
        if (running !== app) return
        running = null
        listeners.forEach { it() }
    }

    /** Compiles the simulator on the Mac, once per version of it and of Xcode; its folder. */
    fun install(run: (String, ByteArray?) -> Pair<Int, String>): String {
        val sources = listOf("SimulatorHost.m", "SimulatorDevice.m").associateWith { name ->
            OwnSimulator::class.java.getResource("$RESOURCES/$name")!!.readText()
        }
        val hash = MessageDigest.getInstance("SHA-256").digest(sources.values.joinToString("").toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
        val find = """
            [[ ${'$'}(uname -m) == arm64 ]] || { echo "This simulator needs a Mac with Apple silicon"; exit 1; }
            dir=~/.compose-swiftui/simulator/$hash-${'$'}(shasum <"${'$'}(xcode-select -p)/../version.plist" 2>/dev/null | cut -c1-8)
            [[ -d ${'$'}dir ]] && { echo "ready ${'$'}dir"; exit 0; }
        """.trimIndent()
        fun ready(output: String) = output.lines().lastOrNull { it.startsWith("ready ") }?.removePrefix("ready ")?.trim()
        run(find, null).let { (_, output) -> ready(output)?.let { return it } }
        // Beside its place, then moved there: another build of it may be on its way.
        val script = buildString {
            appendLine(find)
            appendLine("new=${'$'}dir.${'$'}${'$'}; mkdir -p ${'$'}new && cd ${'$'}new || exit 1")
            sources.forEach { (name, text) -> appendLine("cat > $name <<'COMPOSE_SWIFTUI_END'\n${text.trimEnd()}\nCOMPOSE_SWIFTUI_END") }
            appendLine(
                """
                quiet=(-fobjc-arc -fmodules -O1 -w)
                xcrun --sdk iphonesimulator clang -dynamiclib ${'$'}quiet -target arm64-apple-ios18.0-simulator -undefined dynamic_lookup SimulatorDevice.m \
                  -framework UIKit -framework Metal -framework QuartzCore -framework IOSurface -o SimulatorDevice.dylib </dev/null 2>&1 &&
                xcrun --sdk macosx clang ${'$'}quiet SimulatorHost.m \
                  -framework Cocoa -framework Metal -framework QuartzCore -framework IOSurface -o SimulatorHost </dev/null 2>&1 || { cd /; rm -rf ${'$'}new; exit 1; }
                cd /
                [[ -d ${'$'}dir ]] && rm -rf ${'$'}new || mv ${'$'}new ${'$'}dir
                echo "ready ${'$'}dir"
                """.trimIndent(),
            )
        }
        val (_, output) = run("/bin/zsh -s", script.toByteArray())
        return ready(output) ?: error("Couldn't build the simulator on the Mac:\n${output.trim()}")
    }

    /** The newest devices of Xcode: [phones] iPhones, then [pads] iPads. */
    fun devices(phones: Int = 8, pads: Int = 3, run: (String, ByteArray?) -> Pair<Int, String>): List<String> {
        val (_, output) = run("${quote(install(run) + "/SimulatorHost")} newest --devices", null)
        return output.lines().filter { it.startsWith("iPhone") }.take(phones) + output.lines().filter { it.startsWith("iPad") }.take(pads)
    }

    /**
     * The zsh function `run` that builds the scheme with Xcode, then runs the app on [device] until it ends, with its
     * output. It returns the status of the app, which keeps its files in a folder of [data].
     */
    fun runFunction(
        directory: String, device: String, port: Int, xcodeProject: String, scheme: String, configuration: String,
        derivedData: String, buildLock: String, data: String = "$derivedData/simulator-data", elements: Boolean = false,
    ): String = """
        run() {
          echo ${quote("Building $scheme…")}
          lockf -k ${quote(buildLock)} xcodebuild ${if (xcodeProject.endsWith(".xcworkspace")) "-workspace" else "-project"} ${quote(xcodeProject)} \
            -scheme ${quote(scheme)} -configuration ${quote(configuration)} -sdk iphonesimulator -destination 'generic/platform=iOS Simulator' \
            -derivedDataPath ${quote(derivedData)} ARCHS=arm64 ONLY_ACTIVE_ARCH=NO ENABLE_DEBUG_DYLIB=NO CODE_SIGN_IDENTITY=- build 2>&1 \
            | grep --line-buffered -E '(error|warning):|^\*\* |^Ld |^CompileSwift |^PhaseScriptExecution |> Task :'
          (( ${'$'}{pipestatus[1]} == 0 )) || { echo "The build failed"; return 1; }
          app=${'$'}(ls -td ${quote(derivedData)}/Build/Products/${quote(configuration)}-iphonesimulator/*.app 2>/dev/null | grep -v -- '-Runner.app${'$'}' | head -1)
          [[ -z ${'$'}app ]] && { echo "The build produced no app"; return 1; }
          ${quote("$directory/SimulatorHost")} newest ${quote("$directory/SimulatorDevice.dylib")} "${'$'}app" --device ${quote(device)} \
            --data ${quote(data)}/${'$'}{app:t:r} --serve $port${if (elements) " --env COMPOSE_SWIFTUI_SIMULATOR_ELEMENTS=1" else ""} </dev/null 2>&1 \
            | grep --line-buffered -vE 'is implemented in both|nwi_state: registration failed|Unable to bootstrap_check_in|simulator graphics quality override'
          return ${'$'}{pipestatus[1]}
        }
    """.trimIndent()

    private fun quote(text: String) = "'" + text.replace("'", "'\\''") + "'"
}

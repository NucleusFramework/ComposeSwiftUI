package dev.nucleusframework.composeswiftui.gradle

import dev.nucleusframework.composeswiftui.devices.DeviceException
import dev.nucleusframework.composeswiftui.devices.DeviceGateway
import dev.nucleusframework.composeswiftui.devices.json
import dev.nucleusframework.composeswiftui.mac.NO_MAC
import dev.nucleusframework.composeswiftui.mac.XcodeApp
import dev.nucleusframework.composeswiftui.mac.findXcodeApp
import dev.nucleusframework.composeswiftui.mac.macOf
import dev.nucleusframework.composeswiftui.mac.schemeOf
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch

/**
 * Shows the simulators of Compose SwiftUI in T3 Code until it is stopped, for people and for agents: see [DeviceGateway].
 *
 * T3 Code is told of them once: the address and the token are the same each time, and for all the projects of this computer.
 */
@DisableCachingByDefault(because = "Runs until it is stopped")
abstract class T3SimulatorTask : DefaultTask() {
    /** The Mac to use over SSH, as `ssh` takes it. Default: this one. */
    @get:Internal
    abstract val remoteMac: Property<String>

    @get:Internal
    abstract val port: Property<Int>

    /** The project whose app runs when T3 Code gives none. */
    @get:Internal
    abstract val rootDirectory: DirectoryProperty

    /** The Xcode project and the scheme of this project, instead of those found. */
    @get:Internal
    abstract val xcodeProject: Property<String>

    @get:Internal
    abstract val scheme: Property<String>

    @TaskAction
    fun run() {
        val mac = macOf(remoteMac.orNull) ?: throw GradleException("Compose SwiftUI: $NO_MAC")
        // The pictures are drawn without a screen: no icon in the Dock.
        if (System.getProperty("java.awt.headless") == null) System.setProperty("java.awt.headless", "true")
        val token = token(File(System.getProperty("user.home"), ".compose-swiftui/t3-code/token.txt"))
        val root = rootDirectory.get().asFile.canonicalFile
        val address = "http://127.0.0.1:${port.get()}"
        if (answers(address, token)) {
            if (xcodeProject.isPresent || scheme.isPresent) app(root)?.let { choose(address, token, root, it) }
            logger.lifecycle("Compose SwiftUI: the simulators are already in T3 Code, for this project too.")
            return
        }
        DeviceGateway({ token }, mac, { root }, { if (it == root) app(it) else findXcodeApp(it) }).use { gateway ->
            if (!gateway.start(port.get())) {
                throw GradleException("Compose SwiftUI: another program uses the port ${port.get()}. Choose one with -PcomposeSwiftUI.t3Port=<port>, in T3 Code too.")
            }
            logger.lifecycle("Compose SwiftUI: getting the simulators of ${mac.remote ?: "this Mac"}…")
            val devices = try {
                gateway.catalog().devices
            } catch (e: DeviceException) {
                throw GradleException("Compose SwiftUI: ${e.message}", e)
            }
            logger.lifecycle(
                """
                |
                |The simulators are ready for T3 Code: ${devices.joinToString()}.
                |
                |The first time, in T3 Code: Settings › Devices › Add source › Simlock pool
                |  Address: $address
                |  Token:   $token
                |
                |Then open an iPhone in the Device panel of a thread. Ctrl+C here stops them.
                |
                """.trimMargin(),
            )
            // Until the build is cancelled, which interrupts this thread.
            CountDownLatch(1).await()
        }
    }

    private fun app(root: File): XcodeApp? {
        val chosen = xcodeProject.orNull?.let(::File)
        val found = if (chosen == null) findXcodeApp(root) else XcodeApp(chosen, schemeOf(chosen))
        return found?.let { XcodeApp(it.project, scheme.orNull ?: it.scheme) }
    }

    private fun answers(address: String, token: String): Boolean = runCatching { ask("$address/v1/identity", token).responseCode == 200 }.getOrDefault(false)

    /** Tells the task that runs which app this project has. */
    private fun choose(address: String, token: String, root: File, app: XcodeApp) {
        val told = runCatching {
            val connection = ask(address + DeviceGateway.APP, token)
            connection.requestMethod = "PUT"
            connection.doOutput = true
            connection.outputStream.use { it.write(json("root" to root.path, "project" to app.project.path, "scheme" to app.scheme).toString().toByteArray()) }
            connection.responseCode == 200
        }.getOrDefault(false)
        if (!told) logger.warn("Compose SwiftUI: the t3Simulator that runs doesn't take the Xcode project of this one. Stop it, then start it here.")
    }

    private fun ask(address: String, token: String) = (URI(address).toURL().openConnection() as HttpURLConnection).apply {
        connectTimeout = 1000
        readTimeout = 2000
        setRequestProperty("Authorization", "Bearer $token")
    }
}

/** The token kept in [file], made the first time; only its owner can read it. */
internal fun token(file: File): String {
    file.parentFile.mkdirs()
    // Two tasks started together have the same one.
    return RandomAccessFile(file.resolveSibling("${file.name}.lock"), "rw").use { lock -> lock.channel.lock().use { readOrMakeToken(file) } }
}

private fun readOrMakeToken(file: File): String {
    file.takeIf(File::isFile)?.readText()?.trim()?.takeIf(String::isNotEmpty)?.let { return it }
    file.delete()
    file.createNewFile()
    // Windows has no such permissions: the folder of the user is theirs.
    runCatching { Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------")) }
    return ByteArray(24).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }.also(file::writeText)
}

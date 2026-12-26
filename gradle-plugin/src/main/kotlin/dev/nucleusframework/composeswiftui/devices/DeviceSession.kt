package dev.nucleusframework.composeswiftui.devices

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.nucleusframework.composeswiftui.simulator.OwnSimulator
import dev.nucleusframework.composeswiftui.mac.Mac
import dev.nucleusframework.composeswiftui.mac.XcodeApp
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/** What an agent or a person is told when a device can't do what they ask. */
internal class DeviceException(val code: String, message: String, val hint: String? = null) : Exception(message)

/**
 * A device someone holds: a simulator of Compose SwiftUI with the iOS app of [project] on it, whose files are in [folder]. While the app is being built,
 * and when it has ended, the screen says so.
 */
internal class DeviceSession(val id: String, val model: String, private val mac: Mac, private val app: (File) -> XcodeApp?) : AutoCloseable {
    enum class State { BUILDING, RUNNING, ENDED }

    /** The screen in points, the way it is held. */
    data class Screen(val width: Double, val height: Double, val dark: Boolean = false)

    @Volatile var project: File? = null
    @Volatile var folder = ""
    private val runner = DeviceApp(mac)
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val blank = if (model.startsWith("iPad")) Screen(834.0, 1194.0) else Screen(402.0, 874.0)
    private var run = 0
    private var link: Link? = null
    private var frame = ByteArray(0)
    private var number = 0L
    private val log = ArrayDeque<String>()

    @Volatile var state = State.BUILDING
        private set
    @Volatile var screen = blank
        private set
    @Volatile var closed: String? = null
        private set
    /** The elements last given to an agent: `@e5` is the fifth of them. */
    @Volatile var elements: List<JsonObject> = emptyList()
    @Volatile var expires = Long.MAX_VALUE

    /** Waits for an answer, that [fits]: one asked for earlier can still come. */
    private class Question(val fits: (ByteArray) -> Boolean) : CompletableFuture<ByteArray>()

    private class Link(val socket: Socket, val forward: AutoCloseable) : AutoCloseable {
        val out = socket.getOutputStream()
        val answers = java.util.concurrent.ConcurrentHashMap<Int, Question>()
        override fun close() {
            runCatching { socket.close() }
            runCatching { forward.close() }
            answers.values.forEach { it.completeExceptionally(IllegalStateException("The app ended")) }
        }
    }

    /** Builds the app, then runs it in place of the one that runs. */
    fun launch() {
        val mine = lock.withLock { log.clear(); state = State.BUILDING; screen = blank; ++run }
        unlink()
        fun <T> current(block: () -> T): T? = lock.withLock { if (mine == run && closed == null) block() else null }
        fun failed(reason: String) = current { state = State.ENDED; note(reason); changed.signalAll() }
        val root = project ?: return Unit.also { failed("Open the device from a thread whose project has an iOS app") }
        note("Looking for the iOS app of ${root.name}")
        thread(name = "CSUI-Device", isDaemon = true) {
            val found = app(root)
            if (found == null) { failed("No Xcode project in ${root.path}"); return@thread }
            val code = runCatching {
                runner.run(
                    root, found, model, folder,
                    wanted = { current { true } == true },
                    onLine = { line -> current { if (state != State.RUNNING) note(line) else remember(line) } },
                    served = { port -> thread(name = "CSUI-Device-Screen", isDaemon = true) {
                        runCatching { watch(port) { current { it() } } }.onFailure { failed("Its screen can't be reached: ${it.message}") }
                    } },
                )
            }.getOrElse { current { note(it.message ?: it.toString()) }; -1 }
            current { unlink(); screen = blank; failed(if (code == 0) "The app has ended" else "The app isn't running (exit code $code)") }
        }
    }

    private fun watch(port: Int, current: (() -> Unit) -> Unit) {
        val forward = mac.forward(port)
        val made = try {
            Link(Socket(InetAddress.getLoopbackAddress(), port).apply { tcpNoDelay = true }, forward)
        } catch (e: Exception) {
            forward.close()
            throw e
        }
        var kept = false
        current { link = made; kept = true }
        if (!kept) return made.close()
        val input = DataInputStream(made.socket.getInputStream().buffered(1 shl 18))
        runCatching {
            while (true) {
                val type = input.readUnsignedByte()
                val payload = ByteArray(input.readInt()).also(input::readFully)
                when (type) {
                    FRAME -> current { state = State.RUNNING; show(payload) }
                    INFO -> JsonParser.parseString(payload.decodeToString()).asJsonObject.let { info ->
                        current { screen = Screen(info["width"].asDouble, info["height"].asDouble, info["dark"]?.asBoolean == true); changed.signalAll() }
                    }
                    else -> made.answers[type]?.let { if (it.fits(payload)) it.complete(payload) }
                }
            }
        }
        made.close()
    }

    private fun unlink() = lock.withLock { link.also { link = null } }?.close()

    private fun show(jpeg: ByteArray) { frame = jpeg; number++; changed.signalAll() }

    private fun remember(line: String) { log.addLast(line); while (log.size > 2000) log.removeFirst() }

    /** Shows [line] under what the device is doing. */
    private fun note(line: String) = lock.withLock {
        remember(line)
        val title = if (state == State.BUILDING) "Preparing ${project?.name ?: "the app"}…" else "The app isn't running"
        val foot = if (state == State.BUILDING) "The first build of a project takes a few minutes" else "Click to build and run it again"
        show(StatusPicture.draw(blank.width.toInt(), blank.height.toInt(), title, log.toList().takeLast(14), foot))
    }

    fun output(): List<String> = lock.withLock { log.toList() }

    /**
     * The picture after the number [after], waiting for it. After [patience] ms, the last one again: a viewer takes a silent
     * screen for a lost one. Null once the device is closed.
     */
    fun next(after: Long, patience: Long): Pair<Long, ByteArray>? = lock.withLock {
        var left = TimeUnit.MILLISECONDS.toNanos(patience)
        while (closed == null && number == after && left > 0) left = changed.awaitNanos(left)
        if (closed != null) null else number to frame
    }

    fun send(message: JsonObject) {
        val to = link ?: return
        val line = (message.toString() + "\n").toByteArray()
        runCatching { synchronized(to.out) { to.out.write(line); to.out.flush() } }
    }

    fun send(type: String, vararg values: Pair<String, Any>) = send(JsonObject().apply {
        addProperty("t", type)
        values.forEach { (k, v) -> if (v is Number) addProperty(k, v) else addProperty(k, v.toString()) }
    })

    fun command(text: String) = send("command", "s" to text)

    /** Waits for the app to be on the screen, for what needs it. */
    fun awaitApp(seconds: Long) = lock.withLock {
        var left = TimeUnit.SECONDS.toNanos(seconds)
        while (closed == null && state == State.BUILDING && left > 0) left = changed.awaitNanos(left)
        when {
            closed != null -> throw DeviceException("SESSION_NOT_FOUND", "The device was closed")
            state == State.BUILDING -> throw DeviceException("COMMAND_FAILED", "The app is still being built: ${log.lastOrNull().orEmpty()}", "Try again in a minute.")
            state == State.ENDED -> throw DeviceException("COMMAND_FAILED", "The app isn't running:\n" + log.toList().takeLast(12).joinToString("\n"), "Fix the problem, then run `open --relaunch`.")
        }
    }

    private fun ask(type: Int, message: JsonObject, fits: (ByteArray) -> Boolean = { true }): ByteArray {
        awaitApp(60)
        // One question of a kind at a time.
        synchronized(if (type == TREE) treeLock else shotLock) {
            val to = link ?: throw DeviceException("COMMAND_FAILED", "The app isn't running")
            val answer = Question(fits)
            to.answers[type] = answer
            send(message)
            return try {
                answer.get(15, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                throw DeviceException("COMMAND_FAILED", "The app doesn't answer: its main thread is busy")
            } catch (e: java.util.concurrent.ExecutionException) {
                throw DeviceException("COMMAND_FAILED", e.cause?.message ?: "The app ended")
            } finally {
                to.answers.remove(type, answer)
            }
        }
    }

    private val treeLock = Any()
    private val shotLock = Any()

    fun tree(): JsonObject {
        fun parsed(answer: ByteArray) = JsonParser.parseString(answer.decodeToString()).asJsonObject
        val id = UUID.randomUUID().toString()
        return parsed(ask(TREE, json("t" to "command", "s" to "tree $id")) { runCatching { parsed(it)["id"].asString == id }.getOrDefault(false) })
    }

    // The simulator itself sends only the last picture asked for.

    fun screenshot(): ByteArray = ask(SCREENSHOT, JsonObject().apply { addProperty("t", "screenshot") })
        .takeIf { it.isNotEmpty() } ?: throw DeviceException("COMMAND_FAILED", "Couldn't take the screenshot")

    /** Ends the app and gives the device back; [reason] is shown to who still looks at it. */
    fun close(reason: String) {
        lock.withLock {
            if (closed != null) return
            closed = reason
            changed.signalAll()
        }
        unlink()
        runner.stop()
        deviceLog.lifecycle("Device $model closed: $reason")
    }

    override fun close() = close("closed")

    private companion object {
        const val FRAME = 1
        const val INFO = 2
        const val SCREENSHOT = 3
        const val TREE = 4
    }
}

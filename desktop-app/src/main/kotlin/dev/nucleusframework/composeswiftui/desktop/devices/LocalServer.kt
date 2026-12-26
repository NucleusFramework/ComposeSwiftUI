package dev.nucleusframework.composeswiftui.desktop.devices

import dev.nucleusframework.composeswiftui.desktop.core.DesktopLog
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors

/** A request, with what answers it: once, with one of [reply], [stream] or [webSocket]. */
class LocalRequest(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray, private val out: OutputStream, private val input: InputStream) {
    var keepAlive = true
        private set
    var answered = false
        private set

    fun reply(status: Int, body: ByteArray, type: String = "application/json") {
        answered = true
        head("HTTP/1.1 $status ${REASONS[status] ?: "Error"}", "Content-Type: $type", "Content-Length: ${body.size}")
        out.write(body)
        out.flush()
    }

    /** An answer without an end: [write] sends a part of it, until the client leaves. */
    fun stream(type: String, produce: (write: (ByteArray) -> Unit) -> Unit) {
        answered = true
        keepAlive = false
        head("HTTP/1.1 200 OK", "Content-Type: $type", "Transfer-Encoding: chunked", "Cache-Control: no-store")
        out.flush()
        produce { part ->
            out.write("${Integer.toHexString(part.size)}\r\n".toByteArray())
            out.write(part)
            out.write("\r\n".toByteArray())
            out.flush()
        }
        out.write("0\r\n\r\n".toByteArray())
        out.flush()
    }

    /** Upgrades the connection; [received] is given each message until the client leaves. */
    fun webSocket(opened: (WebSocket) -> Unit, received: (ByteArray) -> Unit) {
        val key = headers["sec-websocket-key"] ?: return reply(400, ByteArray(0))
        answered = true
        keepAlive = false
        val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest("${key}258EAFA5-E914-47DA-95CA-C5AB0DC85B11".toByteArray()))
        head("HTTP/1.1 101 Switching Protocols", "Upgrade: websocket", "Connection: Upgrade", "Sec-WebSocket-Accept: $accept")
        out.flush()
        val socket = WebSocket(DataInputStream(input), out)
        opened(socket)
        socket.read(received)
    }

    private fun head(vararg lines: String) = out.write((lines.joinToString("\r\n") + "\r\n\r\n").toByteArray())

    private companion object {
        val REASONS = mapOf(200 to "OK", 400 to "Bad Request", 401 to "Unauthorized", 404 to "Not Found", 500 to "Internal Server Error")
    }
}

/** The server side of a web socket (RFC 6455), for short binary messages. */
class WebSocket(private val input: DataInputStream, private val out: OutputStream) {
    fun send(message: ByteArray) = frame(BINARY, message)

    /** Tells the client why it ends. */
    fun close(code: Int, reason: String) = frame(CLOSE, byteArrayOf((code shr 8).toByte(), code.toByte()) + reason.toByteArray().take(120))

    @Synchronized
    private fun frame(opcode: Int, payload: ByteArray) {
        out.write(0x80 or opcode)
        when {
            payload.size < 126 -> out.write(payload.size)
            payload.size < 65_536 -> { out.write(126); out.write(payload.size shr 8); out.write(payload.size) }
            else -> { out.write(127); for (shift in 56 downTo 0 step 8) out.write((payload.size.toLong() shr shift).toInt()) }
        }
        out.write(payload)
        out.flush()
    }

    internal fun read(received: (ByteArray) -> Unit) {
        var message = ByteArray(0)
        while (true) {
            val first = input.read()
            if (first < 0) return
            val second = input.readUnsignedByte()
            val length = when (val short = second and 0x7F) {
                126 -> input.readUnsignedShort().toLong()
                127 -> input.readLong()
                else -> short.toLong()
            }
            // A client always masks; none has a reason to send much.
            if (second and 0x80 == 0 || length !in 0..MAX_MESSAGE || message.size + length > MAX_MESSAGE) return
            val mask = input.readNBytes(4)
            val payload = input.readNBytes(length.toInt())
            if (mask.size < 4 || payload.size < length) return
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            when (first and 0x0F) {
                CLOSE -> return runCatching { frame(CLOSE, payload) }.let {}
                PING -> frame(PONG, payload)
                PONG -> Unit
                else -> {
                    message += payload
                    if (first and 0x80 != 0) { received(message); message = ByteArray(0) }
                }
            }
        }
    }

    private fun ByteArray.take(n: Int) = copyOf(minOf(n, size))

    private companion object {
        const val BINARY = 2
        const val CLOSE = 8
        const val PING = 9
        const val PONG = 10
        const val MAX_MESSAGE = 1L shl 20
    }
}

/** An HTTP/1.1 server on 127.0.0.1. The JDK's has no web sockets. */
class LocalServer(private val handle: (LocalRequest) -> Unit) : AutoCloseable {
    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool { Thread(it, "CSUI-Devices").apply { isDaemon = true } }
    val port: Int? get() = server?.localPort

    /** Listens on [from], or on one of the ports after it; false when none is free. */
    fun start(from: Int): Boolean {
        for (candidate in from until from + 10) {
            val created = try {
                ServerSocket(candidate, 50, InetAddress.getLoopbackAddress())
            } catch (_: BindException) {
                continue
            }
            server = created
            pool.execute {
                while (true) {
                    val client = runCatching { created.accept() }.getOrNull() ?: break
                    pool.execute { client.use { runCatching { serve(it) } } }
                }
            }
            return true
        }
        return false
    }

    private fun serve(client: Socket) {
        client.tcpNoDelay = true
        val input = BufferedInputStream(client.getInputStream())
        val out = BufferedOutputStream(client.getOutputStream(), 65_536)
        while (true) {
            val (method, target) = (line(input)?.takeIf { it.isNotEmpty() } ?: return).split(' ').takeIf { it.size == 3 } ?: return
            val headers = HashMap<String, String>()
            while (true) {
                val header = line(input) ?: return
                if (header.isEmpty()) break
                headers[header.substringBefore(':').trim().lowercase()] = header.substringAfter(':').trim()
                if (headers.size > 200) return
            }
            val body = if (headers["transfer-encoding"]?.lowercase() == "chunked") chunks(input) ?: return else {
                val length = headers["content-length"]?.toIntOrNull() ?: 0
                if (length !in 0..MAX_BODY) return
                input.readNBytes(length)
            }
            val request = LocalRequest(method, target.substringBefore('?'), headers, body, out, input)
            try {
                handle(request)
                if (!request.answered) request.reply(404, "{}".toByteArray())
            } catch (e: Exception) {
                if (request.answered) return
                DesktopLog.warn("Device request $method ${request.path} failed", e)
                request.reply(500, "{}".toByteArray())
            }
            if (!request.keepAlive || headers["connection"]?.lowercase() == "close") return
        }
    }

    private fun chunks(input: InputStream): ByteArray? {
        var all = ByteArray(0)
        while (true) {
            val size = line(input)?.substringBefore(';')?.trim()?.toIntOrNull(16) ?: return null
            if (size !in 0..MAX_BODY - all.size) return null
            if (size == 0) { while (!line(input).isNullOrEmpty()) Unit; return all }
            all += input.readNBytes(size)
            line(input)
        }
    }

    private fun line(input: InputStream): String? {
        val text = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0 || text.length > 16_384) return null
            if (c == '\n'.code) return text.toString().removeSuffix("\r")
            text.append(c.toChar())
        }
    }

    override fun close() {
        runCatching { server?.close() }
        server = null
        pool.shutdownNow()
    }

    private companion object {
        const val MAX_BODY = 16 shl 20
    }
}

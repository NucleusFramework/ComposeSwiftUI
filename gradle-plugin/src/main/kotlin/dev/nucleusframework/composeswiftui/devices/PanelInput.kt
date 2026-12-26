package dev.nucleusframework.composeswiftui.devices

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** The clicks and keys of a device panel, in the messages of `serve-sim`: a kind, then JSON. */
internal class PanelInput(private val session: DeviceSession) {
    private var shift = false

    fun serve(request: LocalRequest) {
        val open = AtomicBoolean(true)
        try { request.webSocket(opened = { socket ->
            socket.send(byteArrayOf(ADMITTED.toByte()))
            thread(name = "CSUI-Device-Config", isDaemon = true) {
                var told: DeviceSession.Screen? = null
                runCatching {
                    while (open.get()) {
                        session.closed?.let { socket.close(4001, it); return@runCatching }
                        val now = session.screen
                        if (now != told) {
                            told = now
                            val config = json("width" to now.width, "height" to now.height, "orientation" to if (now.width > now.height) "landscape_left" else "portrait")
                            socket.send(byteArrayOf(CONFIG.toByte()) + config.toString().toByteArray())
                        }
                        Thread.sleep(200)
                    }
                }
            }
        }) { message -> runCatching { heard(message) } } } finally { open.set(false) }
    }

    private fun heard(message: ByteArray) {
        val body = JsonParser.parseString(message.decodeToString(1, message.size)).asJsonObject
        when (message[0].toInt()) {
            TOUCH -> touch(body)
            KEY -> key(body["usage"].asInt, body["type"].asString == "down")
            BUTTON -> when (body["button"].asString) {
                "home" -> session.send("button", "name" to "home")
                "lock" -> session.command("lock")
            }
            ORIENTATION -> session.command("rotate " + if (body["orientation"].asString.startsWith("landscape")) "landscape" else "portrait")
        }
    }

    private fun touch(body: JsonObject) {
        val phase = body["type"].asString
        if (session.state != DeviceSession.State.RUNNING) {
            if (phase == "begin" && session.state == DeviceSession.State.ENDED) session.launch()
            return
        }
        val screen = session.screen
        val type = when (phase) { "begin" -> "down"; "move" -> "move"; else -> "up" }
        session.send(type, "x" to body["x"].asDouble * screen.width, "y" to body["y"].asDouble * screen.height)
    }

    private fun key(usage: Int, down: Boolean) {
        if (usage == 0xE1 || usage == 0xE5) { shift = down; return }
        if (!down) return
        if (usage == 0x2A) return session.send("backspace")
        val character = when (usage) {
            in 0x04..0x1D -> ('a' + (usage - 0x04)).let { if (shift) it.uppercaseChar() else it }
            in 0x1E..0x27 -> (if (shift) "!@#$%^&*()" else "1234567890")[usage - 0x1E]
            0x28, 0x58 -> '\n'
            0x2B -> '\t'
            0x2C -> ' '
            in 0x2D..0x38 -> (if (shift) "_+{}||:\"~<>?" else "-=[]\\\\;'`,./")[usage - 0x2D]
            in 0x54..0x57 -> "/*-+"[usage - 0x54]
            in 0x59..0x63 -> "1234567890."[usage - 0x59]
            else -> return
        }
        session.send("text", "s" to character)
    }

    private companion object {
        const val TOUCH = 0x03
        const val BUTTON = 0x04
        const val KEY = 0x06
        const val ORIENTATION = 0x07
        const val CONFIG = 0x82
        const val ADMITTED = 0x83
    }
}

package dev.nucleusframework.composeswiftui.desktop

import com.google.gson.JsonParser
import dev.nucleusframework.composeswiftui.desktop.devices.DeviceGateway
import dev.nucleusframework.composeswiftui.desktop.devices.Elements
import dev.nucleusframework.composeswiftui.desktop.devices.LocalServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit

class DeviceGatewayTest {
    private val http = HttpClient.newHttpClient()

    @Test
    fun answersOnlyWhoHasTheToken() {
        var token = "secret"
        DeviceGateway({ token }, { null }).use { gateway ->
            assertTrue(gateway.start(64_600))
            fun get(path: String, bearer: String?) = http.send(
                HttpRequest.newBuilder(URI("${gateway.url}$path")).apply { bearer?.let { header("Authorization", "Bearer $it") } }.build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(401, get("/v1/identity", null).statusCode())
            assertEquals(401, get("/v1/identity", "other").statusCode())
            assertTrue("agent" in get("/v1/identity", "secret").body())
            assertEquals(404, get("/v1/leases/none/stream", "secret").statusCode())
            // Without a token of its own, it answers nobody.
            token = ""
            assertEquals(401, get("/v1/identity", "").statusCode())
        }
    }

    @Test
    fun webSocketsCarryMessagesOfAllSizes() {
        LocalServer { request ->
            lateinit var socket: dev.nucleusframework.composeswiftui.desktop.devices.WebSocket
            request.webSocket({ socket = it }) { socket.send(it) }
        }.use { server ->
            assertTrue(server.start(64_620))
            val received = CompletableFuture<ByteArray>()
            var next = received
            val client = http.newWebSocketBuilder().buildAsync(URI("ws://127.0.0.1:${server.port}/"), object : WebSocket.Listener {
                private var parts = ByteArray(0)
                override fun onBinary(webSocket: WebSocket, data: ByteBuffer, last: Boolean): CompletionStage<*>? {
                    parts += ByteArray(data.remaining()).also(data::get)
                    if (last) { val all = parts; parts = ByteArray(0); next.complete(all) }
                    webSocket.request(1)
                    return null
                }
            }).get(5, TimeUnit.SECONDS)
            for (size in listOf(5, 300, 70_000)) {
                next = CompletableFuture()
                val message = ByteArray(size) { it.toByte() }
                client.sendBinary(ByteBuffer.wrap(message), true).get(5, TimeUnit.SECONDS)
                assertArrayEquals(message, next.get(5, TimeUnit.SECONDS))
            }
            client.abort()
        }
    }

    private val screen = Elements.of(
        JsonParser.parseString(
            """{"app":"Demo","nodes":[{"type":"Application","label":"Demo"},{"type":"Button","label":"Save","identifier":"save","enabled":true},
            {"type":"StaticText","label":"Save  all"},{"type":"SecureTextField","label":"Password","editable":true},{"type":"Switch","label":"Wi-Fi","checked":true}]}""",
        ).asJsonObject,
    )

    private fun found(selector: String) = Elements.select(screen, selector).map { it["ref"].asString }

    @Test
    fun selectorsFindWhatAgentDeviceMeans() {
        assertEquals(listOf("e2"), found("role=button label=\"save\""))
        assertEquals(listOf("e2"), found("id=nothing || id=save"))
        assertEquals(listOf("e3"), found("Save all"))
        assertEquals(listOf("e4"), found("role=secure-text-field editable"))
        assertEquals(listOf("e5"), found("checked=true"))
        assertEquals(emptyList<String>(), found("label=Sav"))
        assertEquals(listOf("e2"), Elements.find(screen, null, "save").map { it["ref"].asString })
        assertEquals(listOf("e2", "e3"), Elements.find(screen, "label", "sav").map { it["ref"].asString })
    }

    @Test
    fun differencesSayWhatCameAndLeft() {
        val change = Elements.difference(screen.take(3), screen.drop(1))
        assertEquals("""{"additions":2,"removals":1,"unchanged":2}""", change["summary"].toString())
        assertTrue(""""kind":"removed","text":"[application] \"Demo\""""" in change["lines"].toString())
    }
}

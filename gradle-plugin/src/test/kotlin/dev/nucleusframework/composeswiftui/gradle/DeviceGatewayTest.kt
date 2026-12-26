package dev.nucleusframework.composeswiftui.gradle

import com.google.gson.JsonParser
import dev.nucleusframework.composeswiftui.devices.DeviceGateway
import dev.nucleusframework.composeswiftui.devices.Elements
import dev.nucleusframework.composeswiftui.devices.LocalServer
import dev.nucleusframework.composeswiftui.mac.Mac
import dev.nucleusframework.composeswiftui.devices.StatusPicture
import dev.nucleusframework.composeswiftui.mac.findXcodeApp
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

class DeviceGatewayTest {
    private val http = HttpClient.newHttpClient()

    @Test
    fun answersOnlyWhoHasTheToken() {
        var token = "secret"
        DeviceGateway({ token }, Mac(null), { null }).use { gateway ->
            assertTrue(gateway.start(0))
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
            lateinit var socket: dev.nucleusframework.composeswiftui.devices.WebSocket
            request.webSocket({ socket = it }) { socket.send(it) }
        }.use { server ->
            assertTrue(server.start(0))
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
                assertContentEquals(message, next.get(5, TimeUnit.SECONDS))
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
    fun quotedValuesKeepTheirBars() {
        val bars = Elements.of(JsonParser.parseString("""{"nodes":[{"type":"Button","label":"A || B"},{"type":"Button","label":"Don't"}]}""").asJsonObject)
        fun found(selector: String) = Elements.select(bars, selector).map { it["ref"].asString }
        assertEquals(listOf("e1"), found("label=\"A || B\""))
        assertEquals(listOf("e1"), found("id=none || label='A || B'"))
        assertEquals(listOf("e2"), found("nothing || Don't"))
        assertEquals(listOf("e2"), found("Don't || nothing"))
    }

    @Test
    fun findsAnElementAgainOnANewScreen() {
        fun screen(vararg nodes: String) = Elements.of(JsonParser.parseString("""{"nodes":[${nodes.joinToString()}]}""").asJsonObject)
        fun node(label: String, y: Int, more: String = "") = """{"type":"Button","label":"$label","rect":{"x":0,"y":$y,"width":10,"height":10}$more}"""
        val (add, named) = screen(node("Add", 10), node("One", 50, ""","identifier":"count""""))
        val after = screen(node("Add", 300), node("Add", 12, ""","enabled":false"""), node("Two", 90, ""","identifier":"count""""))
        assertEquals("e2", Elements.again(add, after)!!["ref"].asString)
        assertEquals("Two", Elements.again(named, after)!!["label"].asString)
        assertEquals("Remove", Elements.again(add, screen(node("Remove", 10)))!!["label"].asString)
        assertNull(Elements.again(add, screen(node("Remove", 40))))
        assertNull(Elements.again(named, screen(node("One", 50))))
    }

    @Test
    fun differencesSayWhatCameAndLeft() {
        val change = Elements.difference(screen.take(3), screen.drop(1))
        assertEquals("""{"additions":2,"removals":1,"unchanged":2}""", change["summary"].toString())
        assertTrue(""""kind":"removed","text":"[application] \"Demo\""""" in change["lines"].toString())
    }

    @Test
    fun findsTheAppOfAProject() {
        val root = Files.createTempDirectory("app").toFile()
        try {
            assertNull(findXcodeApp(root))
            root.resolve("build/Old.xcodeproj").mkdirs()
            root.resolve("ios/App.xcodeproj/xcshareddata/xcschemes").apply { mkdirs() }.resolve("Release.xcscheme").writeText("")
            assertEquals("Release", findXcodeApp(root)?.scheme)
            root.resolve("ios/App.xcworkspace").mkdirs()
            assertEquals("App.xcworkspace" to "App", findXcodeApp(root)?.let { it.project.name to it.scheme })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun keepsItsToken() {
        val folder = Files.createTempDirectory("token").toFile()
        try {
            val made = token(folder.resolve("t3/token.txt"))
            assertEquals(48, made.length)
            assertEquals(made, token(folder.resolve("t3/token.txt")))
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun drawsWhatADeviceDoes() {
        val picture = ImageIO.read(StatusPicture.draw(402, 874, "Preparing", listOf("a".repeat(300)), "foot").inputStream())
        assertEquals(804 to 1748, picture.width to picture.height)
    }
}

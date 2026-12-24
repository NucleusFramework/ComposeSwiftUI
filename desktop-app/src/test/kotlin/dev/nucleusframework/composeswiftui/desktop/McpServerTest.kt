package dev.nucleusframework.composeswiftui.desktop

import com.google.gson.JsonParser
import dev.nucleusframework.composeswiftui.desktop.core.PreviewRenderer
import dev.nucleusframework.composeswiftui.desktop.mcp.HttpMcpServer
import dev.nucleusframework.composeswiftui.desktop.mcp.McpDispatcher
import dev.nucleusframework.composeswiftui.desktop.mcp.McpTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files

class McpServerTest {
    @Test
    fun validatesLoopbackOrigin() {
        assertTrue(HttpMcpServer.localOrigin(null))
        assertTrue(HttpMcpServer.localOrigin("http://localhost:3000"))
        assertTrue(HttpMcpServer.localOrigin("http://127.0.0.1:8080"))
        assertFalse(HttpMcpServer.localOrigin("https://evil.example"))
        assertFalse(HttpMcpServer.localOrigin("null"))
    }

    @Test
    fun servesInitializeAndAllNineToolsOverHttp() {
        val tempDir = Files.createTempDirectory("csui-mcp-test").toFile()
        val dispatcher = McpDispatcher(PreviewRenderer(), defaultProjectProvider = { tempDir }, serverVersion = "test")
        val server = HttpMcpServer(dispatcher)
        try {
            val url = server.start(64420)
            assertNotNull(url)
            val client = HttpClient.newHttpClient()

            fun post(body: String): HttpResponse<String> = client.send(
                HttpRequest.newBuilder(URI.create(url!!))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )

            val init = post("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}""")
            assertEquals(200, init.statusCode())
            val initJson = JsonParser.parseString(init.body()).asJsonObject
            assertEquals("compose-swiftui", initJson.getAsJsonObject("result").getAsJsonObject("serverInfo").get("name").asString)

            val list = post("""{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""")
            assertEquals(200, list.statusCode())
            val tools = JsonParser.parseString(list.body()).asJsonObject.getAsJsonObject("result").getAsJsonArray("tools")
            assertEquals(McpTools.all.size, tools.size())
            assertEquals(9, tools.size())
        } finally {
            server.close()
            tempDir.deleteRecursively()
        }
    }
}

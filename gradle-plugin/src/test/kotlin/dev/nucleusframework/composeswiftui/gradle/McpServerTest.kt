package dev.nucleusframework.composeswiftui.gradle

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.nucleusframework.composeswiftui.agents.AgentException
import dev.nucleusframework.composeswiftui.agents.AgentTools
import dev.nucleusframework.composeswiftui.agents.AppleBuilds
import dev.nucleusframework.composeswiftui.agents.BuildProblem
import dev.nucleusframework.composeswiftui.agents.BuildResult
import dev.nucleusframework.composeswiftui.agents.McpServer
import dev.nucleusframework.composeswiftui.agents.PreviewModule
import dev.nucleusframework.composeswiftui.mac.Mac
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import javax.imageio.ImageIO
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class McpServerTest {
    private fun <T> project(block: (File) -> T): T {
        val root = Files.createTempDirectory("mcp").toFile().canonicalFile
        try {
            root.resolve("settings.gradle.kts").writeText("")
            root.resolve("shared/src/commonMain/kotlin").mkdirs()
            root.resolve("shared/build.gradle.kts").writeText("")
            return block(root)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun McpServer.call(tool: String, arguments: String): JsonObject =
        answer(JsonParser.parseString("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$tool","arguments":$arguments}}""").asJsonObject)!!.getAsJsonObject("result")

    private fun JsonObject.text() = getAsJsonArray("content")[0].asJsonObject["text"].asString

    @Test
    fun speaksMcpOneMessageALine() = project { root ->
        val output = ByteArrayOutputStream()
        val lines = listOf(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}""",
            """{"jsonrpc":"2.0","method":"notifications/initialized"}""", "", "nonsense",
            """{"jsonrpc":"2.0","id":"two","method":"tools/list"}""", """{"jsonrpc":"2.0","id":3,"method":"other"}""",
        )
        McpServer(root, null, PrintStream(output)).use { it.serve(lines.joinToString("\n").byteInputStream()) }
        val answers = output.toString().trim().lines().map { JsonParser.parseString(it).asJsonObject }
        assertEquals("2025-06-18", answers[0].getAsJsonObject("result")["protocolVersion"].asString)
        assertEquals(-32700, answers[1].getAsJsonObject("error")["code"].asInt)
        assertEquals("two", answers[2]["id"].asString)
        assertEquals(9, answers[2].getAsJsonObject("result").getAsJsonArray("tools").size())
        assertEquals(-32601, answers[3].getAsJsonObject("error")["code"].asInt)
        assertEquals(4, answers.size)
    }

    @Test
    fun toolsSayWhatIsWrong() = project { root ->
        root.resolve("shared/src/commonMain/kotlin/A.kt").writeText("package a\n@Composable\nfun Row(name: String, big: Boolean = true) {}\n@Preview\n@Composable\nfun RowPreview() {}\n")
        root.resolve("a.png").also { ImageIO.write(BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB), "png", it) }.copyTo(root.resolve("b.png"))
        McpServer(root, null, PrintStream(ByteArrayOutputStream())).use { server ->
            assertEquals("Missing filePath", server.call("render_swiftui_preview", "{}").text())
            val file = "shared/src/commonMain/kotlin/A.kt"
            assertTrue("takes parameters" in server.call("render_swiftui_preview", """{"filePath":"$file","composableName":"Row"}""").text())
            assertTrue("composeSwiftUI.remoteMac" in server.call("render_swiftui_preview", """{"filePath":"$file"}""").text())
            assertTrue("a.RowPreview: not built yet" in server.call("list_swiftui_previews", """{"filePath":"$file"}""").text())
            // Without a Mac, what needs none works.
            val same = server.call("compare_images", """{"image1Path":"a.png","image2Path":"b.png"}""")
            assertFalse(same["isError"].asBoolean, same.text())
        }
    }

    @Test
    fun findsTheModuleOfAFile() = project { root ->
        val module = PreviewModule.of(root.resolve("shared/src/commonMain/kotlin/A.kt"))!!
        assertEquals(":shared:render", module.task("render"))
        assertEquals(root, module.root)
        assertEquals(":render", PreviewModule(root, root).task("render"))
    }

    @Test
    fun throwawayCodeSeesItsContext() {
        val context = "package app.`in`\n\nimport app.data.User\n\n@Composable fun Card() {}\n"
        val code = AgentTools.scratch("import app.data.Other\n\n@PreviewLightDark\n@Composable\nfun Try() { Card() }", emptyList(), context, "s1")
        assertTrue(code.startsWith("package `app`.`in`.agentscratch.s1\n\nimport app.data.Other\n"))
        assertTrue("import app.data.User\n" in code && "import `app`.`in`.*\n" in code)
        assertEquals(listOf("app.in.agentscratch.s1.Try"), PreviewScanner.scan(code).map { it.qualifiedName })
        val named = AgentTools.scratch("", listOf("Card"), context, "s2")
        assertEquals(listOf("app.in.agentscratch.s2.CardAgentPreview"), PreviewScanner.scan(named).map { it.qualifiedName })
    }

    @Test
    fun callsOnAProjectWaitForEachOther(): Unit = project { root ->
        AppleBuilds(Mac(null), root.resolve("locks")).use { first ->
            AppleBuilds(Mac(null), root.resolve("locks")).use { other ->
                val order = java.util.Collections.synchronizedList(ArrayList<String>())
                val code = root.resolve("scratch/s1").apply { mkdirs() }
                val inside = CountDownLatch(1)
                val one = thread { first.lending(root, code) { first.alone(root) { inside.countDown(); Thread.sleep(300); order += "one ${code.exists()}" } } }
                inside.await()
                val two = thread { first.alone(root) { order += "two ${code.exists()}" } }
                listOf(one, two).forEach { it.join() }
                assertEquals(listOf("one true", "two false"), order)
                assertEquals("done", other.lending(root, code) { "done" })
                first.close()
                assertFailsWith<AgentException> { first.gradle(root, listOf("help"), emptyList()) }
                Unit
            }
        }
    }

    @Test
    fun runsAgainOnlyTheBuildsThatCanWork() {
        fun failed(output: String) = BuildResult(false, output, 0)
        val cache = failed("* What went wrong:\nConfiguration cache state could not be cached: field `a`\n\n* Try:")
        val host = failed("Configuration cache entry stored.\n* What went wrong:\nThe preview host didn't start\n\n* Try:")
        val disk = failed("* What went wrong:\n> java.io.FileNotFoundException: /Volumes/D/Gradle/caches/modules-2/modules-2.lock (Operation not permitted)")
        assertEquals(listOf(true, false, false), listOf(cache, host, disk).map(AppleBuilds::refusesConfigurationCache))
        assertEquals(listOf(false, false, true), listOf(cache, host, disk).map(AppleBuilds::lostDisk))
        assertFalse(AppleBuilds.lostDisk(BuildResult(true, disk.output, 0)))
    }

    @Test
    fun readsTheErrorsOfTheCompilers() {
        val kotlin = "> Task :shared:compileKotlinIosArm64 FAILED\ne: file:///repo/App.kt:12:5 Unresolved reference 'foo'.\n"
        assertEquals(listOf(BuildProblem("Unresolved reference 'foo'.", "/repo/App.kt", 12, 5)), AppleBuilds.problems(kotlin))
        val candidates = "e: file:///repo/App.kt:11:5 None of the following candidates is applicable:\nfun Text(text: String): Unit\nfun Text(text: Label): Unit\n\n> Task :other"
        assertEquals(
            "None of the following candidates is applicable:\nfun Text(text: String): Unit\nfun Text(text: Label): Unit",
            AppleBuilds.problems(candidates).single().message,
        )
        assertEquals(listOf(BuildProblem("cannot find 'Bar' in scope", "/repo/App.swift", 44, 10)), AppleBuilds.problems("/repo/App.swift:44:10: error: cannot find 'Bar' in scope"))
        assertEquals("Task 'x' not found.", AppleBuilds.problems("FAILURE\n\n* What went wrong:\nTask 'x' not found.\n\n* Try:\n> Run").single().message)
    }
}

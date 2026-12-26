package dev.nucleusframework.composeswiftui.gradle

import dev.nucleusframework.composeswiftui.agents.McpServer
import dev.nucleusframework.composeswiftui.mac.macOf
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** The previews and the Apple builds as tools for a coding agent, which starts this task itself: see [McpServer]. */
@DisableCachingByDefault(because = "Runs until the agent leaves")
abstract class ComposeSwiftUIMcpServerTask : DefaultTask() {
    /** The Mac to use over SSH, as `ssh` takes it. Default: this one. */
    @get:Internal
    abstract val remoteMac: Property<String>

    @get:Internal
    abstract val rootDirectory: DirectoryProperty

    @TaskAction
    fun run() {
        // The images are read without a screen: no icon in the Dock.
        if (System.getProperty("java.awt.headless") == null) System.setProperty("java.awt.headless", "true")
        val input = System.`in`
        McpServer(rootDirectory.get().asFile.canonicalFile, macOf(remoteMac.orNull), System.out).use { server ->
            val ended = CountDownLatch(1)
            // Not on this thread: cancelling the build interrupts the wait, but not a read.
            thread(name = "compose-swiftui-mcp-input", isDaemon = true) {
                try { server.serve(input) } finally { ended.countDown() }
            }
            ended.await()
        }
    }
}

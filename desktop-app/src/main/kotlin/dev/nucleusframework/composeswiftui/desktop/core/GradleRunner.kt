package dev.nucleusframework.composeswiftui.desktop.core

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

/**
 * Runs Gradle preview and Apple tasks locally (`./gradlew` / `gradlew.bat`) or on a configured remote Mac over SSH.
 * Serializes builds per Gradle root so concurrent UI & MCP requests share one daemon cleanly.
 */
class GradleRunner {
    private val executor = Executors.newCachedThreadPool { Thread(it, "CSUI-Gradle").apply { isDaemon = true } }
    private val builds = ConcurrentHashMap<String, Semaphore>()

    fun run(
        module: PreviewModule,
        task: String,
        arguments: List<String>,
        progress: (String) -> Unit,
        done: (Boolean, String) -> Unit,
    ) {
        executor.execute {
            start(module.rootProjectPath, listOf(module.taskPath(task)), arguments, module, task, progress, done)
        }
    }

    fun runTasks(
        rootProjectPath: String,
        tasks: List<String>,
        arguments: List<String>,
        progress: (String) -> Unit,
        done: (Boolean, String) -> Unit,
    ) {
        executor.execute {
            start(rootProjectPath, tasks, arguments, null, null, progress, done)
        }
    }

    private fun start(
        rootProjectPath: String,
        tasks: List<String>,
        arguments: List<String>,
        module: PreviewModule?,
        previewTask: String?,
        progress: (String) -> Unit,
        finished: (Boolean, String) -> Unit,
    ) {
        val lock = builds.getOrPut(rootProjectPath) { Semaphore(1) }
        lock.acquire()
        val done = { success: Boolean, output: String ->
            lock.release()
            finished(success, output)
        }
        MacHosts.workspace(rootProjectPath)?.let { workspace ->
            try {
                if (module != null && previewTask != null) {
                    RemoteGradle.run(workspace, module, previewTask, arguments, progress, done)
                } else {
                    RemoteGradle.runTasks(workspace, rootProjectPath, tasks, arguments, progress, done)
                }
            } catch (e: Throwable) {
                DesktopLog.warn("Remote Gradle failed", e)
                done(false, e.message ?: e.toString())
            }
            return
        }

        val root = File(rootProjectPath)
        val wrapper = if (HostOs.isWindows) File(root, "gradlew.bat") else File(root, "gradlew")
        val command = buildList {
            if (wrapper.isFile) {
                add(wrapper.absolutePath)
            } else {
                add(if (HostOs.isWindows) "gradle.bat" else "gradle")
            }
            add("--console=plain")
            addAll(tasks)
            addAll(arguments)
        }
        val output = StringBuilder()
        try {
            val process = ProcessBuilder(command)
                .directory(root)
                .redirectErrorStream(true)
                .start()
            process.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    output.append(line).append('\n')
                    if (line.startsWith("> Task ")) progress(line.removePrefix("> Task ").substringBefore(' '))
                }
            }
            val code = process.waitFor()
            done(code == 0, output.toString())
        } catch (e: Throwable) {
            DesktopLog.warn("Local Gradle failed", e)
            done(false, output.toString() + "\n" + (e.message ?: e.toString()))
        }
    }
}

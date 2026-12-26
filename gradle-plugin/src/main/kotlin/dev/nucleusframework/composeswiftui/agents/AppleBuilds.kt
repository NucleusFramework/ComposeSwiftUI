package dev.nucleusframework.composeswiftui.agents

import dev.nucleusframework.composeswiftui.mac.Mac
import dev.nucleusframework.composeswiftui.mac.MacCopy
import dev.nucleusframework.composeswiftui.mac.shellQuote
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** A request an agent got wrong (unknown file, no such preview): reported to it as is. */
internal class AgentException(message: String) : Exception(message)

/** A compiler error or a failure of a build, with its place when it has one. */
internal data class BuildProblem(val message: String, val path: String? = null, val line: Int = 0, val column: Int = 0) {
    override fun toString() = (path?.let { if (column > 0) "$it:$line:$column: " else "$it:$line: " } ?: "") + message
}

internal class BuildResult(val success: Boolean, val output: String, val milliseconds: Long)

/** The builds with Gradle and Xcode on [mac], one at a time in each project. Their outputs name the files of this computer. */
internal class AppleBuilds(
    private val mac: Mac,
    private val shared: File = File(System.getProperty("user.home"), ".compose-swiftui/locks"),
) : AutoCloseable {
    private val locks = ConcurrentHashMap<String, ReentrantLock>()
    private val running = HashSet<Process>()
    private var closed = false
    /** The throwaway code of the calls that run. */
    private val lent = ConcurrentHashMap.newKeySet<File>()

    val host: String get() = mac.remote?.let { "the Mac $it" } ?: "this Mac"

    /** Runs [block] with the project [root] to itself, among the agents of this computer. */
    fun <T> alone(root: File, block: () -> T): T = locks.getOrPut(root.path) { ReentrantLock() }.withLock {
        if (locks.getValue(root.path).holdCount > 1) return block()
        RandomAccessFile(beside(root, "agents"), "rw").use { file -> file.channel.lock().use { block() } }
    }

    private fun beside(root: File, what: String) =
        File(shared, "${Integer.toHexString(root.path.hashCode())}.$what").also { shared.mkdirs() }

    /**
     * Runs [block] with throwaway code in [folder] of the project [root], deleted afterwards here and on the Mac. Written down
     * first: what a failure or a crash leaves is deleted before the next build, which it could break.
     */
    fun <T> lending(root: File, folder: File, block: () -> T): T = alone(root) {
        clean(root)
        beside(root, "left").appendText(folder.path + "\n")
        lent += folder
        try {
            block()
        } finally {
            lent -= folder
            runCatching { clean(root) }
        }
    }

    private fun clean(root: File) {
        val list = beside(root, "left").takeIf(File::isFile) ?: return
        val copy = MacCopy(mac, root)
        val (kept, left) = list.readLines().filter(String::isNotBlank).map(::File).partition { it in lent }
        val failed = left.filter { folder -> folder.deleteRecursively(); folder.exists() || !copy.forget(folder).success }
        if (kept.isEmpty() && failed.isEmpty()) list.delete() else list.writeText((kept + failed).joinToString("") { "${it.path}\n" })
        if (failed.isNotEmpty()) throw AgentException("Couldn't delete the throwaway code of an earlier call on $host: ${failed.joinToString()}")
    }

    /**
     * Runs [tasks] of the Gradle build [root]. [sent] are files the copy of the project leaves out, [brought] the folders to
     * bring back.
     */
    fun gradle(
        root: File, tasks: List<String>, arguments: List<String>, sent: List<File> = emptyList(), brought: List<File> = emptyList(),
        progress: (String) -> Unit = {},
    ): BuildResult = alone(root) {
        clean(root)
        val copy = MacCopy(mac, root)
        send(copy, sent)
        val words = (listOf("--console=plain") + tasks + arguments).joinToString(" ") { shellQuote(it) }
        val command = "cd ${shellQuote(copy.onMac(root))} && " +
            "{ [[ -n \$ANDROID_HOME || ! -d \$HOME/Library/Android/sdk ]] || export ANDROID_HOME=\$HOME/Library/Android/sdk; } && " +
            // On this Mac, Gradle has its own locks, and its wrapper may be missing.
            if (mac.remote != null) "lockf -k ${shellQuote(copy.lock)} ./gradlew $words" else "if [[ -f gradlew ]]; then sh ./gradlew $words; else gradle $words; fi"
        var result = follow(copy, command, progress)
        if (mac.remote != null && lostDisk(result)) {
            send(copy, sent)
            result = follow(copy, command, progress)
        }
        for (folder in brought) copy.bring(folder).let {
            // What an earlier build left here would pass for the result of this one.
            if (result.success && !it.success) throw AgentException("The build succeeded on $host, but ${folder.name} couldn't be copied back:\n${it.output}")
        }
        result
    }

    /** Runs `xcodebuild` on [project], a folder of [root], with the shell command that sets `dest`, its destination, and maybe `settings`. */
    fun xcode(root: File, project: File, scheme: String, configuration: String, action: String, destination: String, progress: (String) -> Unit): BuildResult =
        alone(root) {
            clean(root)
            val copy = MacCopy(mac, if (project.startsWith(root)) root else project.parentFile)
            send(copy, emptyList())
            val derivedData = "${mac.home}/.compose-swiftui/DerivedData/${Integer.toHexString(project.path.hashCode())}"
            follow(
                copy,
                """
                    mkdir -p ${shellQuote(derivedData)} ${shellQuote(copy.lock.substringBeforeLast('/'))} || exit 1
                    settings=()
                    $destination
                    lockf -k ${shellQuote(copy.lock)} xcodebuild ${if (project.extension == "xcworkspace") "-workspace" else "-project"} ${shellQuote(copy.onMac(project))} \
                      -scheme ${shellQuote(scheme)} -configuration ${shellQuote(configuration)} -destination "${'$'}dest" -derivedDataPath ${shellQuote(derivedData)} ${shellQuote(action)} "${'$'}{settings[@]}"
                """.trimIndent(),
                progress,
            )
        }

    private fun send(copy: MacCopy, files: List<File>) {
        for (step in listOf({ copy.send() }) + files.map { { copy.send(it) } }) {
            step().takeIf { !it.success }?.let { throw AgentException("Couldn't copy the project to $host:\n${it.output}") }
        }
    }

    private fun follow(copy: MacCopy, command: String, progress: (String) -> Unit): BuildResult {
        val started = System.nanoTime()
        val process = synchronized(running) {
            if (closed) throw AgentException("The server is stopping")
            mac.start(command).also(running::add)
        }
        try {
            process.outputStream.close()
            val output = StringBuilder()
            process.inputStream.bufferedReader().forEachLine { line ->
                output.appendLine(line)
                if (line.startsWith("> Task ")) progress(line.removePrefix("> Task ").substringBefore(' '))
            }
            return BuildResult(process.waitFor() == 0, copy.toHere(output.toString()), (System.nanoTime() - started) / 1_000_000)
        } finally {
            synchronized(running) { running -= process }
            process.destroy()
        }
    }

    /** Ends the builds that run; those that wait won't start. */
    override fun close() = synchronized(running) {
        closed = true
        running.forEach { it.destroy() }
    }

    companion object {
        private val compilerError = Regex("""^(?:e: )?(?:file://)?(/.+?|[A-Za-z]:.+?):(\d+):(?:(\d+):?)? (?:error: )?(.*)$""")

        /** The errors of the compilers in the output of Gradle or Xcode, else what Gradle says went wrong, else the end. */
        fun problems(output: String): List<BuildProblem> {
            val lines = output.lines().map(String::trim)
            val errors = lines.mapIndexedNotNull { i, line ->
                // "None of the following candidates is applicable:", with the candidates on the lines after it.
                fun details() = if (!line.endsWith(":")) "" else lines.drop(i + 1)
                    .takeWhile { it.isNotEmpty() && !it.startsWith("e: ") && !it.startsWith("w: ") && !it.startsWith("> ") }.take(12)
                    .joinToString("") { "\n$it" }
                when {
                    line.startsWith("e: ") || ": error: " in line -> compilerError.find(line)?.destructured
                        ?.let { (path, row, column, message) -> BuildProblem(message + details(), path, row.toInt(), column.toIntOrNull() ?: 0) }
                        ?: BuildProblem(line.removePrefix("e: "))
                    line.startsWith("xcodebuild: error:") -> BuildProblem(line.removePrefix("xcodebuild: error:").trim())
                    line.startsWith("ld: ") && "error" in line.lowercase() || line.startsWith("Undefined symbols") -> BuildProblem(line)
                    else -> null
                }
            }.distinct()
            if (errors.isNotEmpty()) return errors
            val explanation = lines.dropWhile { !it.startsWith("* What went wrong:") }.drop(1).takeWhile { !it.startsWith("* Try:") }
                .joinToString("\n").trim().removePrefix(">").trim()
            return listOf(BuildProblem(explanation.ifEmpty { "The build failed:\n" + tail(output, 15, 4000) }))
        }

        /**
         * macOS took a disk away from the Gradle daemon (an external one, reached with ssh), which ends with it: the next
         * daemon has the disk again.
         */
        fun lostDisk(result: BuildResult): Boolean = !result.success && lostDaemonFile.containsMatchIn(result.output)

        private val lostDaemonFile = Regex("""/(caches|daemon|\.gradle|\.kotlin)/\S* ?\(Operation not permitted\)""")

        /** Whether the build failed for its configuration cache, that some builds can't have. */
        fun refusesConfigurationCache(result: BuildResult): Boolean =
            !result.success && problems(result.output).all { it.path == null && configurationCache.containsMatchIn(it.message) }

        private val configurationCache = Regex("^Configuration cache (problems|state)", RegexOption.MULTILINE)

        fun tail(output: String, lines: Int, characters: Int): String {
            val end = output.lines().filter(String::isNotBlank).takeLast(lines).joinToString("\n")
            return if (end.length <= characters) end else "…\n" + end.takeLast(characters)
        }
    }
}

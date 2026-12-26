package dev.nucleusframework.composeswiftui.agents

import dev.nucleusframework.composeswiftui.mac.Mac
import dev.nucleusframework.composeswiftui.mac.MacCopy
import dev.nucleusframework.composeswiftui.mac.shellQuote
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** A request an agent got wrong (unknown file, no such preview): reported to it as is. */
internal class AgentException(message: String) : Exception(message)

/** A compiler error or a failure of a build, with its place when it has one. */
internal data class BuildProblem(val message: String, val path: String? = null, val line: Int = 0, val column: Int = 0) {
    override fun toString() = (path?.let { if (column > 0) "$it:$line:$column: " else "$it:$line: " } ?: "") + message
}

internal class BuildResult(val success: Boolean, val output: String, val milliseconds: Long)

/** The builds with Gradle and Xcode on [mac], one at a time in each project. Their outputs name the files of this computer. */
internal class AppleBuilds(private val mac: Mac) : AutoCloseable {
    private val locks = ConcurrentHashMap<String, Any>()
    private val running = ConcurrentHashMap.newKeySet<Process>()

    val host: String get() = mac.remote?.let { "the Mac $it" } ?: "this Mac"

    /**
     * Runs [tasks] of the Gradle build [root]. [sent] are files the copy of the project leaves out, [brought] the folders to
     * bring back.
     */
    fun gradle(
        root: File, tasks: List<String>, arguments: List<String>, sent: List<File> = emptyList(), brought: List<File> = emptyList(),
        progress: (String) -> Unit = {},
    ): BuildResult = synchronized(locks.getOrPut(root.path) { Any() }) {
        val copy = MacCopy(mac, root)
        send(copy, sent)?.let { return it }
        val words = (listOf("--console=plain") + tasks + arguments).joinToString(" ") { shellQuote(it) }
        val command = "cd ${shellQuote(copy.onMac(root))} && " +
            "{ [[ -n \$ANDROID_HOME || ! -d \$HOME/Library/Android/sdk ]] || export ANDROID_HOME=\$HOME/Library/Android/sdk; } && " +
            // On this Mac, Gradle has its own locks, and its wrapper may be missing.
            if (mac.remote != null) "lockf -k ${shellQuote(copy.lock)} ./gradlew $words" else "if [[ -f gradlew ]]; then sh ./gradlew $words; else gradle $words; fi"
        var result = follow(copy, mac.start(command), progress)
        if (mac.remote != null && lostDisk(result)) {
            send(copy, sent)?.let { return it }
            result = follow(copy, mac.start(command), progress)
        }
        brought.forEach { copy.bring(it) }
        result
    }

    /** Runs `xcodebuild` on [project], a folder of [root], with the shell command that sets `dest`, its destination, and maybe `settings`. */
    fun xcode(root: File, project: File, scheme: String, configuration: String, action: String, destination: String, progress: (String) -> Unit): BuildResult =
        synchronized(locks.getOrPut(root.path) { Any() }) {
            val copy = MacCopy(mac, if (project.startsWith(root)) root else project.parentFile)
            send(copy, emptyList())?.let { return it }
            val derivedData = "${mac.home}/.compose-swiftui/DerivedData/${Integer.toHexString(project.path.hashCode())}"
            follow(
                copy,
                mac.start(
                    """
                    mkdir -p ${shellQuote(derivedData)} ${shellQuote(copy.lock.substringBeforeLast('/'))} || exit 1
                    settings=()
                    $destination
                    lockf -k ${shellQuote(copy.lock)} xcodebuild ${if (project.extension == "xcworkspace") "-workspace" else "-project"} ${shellQuote(copy.onMac(project))} \
                      -scheme ${shellQuote(scheme)} -configuration ${shellQuote(configuration)} -destination "${'$'}dest" -derivedDataPath ${shellQuote(derivedData)} ${shellQuote(action)} "${'$'}{settings[@]}"
                    """.trimIndent(),
                ),
                progress,
            )
        }

    private fun send(copy: MacCopy, files: List<File>): BuildResult? {
        for (step in listOf({ copy.send() }) + files.map { { copy.send(it) } }) {
            step().takeIf { !it.success }?.let { throw AgentException("Couldn't copy the project to $host:\n${it.output}") }
        }
        return null
    }

    private fun follow(copy: MacCopy, process: Process, progress: (String) -> Unit): BuildResult {
        val started = System.nanoTime()
        running += process
        try {
            process.outputStream.close()
            val output = StringBuilder()
            process.inputStream.bufferedReader().forEachLine { line ->
                output.appendLine(line)
                if (line.startsWith("> Task ")) progress(line.removePrefix("> Task ").substringBefore(' '))
            }
            return BuildResult(process.waitFor() == 0, copy.toHere(output.toString()), (System.nanoTime() - started) / 1_000_000)
        } finally {
            running -= process
            process.destroy()
        }
    }

    /** Ends the builds that run. */
    override fun close() = running.forEach { it.destroy() }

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

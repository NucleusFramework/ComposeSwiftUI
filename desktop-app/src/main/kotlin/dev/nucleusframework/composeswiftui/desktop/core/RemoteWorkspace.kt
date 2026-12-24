package dev.nucleusframework.composeswiftui.desktop.core

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Resolves the local or remote Mac used for Apple tools from [SettingsStore]. */
object MacHosts {
    private val shells = ConcurrentHashMap<String, SshMacShell>()
    private val workspaces = ConcurrentHashMap<Pair<String, String>, RemoteWorkspace>()

    fun remote(): SshMacShell? {
        val settings = SettingsStore.current
        val destination = settings.remoteMac.trim()
        if (destination.isEmpty()) return null
        if (HostOs.isMac && !settings.remoteMacOnMac) return null
        return shells.getOrPut(destination) { SshMacShell(destination) }
    }

    fun shell(): MacShell? = remote() ?: LocalMacShell.takeIf { HostOs.isMac }

    fun label(shell: MacShell): String =
        if (shell.isRemote) "remote Mac (${(shell as? SshMacShell)?.destination ?: "SSH"})" else "this Mac"

    const val NO_MAC = "The Apple tools need a Mac: configure a Remote Mac SSH destination in Settings › Remote Mac."

    fun workspace(rootProjectPath: String): RemoteWorkspace? {
        val shell = remote() ?: return null
        val root = generateSequence(File(rootProjectPath)) { it.parentFile }
            .firstOrNull { File(it, ".git").exists() }?.path ?: rootProjectPath
        return workspaces.getOrPut(shell.destination to root) { RemoteWorkspace(shell, root) }
    }
}

/** A Gradle build mirrored on a remote Mac via `rsync` over SSH. */
class RemoteWorkspace(val shell: SshMacShell, val localRoot: String) {
    val remoteRoot: String by lazy {
        val name = File(localRoot).name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        "${shell.home}/.compose-swiftui/projects/$name-${Integer.toHexString(localRoot.hashCode())}"
    }

    val buildLock: String get() = "$remoteRoot/$BUILD_LOCK"

    fun toRemote(local: String): String =
        if (local == localRoot || local.startsWith("$localRoot${File.separator}") || local.startsWith("$localRoot/")) {
            remoteRoot + local.removePrefix(localRoot).replace(File.separatorChar, '/')
        } else {
            local
        }

    fun toRemote(local: File): String = toRemote(local.path)

    private val remoteRealRoot: String by lazy {
        shell.run("mkdir -p ${shellQuote(remoteRoot)} && cd ${shellQuote(remoteRoot)} && pwd -P", timeoutSeconds = 30)
            .takeIf { it.success }?.output?.trim()?.takeIf { it.startsWith("/") } ?: remoteRoot
    }

    fun toLocalText(text: String): String {
        val mapped = text.replace(remoteRoot, localRoot)
        return if (remoteRealRoot == remoteRoot) mapped else mapped.replace(remoteRealRoot, localRoot)
    }

    fun mentionsRemote(text: String): Boolean = remoteRoot in text || remoteRealRoot in text

    @Synchronized
    fun upload(): ShellResult {
        val started = System.nanoTime()
        shell.run("mkdir -p ${shellQuote(remoteRoot)}", timeoutSeconds = 30).takeIf { !it.success }?.let { return it }
        val result = rsync(
            listOf("--delete") + EXCLUDES.flatMap { listOf("--exclude", it) } +
                gitIgnoredProtections(File(localRoot)).flatMap { listOf("--filter", "P $it") },
            "$localRoot/",
            "${shell.destination}:$remoteRoot/",
        )
        DesktopLog.info("Uploaded $localRoot in ${(System.nanoTime() - started) / 1_000_000} ms")
        return result
    }

    fun downloadDirectory(relative: String, filters: List<String> = emptyList(), delete: Boolean = true): ShellResult {
        val local = File(localRoot, relative).apply { mkdirs() }
        return rsync(
            (if (delete) listOf("--delete") else emptyList()) + filters,
            "${shell.destination}:$remoteRoot/$relative/",
            "${local.path}/",
        )
    }

    fun write(file: File, content: ByteArray): ShellResult {
        val remote = toRemote(file)
        return shell.run("mkdir -p ${shellQuote(File(remote).parent)} && cat > ${shellQuote(remote)}", content, timeoutSeconds = 30)
    }

    fun read(file: File): String? {
        val result = shell.run("cat ${shellQuote(toRemote(file))} 2>/dev/null", timeoutSeconds = 30)
        return if (result.success) result.output else null
    }

    private fun rsync(options: List<String>, source: String, target: String): ShellResult {
        val command = listOf("rsync", "-a", "-e", shell.rsyncShell) + options + listOf(source, target)
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(10, TimeUnit.MINUTES)) process.destroyForcibly()
        val result = ShellResult(process.exitValue(), output)
        if (!result.success) DesktopLog.warn("rsync $source -> $target failed: $output")
        return result
    }

    companion object {
        const val BUILD_LOCK = ".compose-swiftui-build.lock"

        fun gitIgnoredProtections(root: File): List<String> =
            root.walkTopDown()
                .onEnter { it == root || it.name !in setOf("build", ".gradle", ".git", ".kotlin", ".idea", "node_modules", "DerivedData") }
                .filter { it.isFile && it.name == ".gitignore" }
                .flatMap { file ->
                    val dir = file.parentFile.relativeTo(root).invariantSeparatorsPath.let { if (it.isEmpty()) "" else "/$it" }
                    file.readLines().map { it.trim() }
                        .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("!") }
                        .flatMap { pattern ->
                            val anchored = pattern.trimEnd('/').contains('/')
                            val path = pattern.removePrefix("/")
                            if (anchored) listOf("$dir/$path") else listOf("$dir/$path", "$dir/**/$path")
                        }
                }
                .distinct()
                .toList()

        val EXCLUDES = listOf(
            "build/", ".gradle/", ".kotlin/", ".idea/", ".git/", "*.iml", ".DS_Store", "local.properties", BUILD_LOCK,
            "xcuserdata/", "DerivedData/", ".swiftpm/", "Pods/",
        )
    }
}

/** Runs Gradle preview and Apple tasks on a remote Mac. */
object RemoteGradle {
    fun run(
        workspace: RemoteWorkspace,
        module: PreviewModule,
        task: String,
        arguments: List<String>,
        progress: (String) -> Unit,
        done: (Boolean, String) -> Unit,
    ) {
        val upload = workspace.upload()
        if (!upload.success) {
            return done(false, "Couldn't copy the project to the Mac (${workspace.shell.destination}):\n${upload.output}")
        }
        val request = File(module.moduleDir, "build/composeSwiftUI/previewHost/ide-request.json")
        if (request.isFile) workspace.write(request, request.readBytes())

        val (success, output) = execute(workspace, module.rootProjectPath, listOf(module.taskPath(task)), arguments, progress)
        pullOutputs(workspace, module)
        done(success, output)
    }

    fun runTasks(
        workspace: RemoteWorkspace,
        rootProjectPath: String,
        tasks: List<String>,
        arguments: List<String>,
        progress: (String) -> Unit,
        done: (Boolean, String) -> Unit,
    ) {
        val upload = workspace.upload()
        if (!upload.success) {
            return done(false, "Couldn't copy the project to the Mac (${workspace.shell.destination}):\n${upload.output}")
        }
        val (success, output) = execute(workspace, rootProjectPath, tasks, arguments, progress)
        done(success, output)
    }

    private fun execute(
        workspace: RemoteWorkspace,
        rootProjectPath: String,
        tasks: List<String>,
        arguments: List<String>,
        progress: (String) -> Unit,
    ): Pair<Boolean, String> {
        val output = StringBuilder()
        val command = buildString {
            append("cd ${shellQuote(workspace.toRemote(rootProjectPath))} && ")
            append("{ [[ -n \$ANDROID_HOME || ! -d \$HOME/Library/Android/sdk ]] || export ANDROID_HOME=\$HOME/Library/Android/sdk; } && ")
            append("lockf -k ${shellQuote(workspace.buildLock)} ./gradlew --console=plain ")
            append((tasks + arguments).joinToString(" ") { shellQuote(it) })
        }
        val process = workspace.shell.start(command)
        process.inputStream.bufferedReader().useLines { lines ->
            for (line in lines) {
                output.append(line).append('\n')
                if (line.startsWith("> Task ")) progress(line.removePrefix("> Task ").substringBefore(' '))
            }
        }
        val success = process.waitFor() == 0
        return success to workspace.toLocalText(output.toString())
    }

    fun pullOutputs(workspace: RemoteWorkspace, module: PreviewModule) {
        val started = System.nanoTime()
        val moduleDir = File(module.moduleDir).relativeTo(File(workspace.localRoot)).invariantSeparatorsPath
            .let { if (it.isEmpty()) "" else "$it/" }
        workspace.downloadDirectory("${moduleDir}build/composeSwiftUI/previews")
        workspace.downloadDirectory("${moduleDir}build/generated/composeSwiftUI/previews")
        workspace.downloadDirectory("${moduleDir}build/composeSwiftUI/previewHost", HOST_STATE_FILTERS, delete = false)
        mapPaths(workspace, module.previewsDir)
        mapPaths(workspace, module.manifestFile.parentFile)
        DesktopLog.info("Pulled outputs of ${module.gradlePath} in ${(System.nanoTime() - started) / 1_000_000} ms")
    }

    private val HOST_STATE_FILTERS = listOf(
        "--exclude", "ide-*",
        "--include", "mac/",
        "--include", "*.json",
        "--include", "*.build",
        "--include", "*.stamp",
        "--include", "bundle-id",
        "--exclude", "*/",
        "--exclude", "*",
    )

    private fun mapPaths(workspace: RemoteWorkspace, dir: File) {
        dir.listFiles()?.filter { it.isFile && it.extension in setOf("json", "txt", "md") }?.forEach { file ->
            val text = file.readText()
            if (workspace.mentionsRemote(text)) file.writeText(workspace.toLocalText(text))
        }
    }
}

package dev.nucleusframework.composeswiftui.desktop.core

import java.io.Closeable
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_DELETE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.WatchKey
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Recursively watches `.kt` files under a project root using Java's `WatchService`. */
class ProjectWatcher(
    private val root: File,
    private val onKotlinFileChanged: (File) -> Unit,
) : Closeable {
    private val running = AtomicBoolean(true)
    private val watchService = FileSystems.getDefault().newWatchService()
    private val keys = ConcurrentHashMap<WatchKey, Path>()
    private val lastFired = ConcurrentHashMap<String, Long>()
    private val ignored = setOf("build", ".gradle", ".git", ".idea", ".kotlin", "node_modules", "DerivedData", "Pods", ".swiftpm")

    private val thread = Thread({
        runCatching { registerTree(root.toPath()) }
        while (running.get()) {
            val key = try {
                watchService.take()
            } catch (_: Exception) {
                break
            }
            val dir = keys[key] ?: continue
            for (event in key.pollEvents()) {
                val kind = event.kind()
                val name = event.context() as? Path ?: continue
                val child = dir.resolve(name)
                if (kind == ENTRY_CREATE && Files.isDirectory(child) && child.fileName.toString() !in ignored) {
                    runCatching { registerTree(child) }
                }
                if (kind == ENTRY_CREATE || kind == ENTRY_MODIFY || kind == ENTRY_DELETE) {
                    val file = child.toFile()
                    if (file.extension == "kt" && !isIgnoredPath(file)) {
                        val now = System.currentTimeMillis()
                        val prev = lastFired.put(file.path, now) ?: 0L
                        // Deduplicate duplicate OS modify events within 80 ms.
                        if (now - prev >= 80) {
                            runCatching { onKotlinFileChanged(file) }
                        }
                    }
                }
            }
            if (!key.reset()) keys.remove(key)
        }
    }, "CSUI-Watcher").apply { isDaemon = true; start() }

    private fun registerTree(start: Path) {
        if (!Files.isDirectory(start)) return
        Files.walkFileTree(start, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir != start && dir.fileName.toString() in ignored) return FileVisitResult.SKIP_SUBTREE
                runCatching {
                    val key = dir.register(watchService, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE)
                    keys[key] = dir
                }
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun isIgnoredPath(file: File): Boolean {
        val parts = file.relativeToOrNull(root)?.invariantSeparatorsPath?.split('/').orEmpty()
        return parts.any { it in ignored }
    }

    override fun close() {
        running.set(false)
        runCatching { watchService.close() }
        thread.interrupt()
    }
}

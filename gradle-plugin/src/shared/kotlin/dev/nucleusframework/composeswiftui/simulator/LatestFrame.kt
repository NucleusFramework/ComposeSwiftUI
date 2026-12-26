package dev.nucleusframework.composeswiftui.simulator

import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread

/**
 * Decodes the pictures of a screen on a thread of its own, and gives them to [show]. When they come faster than they are
 * decoded, only the last one counts: a viewer that is late skips pictures instead of showing the past.
 */
class LatestFrame<T : Any>(name: String, private val decode: (ByteArray) -> T?, private val show: (T) -> Unit) : AutoCloseable {
    private val waiting = AtomicReference<ByteArray?>()
    @Volatile private var closed = false
    private val worker = thread(name = name, isDaemon = true) {
        while (!closed) {
            val payload = waiting.getAndSet(null)
            if (payload == null) {
                LockSupport.park(this)
                continue
            }
            val frame = runCatching { decode(payload) }.getOrNull() ?: continue
            if (!closed) show(frame)
        }
    }

    fun offer(payload: ByteArray) {
        waiting.set(payload)
        LockSupport.unpark(worker)
    }

    override fun close() {
        closed = true
        LockSupport.unpark(worker)
    }
}

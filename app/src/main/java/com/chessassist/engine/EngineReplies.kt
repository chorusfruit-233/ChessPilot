package com.chessassist.engine

import io.github.a1175815821.chesspilot.LineReader
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One reader per process/socket. Only the owner of a search consumes replies.
 * Wake-ups never write to a pipe and cannot be confused with protocol data. */
internal class EngineReplies(input: InputStream, name: String, onEnd: () -> Unit) {
    private val eof = Any()
    private val signal = Any()
    private val wakeQueued = AtomicBoolean()
    private val lines = ArrayBlockingQueue<Any>(512)
    @Volatile var open = true
        private set

    init {
        Thread({
            try {
                val reader = LineReader(input)
                while (open) {
                    val line = reader.readLine() ?: break
                    if (!lines.offer(line)) {
                        // A partial stream must never be used for another search.
                        lines.clear()
                        break
                    }
                }
            } catch (_: IOException) {
                // EOF/transport error is delivered to the owner below.
            } finally {
                open = false
                if (!lines.offer(eof)) abort()
                onEnd()
            }
        }, name).apply { isDaemon = true; start() }
    }

    /** null means timeout. Empty string asks the owner to re-check cancellation. */
    fun next(deadlineNs: Long): String? {
        val remaining = deadlineNs - System.nanoTime()
        if (remaining <= 0) return null
        return when (val line = lines.poll(remaining, TimeUnit.NANOSECONDS)) {
            null -> null
            eof -> throw IOException("Engine stream ended")
            signal -> {
                wakeQueued.set(false)
                ""
            }
            else -> line as String
        }
    }

    fun wake() {
        if (wakeQueued.compareAndSet(false, true) && !lines.offer(signal)) wakeQueued.set(false)
    }

    fun abort() {
        open = false
        lines.clear()
        lines.offer(eof)
    }
}

package com.chessassist.engine

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One stdout reader for the lifetime of one Stockfish process. Only the search owner
 * writes UCI commands or consumes replies. Other threads can wake it without touching
 * the pipe. Deadlines cover a silent engine as well as one still streaming info.
 */
internal class UciProcess(binary: File) : Closeable {
    private val process = ProcessBuilder(binary.absolutePath).redirectErrorStream(true).start()
    private val closed = AtomicBoolean()
    private val lines = ArrayBlockingQueue<String>(512)
    private val input = process.outputStream.bufferedWriter(Charsets.UTF_8)
    private val eof = "\u0000eof"
    private val signal = "\u0000signal"

    init {
        Thread({
            try {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { output ->
                    while (!closed.get()) {
                        val line = output.readLine() ?: break
                        // Never lose an old bestmove and then mistake it for a new one.
                        if (!lines.offer(line)) break
                    }
                }
            } catch (_: IOException) {
                // Expected when stop() destroys the process from a different thread.
            } finally {
                close()
            }
        }, "stockfish-output").apply { isDaemon = true; start() }
    }

    val alive: Boolean get() = !closed.get() && process.isAlive

    fun send(vararg commands: String) {
        check(alive) { "Stockfish exited" }
        for (command in commands) {
            require('\n' !in command && '\r' !in command)
            input.write(command)
            input.newLine()
        }
        input.flush()
    }

    /** An empty line just asks the owner to recheck its cancellation flag. */
    fun next(deadlineNs: Long): String {
        val remaining = deadlineNs - System.nanoTime()
        val line = if (remaining <= 0) null else lines.poll(remaining, TimeUnit.NANOSECONDS)
        return when (line) {
            null -> throw IOException("Stockfish timed out")
            eof -> throw IOException("Stockfish exited")
            signal -> ""
            else -> line
        }
    }

    fun wakeReader() {
        lines.offer(signal)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        lines.clear()
        lines.offer(eof)
        process.destroy()
    }
}

package com.chessassist.engine

import java.io.Closeable
import java.io.File
import java.io.IOException

/** The owner is the only writer. stop() can destroy the process concurrently. */
internal class UciProcess(binary: File) : Closeable {
    private val process = ProcessBuilder(binary.absolutePath).redirectErrorStream(true).start()
    private val input = process.outputStream.bufferedWriter(Charsets.UTF_8)
    private val replies = EngineReplies(process.inputStream, "stockfish-output") { process.destroy() }

    val alive: Boolean get() = replies.open && process.isAlive

    fun send(vararg commands: String) {
        check(alive) { "Stockfish exited" }
        for (command in commands) {
            require('\n' !in command && '\r' !in command)
            input.write(command)
            input.newLine()
        }
        input.flush()
    }

    fun next(deadlineNs: Long): String =
        replies.next(deadlineNs) ?: throw IOException("Stockfish timed out")

    fun wakeReader() = replies.wake()

    override fun close() {
        replies.abort()
        process.destroy()
    }
}

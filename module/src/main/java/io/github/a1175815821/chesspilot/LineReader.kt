package io.github.a1175815821.chesspilot

import java.io.IOException
import java.io.InputStream

/**
 * Bounded, newline-delimited UTF-8. Preserve a partial frame across socket
 * timeouts, including a split multi-byte character. Never parse truncated EOF.
 */
class LineReader(private val input: InputStream, limit: Int = 16_384) {
    private val chunk = ByteArray(4096)
    private val frame = ByteArray(limit)
    private var offset = 0
    private var end = 0
    private var size = 0

    fun readLine(): String? {
        while (true) {
            if (offset == end) {
                val count = input.read(chunk)
                if (count < 0) return null
                end = count
                offset = 0
            }
            val start = offset
            while (offset < end && chunk[offset] != '\n'.code.toByte()) offset++
            val length = offset - start
            if (size + length > frame.size) throw IOException("Line exceeds " + frame.size + " bytes")
            if (length > 0) {
                chunk.copyInto(frame, size, start, offset)
                size += length
            }
            if (offset < end) {
                offset++
                val bytes = if (size > 0 && frame[size - 1] == '\r'.code.toByte()) size - 1 else size
                size = 0
                return String(frame, 0, bytes, Charsets.UTF_8)
            }
        }
    }
}

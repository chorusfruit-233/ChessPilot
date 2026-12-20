package io.github.a1175815821.chesspilot

import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.SocketTimeoutException
import org.junit.Assert.*
import org.junit.Test

class LineReaderTest {
    @Test fun splitUtf8FrameSurvivesATimeoutAndKeepsTheNextLine() {
        val bytes = "升变\nb1c3\r\n\ntruncated".toByteArray()
        val reader = LineReader(object : ByteArrayInputStream(bytes) {
            var reads = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                reads++
                if (reads == 2) throw SocketTimeoutException()
                return super.read(b, off, if (reads == 1) 2 else len)
            }
        })
        try {
            reader.readLine()
            fail("Expected simulated timeout")
        } catch (_: SocketTimeoutException) { }
        assertEquals("升变", reader.readLine())
        assertEquals("b1c3", reader.readLine())
        assertEquals("", reader.readLine())
        assertNull(reader.readLine())
    }

    @Test fun boundsAreAppliedPerFrameNotPerChunk() {
        val exact = "z".repeat(8192)
        val reader = LineReader(ByteArrayInputStream("$exact\n$exact\nx$exact\n".toByteArray()), 8192)
        assertEquals(exact, reader.readLine())
        assertEquals(exact, reader.readLine())
        try {
            reader.readLine()
            fail("Overlong frame was accepted")
        } catch (_: IOException) { }
    }
}

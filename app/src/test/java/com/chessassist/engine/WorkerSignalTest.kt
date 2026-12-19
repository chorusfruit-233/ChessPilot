package com.chessassist.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WorkerSignalTest {
    @Test fun updateBeforeWaitIsRememberedAndManyUpdatesCoalesce() {
        val signal = WorkerSignal()
        val first = signal.revision
        repeat(100) { signal.signal() }
        val resumed = CountDownLatch(1)
        val worker = Thread {
            signal.awaitChange(first)
            resumed.countDown()
        }.apply { isDaemon = true; start() }
        try {
            assertTrue(resumed.await(1, TimeUnit.SECONDS))
            assertEquals(100, signal.revision)
        } finally {
            signal.signal()
            worker.join(1000)
        }
    }
}

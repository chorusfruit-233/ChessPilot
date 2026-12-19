package com.chessassist.engine

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class StockfishClientTest {
    private val opening = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
    private val afterE4 = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1"
    private val target = "rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR w KQkq - 0 2"
    private val mate = "7k/6Q1/6K1/8/8/8/8/8 b - - 0 1"
    private val stalemate = "7k/5Q2/6K1/8/8/8/8/8 b - - 0 1"
    private val config = { LocalResources(1, 16, false) }

    @Test fun malformedPositionsAreRejectedBeforeTheyCanTerminateTheProcess() {
        for (invalid in listOf(
            "", "$opening\nquit", "$opening ", opening.replace("8/8", "7/8"),
            opening.replace("rnbqkbnr", "rnqqkbnr"), opening.replace("KQkq", "KQK"),
            opening.replace(" - ", " e3 "), opening.replace("0 1", "40000 1"),
            opening.replace("0 1", "0 -1"), mate.replace(" b ", " w "),
            "8/8/8/8/8/8/8/8 w - - 0 1", "Kk6/8/8/8/8/8/8/8 w - - 0 1",
            "K6k/8/8/8/8/8/8/p7 w - - 0 1", "KN5k/8/8/8/8/8/8/8 w - - +1 2",
        )) assertNull(invalid, PositionRules.load(invalid))
        listOf(opening, afterE4, target, mate, stalemate, afterE4.replace(" - ", " e3 "),
            "4k3/8/2Q5/8/8/2Q5/8/4K3 b - - 0 1").forEach {
            assertNotNull(it, PositionRules.load(it))
        }
    }

    @Test fun resourceLimitsKeepTheConfiguredSearchBudgetIndependent() {
        fun choose(free: Long = 8192, low: Boolean = false, berserk: Boolean = false,
                   hot: Boolean = false, powerSave: Boolean = false) =
            LocalResources.choose(8, 12_288, free, low, berserk, hot, powerSave)
        assertEquals(LocalResources(4, 128, false), choose())
        assertEquals(LocalResources(8, 512, true), choose(berserk = true))
        assertEquals(LocalResources(1, 512, true, "温控"), choose(berserk = true, hot = true))
        assertEquals(LocalResources(2, 128, false, "省电"), choose(powerSave = true))
        assertEquals(LocalResources(1, 32, true, "温控", true), choose(low = true, berserk = true, hot = true))
        assertEquals(64, choose(768).hashMb)
        assertEquals(128, choose(1700, berserk = true).hashMb)
        assertEquals(256, choose(3000, berserk = true).hashMb)
    }

    /** A blocked stdout cannot hold up either the handshake or teardown forever. */
    @Test(timeout = 5000) fun silentEngineTimesOutAndIsDestroyed() {
        assumeTrue(File("/bin/sh").canExecute())
        val binary = File.createTempFile("silent-uci-", ".sh")
        try {
            binary.writeText("#!/bin/sh\nwhile read -r line; do :; done\n")
            assertTrue(binary.setExecutable(true))
            val engine = StockfishClient(binary, config, timeoutMs = 100L)
            try {
                engine.start()
                fail("Silent process accepted")
            } catch (e: java.io.IOException) {
                assertTrue(e.message.orEmpty().contains("timed out"))
            } finally {
                assertFalse(engine.isRunning())
                engine.stop()
            }
        } finally {
            binary.delete()
        }
    }

    @Test(timeout = 5000) fun stoppedBeforeOrDuringStartupDoesNotLeaveAProcess() {
        assumeTrue(File("/bin/sh").canExecute())
        val binary = File.createTempFile("blocked-uci-", ".sh")
        try {
            binary.writeText("#!/bin/sh\nwhile read -r line; do :; done\n")
            assertTrue(binary.setExecutable(true))
            val engine = StockfishClient(binary, config)
            val failure = AtomicReference<Throwable?>()
            val worker = thread(isDaemon = true) {
                failure.set(runCatching { engine.start() }.exceptionOrNull())
            }
            val limit = System.nanoTime() + 2_000_000_000L
            while (!engine.isRunning() && System.nanoTime() < limit) Thread.sleep(1)
            engine.stop()
            worker.join(1000)
            assertFalse(worker.isAlive)
            assertFalse(engine.isRunning())
            assertNotNull(failure.get())
            assertThrows(IllegalStateException::class.java) { engine.start() }
        } finally {
            binary.delete()
        }
    }

    private fun realEngine(block: (StockfishClient) -> Unit) {
        val path = System.getenv("STOCKFISH_BIN")
        assumeTrue("Set STOCKFISH_BIN to run native integration tests", !path.isNullOrBlank())
        val engine = StockfishClient(File(requireNotNull(path)), config)
        try {
            engine.start()
            assertTrue(engine.isRunning())
            block(engine)
        } finally {
            engine.stop()
            assertFalse(engine.isRunning())
        }
    }

    @Test fun realEngineAcceptsOnlyLegalInputsAndDistinguishesMateAndStalemate() = realEngine { engine ->
        assertNull(engine.analyse(opening + "\nquit", 5))
        assertNull(engine.analyse(opening, 5, searchMoves = listOf("b1b8")))
        assertNull(engine.ponder(afterE4, "e2e4", 5, 2, AtomicBoolean()) {})
        assertTrue(engine.isRunning())
        val done = requireNotNull(engine.analyse(mate, 100, 4))
        assertEquals("(none)", done.uci)
        assertTrue(done.isMate)
        val stale = requireNotNull(engine.analyse(stalemate, 100, 4))
        assertEquals("(none)", stale.uci)
        assertFalse(stale.isMate)
        val ready = requireNotNull(engine.ponder(afterE4, "e7e5", 50, 5, AtomicBoolean()) {})
        assertEquals(target, ready.positionFen)
        assertEquals(5, ready.depth)
        assertNotNull(ready.scoreCp)
        assertTrue(requireNotNull(ready.stats?.nodes) > 0)
        assertTrue(requireNotNull(ready.stats?.timeMs) >= 0)
        assertTrue(PositionRules.load(target)!!.legalMoves().any { it.toString() == ready.uci })
        assertEquals("a7a8n", engine.analyse("8/P7/6k1/8/8/8/8/4K3 w - - 0 1", 50, 3, listOf("a7a8n"))?.uci)
    }

    @Test fun realEngineDoesNotLeakCancelledPondersIntoTheNextSearch() = realEngine { engine ->
        repeat(24) { i ->
            val started = CountDownLatch(1)
            val staleReply = AtomicReference<BestMove?>()
            val cancel = AtomicBoolean()
            val worker = thread(isDaemon = true) {
                staleReply.set(engine.ponder(afterE4, "e7e5", 1, 90, cancel) {
                    if (it.depth >= 2) started.countDown()
                })
            }
            assertTrue("No streamed PV $i", started.await(10, TimeUnit.SECONDS))
            if (i % 2 == 0) engine.stopPonder() else {
                cancel.set(true)
                engine.wakeReader()
            }
            // Start immediately, even before the other thread has joined.
            val next = if (i % 2 == 0) "c7c5" else "d7d5"
            val result = requireNotNull(engine.analyse(afterE4, 1, 3, listOf(next)))
            worker.join(2000)
            assertFalse("Stale reader $i", worker.isAlive)
            assertNull(staleReply.get())
            assertEquals(next, result.uci)
            assertEquals(3, result.depth)
            assertTrue(engine.isRunning())
        }
    }
}

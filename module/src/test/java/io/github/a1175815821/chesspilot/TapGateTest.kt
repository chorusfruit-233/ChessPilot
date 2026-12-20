package io.github.a1175815821.chesspilot

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class TapGateTest {
    private val gate = TapGate()
    private fun move(uci: String = "e2e4", game: String = "A", fen: String = "position") =
        TapRequest(uci, fen, game, false, 450L)

    @Test fun lateCallbackCannotFinishOrSpendNewFlight() {
        val first = move()
        assertTrue(gate.begin(first))
        assertFalse(gate.begin(move()))
        gate.cancel()
        val current = move()
        assertTrue(gate.begin(current))
        assertFalse(gate.finish(first))
        assertFalse(gate.takeAttempt(first))
        assertTrue(gate.current(current))
        repeat(AutoPlayer.MAX_ATTEMPTS) { assertTrue(gate.takeAttempt(current)) }
        assertFalse(gate.takeAttempt(current))
        assertTrue(gate.finish(current))
        assertFalse(gate.begin(move()))
    }

    @Test fun missingLayoutConsumesNoAttempt() {
        repeat(8) {
            val request = move()
            assertTrue(gate.begin(request))
            assertTrue(gate.finish(request))
        }
        val valid = move()
        assertTrue(gate.begin(valid))
        assertTrue(gate.takeAttempt(valid))
    }

    @Test fun promotionsShareSinglePairEvenIfSelectionChanges() {
        val queen = move("a7a8q")
        assertTrue(gate.begin(queen))
        assertTrue(gate.takeAttempt(queen))
        assertFalse(gate.begin(move("a7a8r")))
        assertFalse(gate.takeAttempt(queen))
        assertTrue(gate.finish(queen))
        assertFalse(gate.begin(move("a7a8n")))
        assertTrue(gate.begin(move("a7a8n", "B")))
    }

    @Test fun newBoardSupersedesOldBoard() {
        val first = move()
        val second = move(fen = "next")
        assertTrue(gate.begin(first))
        assertTrue(gate.begin(second))
        assertFalse(gate.current(first))
        assertFalse(gate.finish(first))
        assertTrue(gate.takeAttempt(second))
    }

    @Test fun concurrentDuplicatesOnlyClaimOnce() {
        val start = CountDownLatch(1)
        val count = AtomicInteger()
        val workers = List(10) {
            thread {
                start.await()
                if (gate.begin(move())) count.incrementAndGet()
            }
        }
        start.countDown()
        workers.forEach { it.join() }
        org.junit.Assert.assertEquals(1, count.get())
    }
}

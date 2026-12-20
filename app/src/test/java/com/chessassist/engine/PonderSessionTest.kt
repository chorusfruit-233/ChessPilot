package com.chessassist.engine

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class PonderSessionTest {
    @Test(timeout = 4000) fun readerWakesTheWorkerForProgressAndExitWithoutPeriodicPolling() {
        val job = PonderSession(source, "e7e5", listOf("e2e4"), com.chessassist.PonderLimits(700, 20))
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val events = WorkerSignal()
        val reader = job.start(events) { update ->
            update(BestMove("b1c3", null, 20, 8, positionFen = target))
            entered.countDown()
            release.await(3, TimeUnit.SECONDS)
            BestMove("g1f3", null, 20, 20, positionFen = target)
        }
        try {
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            assertEquals(1L, events.revision)
            assertTrue(requireNotNull(job.nextUpdateMs()) > 170_000L)
            assertNull(job.readyResult())
            release.countDown()
            events.awaitChange(1L, 1_000L)
            assertEquals(2L, events.revision)
            assertNull(job.nextUpdateMs())
            assertEquals("g1f3", job.readyResult()?.uci)
        } finally {
            release.countDown()
            reader.join(1000L)
        }
    }

    @Test fun completedReplyBelowTheRequestedDepthCannotBePlayed() {
        val job = PonderSession(source, "e7e5", listOf("e2e4"), com.chessassist.PonderLimits(700, 20))
        job.complete(BestMove("g1f3", null, 20, 19))
        assertNull(job.readyResult())
        job.complete(BestMove("g1f3", null, 20, 20))
        assertEquals(20, job.readyResult()?.depth)
    }

    private val source = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1"
    private val target = "rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR w KQkq - 0 2"
    private fun session() = PonderSession(source, "e7e5", listOf("e2e4"))
    private fun prepared() = BestMove("g1f3", "b8c6", 25, 18, positionFen = target)

    @Test fun finishedReplySurvivesRepeatedOpponentTicks() {
        val job = session()
        job.thread = Thread {} // A finished/not-alive thread still has useful work.
        job.update(prepared())
        repeat(20) {
            assertTrue(job.canKeep(source, "e7e5"))
            assertEquals("g1f3", job.result?.uci)
        }
    }

    @Test fun completedIterationsImproveThePreparedReply() {
        val job = session()
        job.update(prepared().copy(depth = 8))
        job.update(prepared().copy(uci = "b1c3", depth = 19))
        assertEquals(19, job.result?.depth)
        assertEquals("b1c3", job.result?.uci)
    }

    @Test fun exactPredictionHits() {
        val job = session()
        job.update(prepared())
        assertTrue(job.matches(target, listOf("e2e4", "e7e5")))
    }

    @Test fun differentOpponentMoveMisses() {
        val job = session()
        job.update(prepared())
        assertFalse(job.matches(target, listOf("e2e4", "c7c5")))
    }

    @Test fun sameLastMoveWithDifferentHistoryOrPositionMisses() {
        val job = session()
        job.update(prepared())
        assertFalse(job.matches(target, listOf("d2d4", "e7e5")))
        assertFalse(job.matches(source, listOf("e2e4", "e7e5")))
        assertFalse(job.matches(target, listOf("e2e4", "e7e5", "g1f3", "e7e5")))
    }

    @Test fun uncapturableEnPassantDifferenceStillHits() {
        val job = session()
        job.update(prepared())
        assertTrue(job.matches(target.replace(" - 0 2", " e6 0 2"), listOf("e2e4", "e7e5")))
        assertFalse(PonderSession.samePosition(
            "4k3/8/8/3pP3/8/8/8/4K3 w - d6 0 2",
            "4k3/8/8/3pP3/8/8/8/4K3 w - - 0 2"))
    }

    @Test fun pinnedEnPassantCapturesAreNotPartOfThePosition() {
        val noCapture = "k3r3/8/8/3pP3/8/8/8/4K3 w - d6 0 2"
        val canonical = noCapture.replace(" d6 ", " - ")
        assertTrue(PonderSession.samePosition(noCapture, canonical))
        assertTrue(PonderSession.samePosition(canonical, noCapture))
        // The c5 pawn can still capture, even though the e5 pawn is pinned.
        val twoPawns = "k3r3/8/8/2PpP3/8/8/8/4K3 w - d6 0 2"
        assertFalse(PonderSession.samePosition(twoPawns, twoPawns.replace(" d6 ", " - ")))
        assertFalse(PonderSession.samePosition(noCapture, canonical.replace("0 2", "2 3")))
        assertFalse(PonderSession.samePosition(noCapture, noCapture.replace(" d6 ", " f6 ")))
    }

    @Test fun lessonWithoutHistoryMustMatchEngineTarget() {
        val job = session()
        job.update(prepared())
        assertTrue(job.matches(target, emptyList()))
        assertFalse(job.matches(source, emptyList()))
    }

    @Test fun unchangedSourceHistoryRequiresAnExactTargetFen() {
        val job = session()
        assertFalse(job.matches(target, listOf("e2e4"))) // No engine target yet.
        job.update(prepared())
        assertTrue(job.matches(target, listOf("e2e4")))
        assertFalse(job.matches(source, listOf("e2e4")))
        assertFalse(job.matches(target, listOf("d2d4")))
    }

    @Test fun sourceHistoryCorrectionDoesNotDiscardCompletedIterations() {
        val job = PonderSession(source, "e7e5", emptyList())
        job.update(prepared())
        job.updateSourceHistory(source, listOf("e2e4"))
        assertEquals(18, job.result?.depth)
        assertTrue(job.matches(target, listOf("e2e4", "e7e5")))
        job.updateSourceHistory(target, listOf("e2e4", "e7e5"))
        job.updateSourceHistory(source, listOf("d2d4", "d7d5"))
        assertTrue(job.matches(target, listOf("e2e4", "e7e5")))
        assertFalse(job.matches(target, listOf("d2d4", "d7d5", "e7e5")))
    }

    @Test fun stoppingTheSearchFreezesTheReplyUntilItIsConsumedOrCancelled() {
        val job = session()
        job.update(prepared())
        job.stopSearch()
        job.update(prepared().copy(uci = "b1c3", depth = 30))
        assertTrue(job.stopFlag.get())
        assertEquals("g1f3", job.result?.uci)
        assertTrue(job.canKeep(source, "e7e5"))
        assertTrue(job.matches(target, listOf("e2e4", "e7e5")))
        job.cancel()
        assertNull(job.result)
        assertFalse(job.matches(target, listOf("e2e4", "e7e5")))
    }

    @Test fun promotionSuffixMustMatch() {
        val job = PonderSession(source, "e7e8q", emptyList())
        assertFalse(job.matches(target, listOf("e7e8n")))
        assertFalse(job.matches(target, listOf("e7e8")))
    }

    @Test fun cancelledWorkerCannotPublishIntoItsOldOrNextRound() {
        val old = session()
        old.update(prepared())
        old.cancel()
        old.update(prepared().copy(depth = 30))
        val next = session()
        assertNull(old.result)
        assertNull(next.result)
        assertFalse(old.canKeep(source, "e7e5"))
        assertFalse(old.matches(target, listOf("e2e4", "e7e5")))
    }
}

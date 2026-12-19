package com.chessassist.engine

import io.github.a1175815821.chesspilot.MatchClocks
import org.junit.Assert.*
import org.junit.Test

class DrawPolicyTest {
    private val repeated = "rnbqkb1r/pppppppp/5n2/8/8/8/PPPPPPPP/RNBQKBNR b KQkq - 3 2"
    private val moves = listOf("g1f3", "g8f6", "f3g1")
    private val equal = BestMove("f6g8", null, 0)
    private val lead = MatchClocks(5000, 8000, 1000)
    private val other = BestMove("e7e5", "g1f3", -10)

    private fun choose(
        clocks: MatchClocks? = lead, history: List<String> = moves, best: BestMove = equal,
        user: String? = "b", fen: String = repeated, now: () -> Long = { 2000L },
        search: (List<String>, Long) -> BestMove? = { _, _ -> error("unexpected extra search") },
    ) = DrawPolicy.choose(fen, history, user, clocks, best, now, search = search)

    @Test fun breaksTheCycleEarlyForBlackAndRechecksTime() {
        var time = 2000L
        assertSame(other, choose { allowed, budget ->
            assertEquals(600, budget)
            assertFalse("f6g8" in allowed)
            assertTrue("e7e5" in allowed)
            other
        })
        assertSame(equal, choose(now = { time }) { _, _ -> time = 4000; other })
        assertSame(other, choose(clocks = null) { _, _ -> other })
        val third = repeated.replace("3 2", "7 4")
        assertSame(other, choose(history = moves + "f6g8" + moves, fen = third) { _, _ -> other })
    }

    @Test fun fenOnlyHistoryMustBeConsecutiveAndFromTheSameLine() {
        val observed = listOf(
            "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1",
            "rnbqkbnr/pppppppp/8/8/8/5N2/PPPPPPPP/RNBQKB1R b KQkq - 1 1",
            "rnbqkb1r/pppppppp/5n2/8/8/5N2/PPPPPPPP/RNBQKB1R w KQkq - 2 2",
        )
        fun reply(history: List<String>) =
            DrawPolicy.choose(repeated, emptyList(), "b", lead, equal, { 2000 }, history) { _, _ -> other }
        assertSame(other, reply(observed))
        assertSame(equal, reply(observed.reversed()))
        assertSame(equal, reply(observed.drop(1)))
        assertSame(equal, reply(listOf(observed[0].replace("KQkq", "KQ")) + observed.drop(1)))
    }

    @Test fun requiresConfirmedAdvantageAndCorrectHistory() {
        for (clock in listOf(lead.copy(blackMs = 5900), lead.copy(blackMs = 6000),
            MatchClocks.UNAVAILABLE, lead.copy(sampledAtMs = 3000))) {
            assertSame(equal, choose(clocks = clock))
        }
        assertSame(equal, choose(user = null))
        assertSame(equal, choose(user = "w"))
        assertSame(equal, choose(history = moves.dropLast(1)))
        assertSame(equal, choose(history = listOf("b1c3", "g8f6", "c3b5")))
        for (cp in listOf(null, -200, -10000)) {
            val losing = equal.copy(scoreCp = cp)
            assertSame(losing, choose(best = losing))
        }
        assertSame(other, choose(best = other))
    }

    @Test fun rejectsLosingUnknownOrUnlistedAnswersIncludingOldServers() {
        for (result in listOf(null, other.copy(scoreCp = -200), other.copy(scoreCp = null),
            equal.copy(scoreCp = 500), other.copy(uci = "a1a8"))) {
            assertSame(equal, choose { _, _ -> result })
        }
    }

    @Test fun whiteAvoidsStalemateButNeverDeclinesMateEvenOnMoveFifty() {
        val fen = "7k/5K2/8/6Q1/8/8/8/8 w - - 0 1"
        val stalemate = BestMove("g5g6", null, 0)
        val mate = BestMove("g5g7", null, 10000, isMate = true)
        val white = MatchClocks(8000, 5000, 1000)
        assertSame(mate, choose(white, emptyList(), stalemate, "w", fen) { legal, _ ->
            assertTrue(mate.uci in legal)
            assertFalse("g5f5" in legal)
            mate
        })
        assertSame(stalemate, choose(lead, emptyList(), stalemate, "w", fen))
        val atLimit = fen.replace("0 1", "99 50")
        assertSame(mate, choose(white, emptyList(), mate, "w", atLimit))
        val unscoredMate = mate.copy(isMate = false, scoreCp = 0)
        assertSame(unscoredMate, choose(white, emptyList(), unscoredMate, "w", atLimit))
    }

    @Test fun avoidsDeadMaterialAndFiftyMoveDrawsOnlyWithALegalAlternative() {
        val take = BestMove("b2c3", null, 0)
        val move = BestMove("b2a3", null, 0)
        val bishop = "7k/8/8/8/8/2n5/1B6/K7 w - - 0 1"
        assertSame(move, choose(null, emptyList(), take, "w", bishop) { legal, _ ->
            assertTrue(move.uci in legal)
            move
        })
        val rook = BestMove("g1g2", null, 0)
        val limit = "7k/8/8/8/8/8/P7/K5R1 w - - 99 50"
        val pawn = BestMove("a2a4", null, 60)
        assertSame(pawn, choose(null, emptyList(), rook, "w", limit) { legal, _ ->
            assertEquals(setOf("a2a3", "a2a4"), legal.toSet())
            pawn
        })
        assertSame(rook, choose(null, emptyList(), rook, "w", limit.replace("P7", "8")))
        // The opponent could claim fifty moves immediately after a quiet rook move.
        assertSame(pawn, choose(null, emptyList(), rook, "w", limit.replace("99 50", "98 50")) { legal, _ ->
            // Rg7 forces Kxg7, a capture which also resets the counter.
            assertEquals(setOf("a2a3", "a2a4", "g1g7"), legal.toSet())
            pawn
        })
    }
}

package com.chessassist.engine

import com.github.bhlangonijr.chesslib.Board
import org.junit.Assert.*
import org.junit.Test

class GameHistoryTest {
    private val opening = Board().fen
    private val moves = listOf("e2e4", "e7e5", "g1f3", "b8c6", "f3g1", "c6b8")
    private fun positions(sequence: List<String>): List<String> {
        val board = Board()
        return listOf(board.fen) + sequence.map { uci ->
            assertTrue(board.doMove(board.legalMoves().first { it.toString() == uci }))
            board.fen
        }
    }

    private fun checked(fen: String) = CheckedPosition(fen, requireNotNull(PositionRules.load(fen)))

    @Test fun incrementalAndColdReplayAgreeAndForgetIrreversibleMoves() {
        val tracker = GameHistory()
        val fens = positions(moves)
        fens.forEachIndexed { i, fen ->
            val current = checked(fen)
            val prior = fens.take(i)
            val played = moves.take(i)
            val incremental = tracker.record(current, played, prior)
            val fresh = checked(fen)
            val replay = GameHistory().record(fresh, played, emptyList())
            assertEquals(replay, incremental)
            assertEquals(fresh.board.history, current.board.history)
            assertEquals(i == moves.size, current.board.isRepetition(2))
            if (i <= 2) assertNull(incremental) else {
                assertEquals(fens[2], incremental!!.root)
                assertEquals(played.drop(2), incremental.moves)
            }
        }
        val last = checked(fens.last())
        val line = GameHistory().record(last, moves, emptyList())!!
        assertEquals("position fen " + fens[2] + " moves g1f3 b8c6 f3g1 c6b8", line.uci(null))
        assertEquals(line.uci(null) + " d2d4", line.uci("d2d4"))
    }

    @Test fun lessonsWithMissingOrLateHistoryUseOnlyProvenTransitions() {
        val fens = positions(moves)
        val tracker = GameHistory()
        val first = checked(fens[2])
        assertNull(tracker.record(first, emptyList(), emptyList()))
        val second = checked(fens[3])
        val inferred = tracker.record(second, emptyList(), listOf(fens[2]))
        assertEquals(listOf("g1f3"), inferred?.moves)
        val third = checked(fens[4])
        val delayed = tracker.record(third, moves.take(3), listOf(fens[2], fens[3]))
        assertEquals(listOf("g1f3", "b8c6"), delayed?.moves)
        val complete = tracker.record(third, moves.take(4), fens.take(4))
        assertEquals(delayed, complete)
        assertEquals(3, third.board.history.size)
        assertEquals(fens[4], third.board.fen)
    }

    @Test fun matchingMoveNumbersCannotJoinTwoDifferentLines() {
        val lineA = positions(listOf("g1f3", "g8f6", "f3g1"))
        val lineB = positions(listOf("b1c3", "g8f6"))
        val position = checked(lineB.last())
        assertNull(GameHistory().record(position, emptyList(), lineA.take(2)))
        assertEquals(1, position.board.history.size)
        val last = checked(lineA.last())
        assertNull(GameHistory().record(last, emptyList(), listOf(opening, lineA[1])))
        assertNull(GameHistory().record(last, listOf("b1c3", "g8f6", "b1b8"), emptyList()))
    }

    @Test fun correctedMoveListRestoresAColdStart() {
        val fens = positions(moves)
        val tracker = GameHistory()
        val board = checked(fens.last())
        assertNull(tracker.record(board, moves.dropLast(1), emptyList()))
        assertFalse(board.board.isRepetition(2))
        assertNotNull(tracker.record(board, moves, emptyList()))
        assertTrue(board.board.isRepetition(2))
        assertEquals(5, board.board.history.size)
    }

    @Test fun rejectsWrongSideAndMissingPromotionSuffixEvenIfTheSquaresMatch() {
        val board = checked("8/P7/6k1/8/8/8/8/4K3 w - - 0 1")
        assertFalse(board.accepts(BestMove("a7a8", null, 100)))
        assertFalse(board.accepts(BestMove("g6g5", null, 100)))
        assertFalse(board.accepts(BestMove("a7a8n", null, 100, positionFen = opening)))
        for (piece in "qrbn") assertTrue(board.accepts(BestMove("a7a8$piece", null, 100)))
    }
}

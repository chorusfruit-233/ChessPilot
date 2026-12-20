package com.chessassist.engine

import io.github.a1175815821.chesspilot.GameEnd
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AutomaticEndTest {
    private fun position(fen: String) = CheckedPosition(fen, requireNotNull(PositionRules.load(fen)))

    @Test fun noMateIsPossibleEvenWithABishopOnEachSideOfTheSameColor() {
        val draw = GameEnd("INSUFFICIENT_MATERIAL", "DRAW")
        for (fen in listOf(
            "4k3/8/8/8/8/8/8/4K3 w - - 0 1",
            "4k3/8/8/8/8/8/8/2N1K3 b - - 0 1",
            "4kb2/8/8/8/8/8/8/2B1K3 w - - 0 1",
        )) assertEquals(fen, draw, position(fen).automaticEnd("w"))
        for (fen in listOf(
            "2b1k3/8/8/8/8/8/8/2B1K3 w - - 0 1",
            "4k3/8/8/8/8/8/8/2NNK3 b - - 0 1",
            "4kn2/8/8/8/8/8/8/2B1K3 w - - 0 1",
        )) assertNull(fen, position(fen).automaticEnd("w"))
    }

    @Test fun checkmateWinsOnTheLastReversibleMove() {
        val mate = position("7k/6Q1/6K1/8/8/8/8/8 b - - 150 92")
        assertEquals(GameEnd("CHECKMATE", "WIN"), mate.automaticEnd("w"))
        assertEquals(GameEnd("CHECKMATE", "LOSS"), mate.automaticEnd("b"))
        assertEquals(GameEnd("CHECKMATE"), mate.automaticEnd(null))
        val pieces = "4k3/8/8/8/8/8/8/R3K3 w - -"
        for (count in listOf(99, 100, 149)) assertNull(position("$pieces $count 90").automaticEnd("w"))
        assertEquals(GameEnd("SEVENTY_FIVE_MOVES", "DRAW"), position("$pieces 150 90").automaticEnd("w"))
    }

    @Test fun fivefoldRequiresAProvenHistory() {
        val cycle = listOf("g1f3", "g8f6", "f3g1", "f6g8")
        fun repetitions(count: Int, proof: Boolean): GameEnd? {
            val moves = List(count) { cycle }.flatten()
            val board = position("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - ${moves.size} ${1 + moves.size / 2}")
            if (proof) GameHistory().record(board, moves, emptyList())
            return board.automaticEnd("w")
        }
        assertNull(repetitions(2, true))
        assertNull(repetitions(3, true))
        assertNull(repetitions(4, false))
        assertEquals(GameEnd("REPETITION", "DRAW"), repetitions(4, true))
    }
}

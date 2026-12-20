package io.github.a1175815821.chesspilot

import org.junit.Assert.*
import org.junit.Test

class MoveHistoryReaderTest {
    private class Move(val move: String) {
        fun uci(): String { reads++; return move }
        companion object { var reads = 0 }
    }
    private class Editable(var move: String) {
        fun uci() = move
    }

    @Test fun aRenderReusesOnlyUnchangedElementsIncludingAfterAppendCorrectionAndTakeBack() {
        val reader = MoveHistoryReader("uci")
        val moves = mutableListOf(Move("e2e4"), Move("e7e5"))
        Move.reads = 0
        val first = reader.read(moves)
        assertEquals(listOf("e2e4", "e7e5"), first)
        repeat(1000) { assertSame(first, reader.read(moves)) }
        assertEquals(2, Move.reads)
        moves.add(Move("g1f3"))
        assertEquals(first + "g1f3", reader.read(moves))
        assertEquals(3, Move.reads)
        moves[1] = Move("c7c5")
        assertEquals(listOf("e2e4", "c7c5", "g1f3"), reader.read(moves))
        assertEquals("e7e5", first[1])
        moves.removeAt(2)
        assertEquals(listOf("e2e4", "c7c5"), reader.read(moves))
        assertEquals(4, Move.reads)
        reader.clear()
        assertEquals(2, reader.read(moves).size)
        assertEquals(6, Move.reads)
    }

    @Test fun aMutableModelAndDamagedHistoryCannotReturnCachedMoves() {
        val reader = MoveHistoryReader("uci")
        val move = Editable("e2e4")
        assertEquals(listOf("e2e4"), reader.read(listOf(move)))
        move.move = "g1f3"
        assertEquals(listOf("g1f3"), reader.read(listOf(move)))
        assertTrue(reader.read(listOf(move, null)).isEmpty())
        assertTrue(reader.read(emptyList<Move>()).isEmpty())
    }

    @Test fun boundBothRetainedHistoryAndTheBridgeFrame() {
        val reader = MoveHistoryReader("uci")
        val moves = List(1500) { Move("move" + it) }
        assertEquals(moves.takeLast(1024).map { it.move }, reader.read(moves))
    }
}

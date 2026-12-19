package io.github.a1175815821.chesspilot

import org.junit.Assert.*
import org.junit.Test

class FallbackFenTest {
    private val fen = "7k/P7/6K1/8/8/8/8/8 w - - 0 1"
    private val other = "Q6k/8/6K1/8/8/8/8/8 b - - 0 1"
    private class Holder(val position: String)

    @Test fun singleBoardSurvivesCyclesAndIncompleteFragmentsAreIgnored() {
        val source = mutableListOf<Any>()
        source.add(source)
        source.add(mapOf("entry" to Holder("Match(fen=$fen)")))
        assertEquals(fen, FallbackFen.find(source))
        assertNull(FallbackFen.find("Match(fen=" + fen.dropLast(3) + ")"))
        assertNull(FallbackFen.find("history $fen and $other"))
        assertEquals(fen, FallbackFen.find(arrayOf(fen, fen)))
    }

    @Test fun collectionIterationStopsAtTheBudgetEvenWhenChildrenAreNull() {
        var visits = 0
        val many = Iterable {
            object : Iterator<Any?> {
                override fun hasNext() = true
                override fun next(): Any? {
                    check(++visits <= 400) { "traversed an unbounded collection" }
                    return null
                }
            }
        }
        assertNull(FallbackFen.find(many))
        assertTrue(visits in 1..400)
    }
}

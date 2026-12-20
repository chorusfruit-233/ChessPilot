package com.chessassist.engine

/** Only completed, exact principal variations are usable as prepared replies. */
internal object PonderInfo {
    private const val PREFIX = "info depth "

    fun parse(line: String, fen: String?): BestMove? {
        if (fen == null || !line.startsWith(PREFIX) ||
            "lowerbound" in line || "upperbound" in line) return null
        val pv = line.indexOf(" pv ")
        if (pv < 0) return null
        val depth = line.word(PREFIX.length).toIntOrNull()?.takeIf { it in 1..256 } ?: return null
        val scoreAt = line.indexOf(" score ")
        if (scoreAt < 0 || scoreAt > pv) return null
        val score = scoreAt + 7
        val mate = line.startsWith("mate ", score)
        if (!mate && !line.startsWith("cp ", score)) return null
        val value = line.word(score + if (mate) 5 else 3).toIntOrNull() ?: return null
        // Read only the first two moves. Long PVs otherwise create dozens of
        // unused strings per iteration on the time-critical search thread.
        val first = line.nextWord(pv + 4)
        val move = line.word(first).takeIf(PositionRules::isMove) ?: return null
        val prediction = line.word(first + move.length).takeIf(PositionRules::isMove)
        return BestMove(
            move, prediction, if (mate) value * 10000 else value, depth, mate, fen,
            SearchStats(line.number(" time "), line.number(" nps "), line.number(" nodes ")),
        )
    }

    private fun String.nextWord(start: Int): Int {
        var index = start
        while (index < length && this[index].isWhitespace()) index++
        return index
    }

    private fun String.word(start: Int): String {
        val left = nextWord(start)
        var right = left
        while (right < length && !this[right].isWhitespace()) right++
        return substring(left, right)
    }

    private fun String.number(label: String): Long? {
        val at = indexOf(label)
        return if (at < 0) null else word(at + label.length).toLongOrNull()?.takeIf { it >= 0 }
    }
}

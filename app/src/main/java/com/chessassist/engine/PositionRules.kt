package com.chessassist.engine

import com.github.bhlangonijr.chesslib.Bitboard
import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.Piece
import io.github.a1175815821.chesspilot.GameEnd

/** Fifty moves allow a claim. The entire 75-move window matters for fivefold repetition. */
internal const val MAX_REVERSIBLE_PLIES = 75 * 2

/** Strict standard-chess inputs. Stockfish 19 exits on a malformed position. */
internal object PositionRules {
    private val uci = Regex("[a-h][1-8][a-h][1-8][qrbn]?")

    fun isMove(value: String): Boolean = value.length in 4..5 && uci.matches(value) &&
        (value[0] != value[2] || value[1] != value[3])

    fun load(fen: String): Board? {
        if (fen.length !in 20..110) return null
        val parts = fen.split(' ')
        if (parts.size != 6 || parts[1] != "w" && parts[1] != "b") return null
        val rights = parts[2]
        if (rights != "-" && (rights.length !in 1..4 || rights.any { it !in "KQkq" } ||
                rights.toSet().size != rights.length)) return null
        val ep = parts[3]
        val epRank = if (parts[1] == "w") '6' else '3'
        if (ep != "-" && (ep.length != 2 || ep[0] !in 'a'..'h' || ep[1] != epRank)) return null
        if (!counter(parts[4], 32767) || !counter(parts[5], 100000)) return null

        val count = IntArray(128)
        var rank = 8
        var file = 0
        for (ch in parts[0]) {
            when (ch) {
                '/' -> {
                    if (file != 8 || --rank < 1) return null
                    file = 0
                }
                in '1'..'8' -> file += ch - '0'
                in "PNBRQKpnbrqk" -> {
                    if ((rank == 1 || rank == 8) && (ch == 'P' || ch == 'p')) return null
                    count[ch.code]++
                    file++
                }
                else -> return null
            }
            if (file > 8) return null
        }
        if (rank != 1 || file != 8) return null
        for (pieces in SIDES) {
            if (count[pieces[0].code] != 1) return null
            var pawns = count[pieces[1].code]
            for (i in 2..5) {
                val initial = if (i == 2) 1 else 2
                pawns += (count[pieces[i].code] - initial).coerceAtLeast(0)
            }
            if (pawns > 8) return null
        }
        return try {
            val board = Board().apply { loadFromFen(fen) }
            val us = board.sideToMove
            if (board.squareAttackedBy(board.getKingSquare(us.flip()), us) != 0L) null else board
        } catch (_: RuntimeException) {
            null
        }
    }

    private val SIDES = arrayOf("KPQRBN", "kpqrbn")
    private fun counter(value: String, max: Int): Boolean =
        value.length in 1..6 && value.all { it in '0'..'9' } && value.toInt() <= max
}

/** Worker-confined snapshot. Validate every transport's answer against the
 * actual board, including prepared replies and underpromotions. */
internal class CheckedPosition(val fen: String, val board: Board) {
    val legal = board.legalMoves().associateBy { it.toString() }
    var line: PlayedLine? = null

    /** Automatic FIDE endings only. Threefold and 50 moves are claimable,
     * so wait for a host result in those cases. Mate takes precedence. */
    fun automaticEnd(user: String?): GameEnd? = when {
        legal.isEmpty() && board.isKingAttacked -> GameEnd("CHECKMATE", when (user) {
            null -> null
            fen.substringAfter(' ').take(1) -> "LOSS"
            else -> "WIN"
        })
        legal.isEmpty() -> GameEnd("STALEMATE", "DRAW")
        board.deadMaterial() -> GameEnd("INSUFFICIENT_MATERIAL", "DRAW")
        board.halfMoveCounter >= MAX_REVERSIBLE_PLIES -> GameEnd("SEVENTY_FIVE_MOVES", "DRAW")
        board.history.size >= 17 && board.isRepetition(5) -> GameEnd("REPETITION", "DRAW")
        else -> null
    }

    fun after(uci: String): String? {
        val move = legal[uci] ?: return null
        if (!board.doMove(move)) return null
        return try { board.fen } finally { board.undoMove() }
    }

    /** Independent board for a possible reply. Preserve the verified suffix
     * so a repeat after the opponent's prediction is visible to both checks. */
    fun project(uci: String): CheckedPosition? {
        val move = legal[uci] ?: return null
        val next = board.clone()
        if (!next.doMove(move)) return null
        val forecast = CheckedPosition(next.fen, next)
        val previous = line
        if (next.halfMoveCounter > 0 && (previous?.moves?.size ?: 0) < MAX_REVERSIBLE_PLIES) {
            forecast.line = PlayedLine(previous?.root ?: fen, previous?.moves.orEmpty() + uci, forecast.fen)
        }
        return forecast
    }

    fun accepts(result: BestMove): Boolean =
        result.uci in legal && (result.positionFen == null || PonderSession.samePosition(result.positionFen, fen))
}

internal fun validSearch(
    fen: String, movetimeMs: Long, depth: Int, moves: List<String>, prediction: String?,
): Boolean {
    if (depth !in 0..128 || movetimeMs !in 0L..180_000L || depth == 0 && movetimeMs == 0L) return false
    val board = PositionRules.load(fen) ?: return false
    if (prediction == null && moves.isEmpty()) return true
    val legal = board.legalMoves().mapTo(HashSet()) { it.toString() }
    if (prediction != null) return prediction in legal && moves.isEmpty()
    return moves.size <= legal.size && moves.all { legal.remove(it) }
}

/** Two knights, or a minor on each side, can still allow mate. */
internal fun Board.deadMaterial(): Boolean {
    val nonKings = bitboard xor getBitboard(Piece.WHITE_KING) xor getBitboard(Piece.BLACK_KING)
    val bishops = getBitboard(Piece.WHITE_BISHOP) or getBitboard(Piece.BLACK_BISHOP)
    if (nonKings == bishops) {
        return bishops and Bitboard.lightSquares == 0L || bishops and Bitboard.darkSquares == 0L
    }
    val knights = getBitboard(Piece.WHITE_KNIGHT) or getBitboard(Piece.BLACK_KNIGHT)
    return nonKings == knights && knights.countOneBits() == 1
}

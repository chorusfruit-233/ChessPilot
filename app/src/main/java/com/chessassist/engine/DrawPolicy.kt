package com.chessassist.engine

import com.github.bhlangonijr.chesslib.Bitboard
import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.Piece
import com.github.bhlangonijr.chesslib.move.Move
import io.github.a1175815821.chesspilot.MatchClocks

/** One decision for normal analysis and prepared replies. UCI scores are from the mover's side. */
internal object DrawPolicy {
    fun choose(
        fen: String, moves: List<String>, user: String?, clocks: MatchClocks?, best: BestMove,
        now: () -> Long, recentFens: List<String> = emptyList(), position: CheckedPosition? = null,
        search: (List<String>, Long) -> BestMove?,
    ): BestMove {
        val turn = fen.substringAfter(' ').substringBefore(' ')
        if (user == null || user != turn || best.uci == "(none)" || best.isMate) return best
        fun competitive(move: BestMove) =
            (ChessMath.userWinRate01(move.scoreCp, turn, user) ?: 0.0) >= ChessMath.EVEN_MIN
        if (!competitive(best)) return best

        // No clock pair in untimed games. In PvP include thinking time since the
        // snapshot, and never assume a lead on an unknown clock or a reconnect.
        fun lead(): Long {
            if (clocks == null) return Long.MAX_VALUE
            val elapsed = now() - clocks.sampledAtMs
            if (clocks.sampledAtMs < 0 || elapsed < 0 || clocks.whiteMs <= 0 || clocks.blackMs <= 0) return 0
            val diff = clocks.whiteMs - clocks.blackMs
            return (if (user == "w") diff else -diff) - elapsed
        }
        if (lead() <= 0) return best
        val alternatives = try {
            val current = position?.takeIf { it.fen == fen } ?: run {
                val checked = CheckedPosition(fen, PositionRules.load(fen) ?: return best)
                GameHistory().record(checked, moves, recentFens)
                checked
            }
            val board = current.board
            val legal = current.legal.values
            val selected = current.legal[best.uci] ?: return best
            if (legal.size < 2 || !board.drawRisk(selected)) return best
            legal.filter { it != selected && !board.drawRisk(it) }.map { it.toString() }
        } catch (_: RuntimeException) {
            // Incomplete or malformed board metadata must not break the engine loop.
            return best
        }
        if (alternatives.isEmpty()) return best
        val budget = minOf(600L, lead() / 2)
        if (budget < 50) return best
        val alternative = search(alternatives, budget) ?: return best
        // Older PC servers may ignore searchMoves. Never publish an unverified
        // reply, trade a draw for a losing line, or spend a lead we no longer have.
        if (alternative.uci !in alternatives || !competitive(alternative) || lead() <= 0) return best
        return alternative
    }

    private fun Board.drawRisk(move: Move): Boolean {
        check(doMove(move))
        try {
            val replies = legalMoves()
            if (replies.isEmpty()) return !isKingAttacked // Checkmate overrides the move counter.
            if (halfMoveCounter >= 100 || deadMaterial() || isRepetition(2)) return true
            // Avoid allowing the opponent an immediate threefold or fifty-move claim.
            if (halfMoveCounter < 99 && (halfMoveCounter < 7 || history.size < 8)) return false
            return replies.any { reply ->
                check(doMove(reply))
                try { halfMoveCounter >= 100 || isRepetition() } finally { undoMove() }
            }
        } finally {
            undoMove()
        }
    }

    /** Two knights, or a minor on each side, can still allow mate. */
    private fun Board.deadMaterial(): Boolean {
        val nonKings = bitboard xor getBitboard(Piece.WHITE_KING) xor getBitboard(Piece.BLACK_KING)
        val bishops = getBitboard(Piece.WHITE_BISHOP) or getBitboard(Piece.BLACK_BISHOP)
        if (nonKings == bishops) {
            return bishops and Bitboard.lightSquares == 0L || bishops and Bitboard.darkSquares == 0L
        }
        val knights = getBitboard(Piece.WHITE_KNIGHT) or getBitboard(Piece.BLACK_KNIGHT)
        return nonKings == knights && knights.countOneBits() == 1
    }
}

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
        now: () -> Long, recentFens: List<String> = emptyList(), search: (List<String>, Long) -> BestMove?,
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
            val board = position(fen, moves, recentFens)
            val legal = board.legalMoves()
            val selected = legal.find { it.toString() == best.uci } ?: return best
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

    private fun position(fen: String, moves: List<String>, recentFens: List<String>): Board {
        val board = Board().apply { loadFromFen(fen) }
        // A FEN sometimes arrives before the corresponding move list. Only
        // attach repetition history if every move is legal and reaches this board.
        if (board.halfMoveCounter < 3) return board
        if (moves.isNotEmpty()) {
            val replay = Board()
            val valid = moves.all { uci ->
                val move = replay.legalMoves().find { it.toString() == uci } ?: return@all false
                replay.doMove(move)
            }
            if (valid && PonderSession.samePosition(replay.fen, fen)) return replay
        }

        // Custom starts and FEN-only lessons: use only consecutive positions
        // from this game, stopping on a missing ply, reset or board rewind.
        if (recentFens.size >= 3) {
            val prior = Board()
            val ply = board.moveCounter * 2 + board.sideToMove.ordinal
            for (previous in recentFens.asReversed().take(board.halfMoveCounter)) {
                prior.loadFromFen(previous)
                val distance = board.history.size
                if (prior.halfMoveCounter != board.halfMoveCounter - distance ||
                    prior.moveCounter * 2 + prior.sideToMove.ordinal != ply - distance
                ) break
                board.history.addFirst(prior.zobristKey)
            }
        }
        return board
    }

    private fun Board.drawRisk(move: Move): Boolean {
        check(doMove(move))
        try {
            val replies = legalMoves()
            if (replies.isEmpty()) return !isKingAttacked // Checkmate overrides the move counter.
            if (halfMoveCounter >= 100 || deadMaterial() || isRepetition(2)) return true
            // Avoid allowing an immediate third occurrence on the opponent's turn.
            if (halfMoveCounter < 7 || history.size < 8) return false
            return replies.any { reply ->
                check(doMove(reply))
                try { isRepetition() } finally { undoMove() }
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

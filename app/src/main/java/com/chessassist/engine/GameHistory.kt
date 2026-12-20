package com.chessassist.engine

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.Move

/** A verified reversible suffix ending at [fen]. Pawn moves and captures make
 * everything before the new root irrelevant to threefold repetition. */
internal data class PlayedLine(val root: String, val moves: List<String>, val fen: String) {
    fun uci(prediction: String?): String = buildString {
        append("position fen ").append(root).append(" moves ").append(moves.joinToString(" "))
        if (prediction != null) append(' ').append(prediction)
    }
}

/**
 * Worker-confined. Most updates only need to verify a single move. Rebuild on
 * cold start or a correction, with a separate path for FEN-only lessons.
 * The same verified history feeds Stockfish and the draw policy.
 */
internal class GameHistory {
    private var last: CheckedPosition? = null
    private var lastMoves: List<String> = emptyList()

    fun record(position: CheckedPosition, moves: List<String>, recent: List<String>): PlayedLine? {
        val previous = last
        if (previous === position && lastMoves == moves) return position.line
        val board = position.board
        val needed = minOf(board.halfMoveCounter, MAX_REVERSIBLE_PLIES)
        val known = previous?.line?.moves?.size ?: 0
        // A lesson can start mid-game. If a longer suffix cannot be supplied by
        // either input, prove just the new ply even without a complete prefix.
        val incremental = known == needed - 1 ||
            (known < needed && moves.size < needed && recent.size <= known + 1)
        val result = when {
            needed <= 0 -> null
            incremental && previous != null && previous !== position && recent.lastOrNull() == previous.fen ->
                extend(previous, position, moves.lastOrNull()) ?: reconstruct(position, moves, recent, needed)
            else -> reconstruct(position, moves, recent, needed)
        }
        // A late metadata update may carry a more complete history for the same FEN.
        if (result != null) {
            board.history.clear()
            board.history.addAll(result.keys)
            position.line = result.line
        }
        last = position
        lastMoves = moves.toList()
        return position.line
    }

    private fun extend(
        previous: CheckedPosition, current: CheckedPosition, hint: String?,
    ): Trace? {
        val move = transition(previous.board, current.board, hint, previous.legal) ?: return null
        val root = previous.line?.root ?: previous.fen
        val sequence = previous.line?.moves.orEmpty() + move
        return Trace(PlayedLine(root, sequence, current.fen), previous.board.history + current.board.zobristKey)
    }

    private fun reconstruct(
        position: CheckedPosition, moves: List<String>, recent: List<String>, needed: Int,
    ): Trace? {
        // A replay from the standard opening must reach the current move number.
        if (moves.size in needed..MAX_REPLAY && moves.size + 2 == ply(position.board)) {
            val replay = Board()
            var root = replay.fen
            val first = moves.size - needed
            val valid = moves.withIndex().all { (index, uci) ->
                if (index == first) root = replay.fen
                val move = replay.legalMoves().firstOrNull { it.toString() == uci } ?: return@all false
                replay.doMove(move)
            }
            if (valid && same(replay, position.board)) {
                return Trace(PlayedLine(root, moves.takeLast(needed), position.fen), replay.history.takeLast(needed + 1))
            }
        }
        // Counters alone do not prove that two snapshots came from one game.
        // Prove each transition and stop at the first gap or divergent board.
        var next = position.board
        val reversed = ArrayList<String>()
        val keys = ArrayList<Long>()
        keys.add(next.zobristKey)
        var root = position.fen
        for (fen in recent.asReversed()) {
            if (reversed.size == needed) break
            val prior = PositionRules.load(fen) ?: break
            val uci = transition(prior, next, moves.getOrNull(moves.lastIndex - reversed.size)) ?: break
            reversed.add(uci)
            keys.add(prior.zobristKey)
            root = fen
            next = prior
        }
        if (reversed.isEmpty()) return null
        return Trace(PlayedLine(root, reversed.reversed(), position.fen), keys.reversed())
    }

    private fun transition(
        from: Board, to: Board, hint: String?, cached: Map<String, Move>? = null,
    ): String? {
        if (from.halfMoveCounter + 1 != to.halfMoveCounter || from.sideToMove == to.sideToMove ||
            ply(from) + 1 != ply(to)) return null
        val legal = cached?.values ?: from.legalMoves()
        val suggested = when {
            hint == null -> null
            cached != null -> cached[hint]
            else -> legal.find { it.toString() == hint }
        }
        if (suggested != null && reaches(from, suggested, to)) return suggested.toString()
        // Only a reversible move is possible, so the source square has become
        // empty and the destination has become occupied. This also handles castling.
        return legal.firstOrNull {
            it !== suggested && it.from.bitboard and to.bitboard == 0L &&
                it.to.bitboard and to.getBitboard(from.sideToMove) != 0L && reaches(from, it, to)
        }?.toString()
    }

    private fun reaches(board: Board, move: Move, target: Board): Boolean {
        if (!board.doMove(move)) return false
        return try { same(board, target) } finally { board.undoMove() }
    }

    private fun same(a: Board, b: Board): Boolean =
        a.zobristKey == b.zobristKey && PonderSession.samePosition(a.fen, b.fen)

    private fun ply(board: Board) = board.moveCounter * 2 + board.sideToMove.ordinal

    private data class Trace(val line: PlayedLine, val keys: List<Long>)

    private companion object {
        const val MAX_REPLAY = 1024
    }
}

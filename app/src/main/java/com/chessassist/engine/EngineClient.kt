package com.chessassist.engine

import java.util.concurrent.atomic.AtomicBoolean

/** One search at a time per stream. Stop and cancellation may arrive on any thread. */
internal interface EngineClient {
    fun start()
    fun stop()
    fun isRunning(): Boolean

    /** Depth takes precedence over time. An empty searchMoves allows every legal move. */
    fun analyse(
        fen: String, movetimeMs: Long, depth: Int = 0, searchMoves: List<String> = emptyList(),
        cancelled: AtomicBoolean = AtomicBoolean(), history: PlayedLine? = null,
    ): BestMove?

    fun ponder(
        fen: String, ponderMove: String, movetimeMs: Long, depth: Int,
        stopFlag: AtomicBoolean, history: PlayedLine? = null, onUpdate: (BestMove) -> Unit,
    ): BestMove?

    /** Wake a blocked reader after its cancellation flag changes. Must never block on I/O. */
    fun wakeReader() {}
    fun stopPonder()

    val loadedNnue: String?
    val lastThreads: Int
    val lastHashMb: Int
    val lastBerserk: Boolean
}

data class BestMove(
    val uci: String, val ponder: String?, val scoreCp: Int?, val depth: Int = 0,
    val isMate: Boolean = false,
    val positionFen: String? = null,
)

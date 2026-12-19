package com.chessassist.engine

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * A game uses one Stockfish process and one transposition table. A search owns
 * the UCI stream until its bestmove, even on cancellation. If the stream cannot
 * be drained, discard the process before allowing another search.
 */
internal class StockfishClient(
    private val binary: File,
    private val resources: () -> LocalResources,
    private val timeoutMs: Long = 15_000L,
    private val startupMs: Long = timeoutMs,
) : EngineClient {
    constructor(context: Context) : this(
        File(context.applicationInfo.nativeLibraryDir, "libstockfish.so"),
        { LocalResources.read(context) },
        // Loading and decoding the embedded NNUE can be heavily preempted
        // during cold boot. This allowance never applies to a search.
        startupMs = 45_000L,
    )

    private val owner = Any()
    private val current = AtomicReference<UciProcess?>()
    private val activePonder = AtomicReference<AtomicBoolean?>()
    @Volatile private var retired = false
    private var nextSampleNs = 0L
    private var memoryLimited = false

    @Volatile override var loadedNnue: String? = null
        private set
    @Volatile var cpuVariant: String? = null
        private set
    @Volatile var resourceLimit: String? = null
        private set
    @Volatile override var lastThreads = 0
        private set
    @Volatile override var lastHashMb = 0
        private set
    @Volatile override var lastBerserk = false
        private set

    override fun isRunning() = current.get()?.alive == true

    override fun start() = synchronized(owner) {
        check(!retired && !isRunning()) { "Stockfish is retired or already running" }
        val process = UciProcess(binary)
        current.set(process)
        try {
            // stop() can run while ProcessBuilder is returning.
            check(!retired) { "Stockfish was stopped during startup" }
            cpuVariant = null
            process.send("uci")
            await(process, "uciok", startupMs)
            configure(process, first = true)
            loadedNnue = "(embedded nn-1a298aa575a0.nnue)"
        } catch (failure: Throwable) {
            discard(process)
            throw failure
        }
    }

    private fun await(process: UciProcess, target: String, budgetMs: Long = timeoutMs) {
        val deadline = deadline(budgetMs)
        while (true) {
            val line = process.next(deadline)
            if (line == target) return
            if (line.startsWith(CPU_PREFIX)) cpuVariant = line.removePrefix(CPU_PREFIX).trim()
        }
    }

    private fun configure(process: UciProcess, first: Boolean) {
        if (!first && System.nanoTime() - nextSampleNs < 0) return
        nextSampleNs = deadline(5_000)
        val settings = resources()
        if (first) {
            lastHashMb = settings.hashMb
            lastBerserk = settings.berserk
            memoryLimited = settings.memoryLimited
        }
        resourceLimit = settings.threadLimit ?: if (memoryLimited) "低内存" else null
        if (!first && lastThreads == settings.threads) return
        lastThreads = settings.threads
        val threads = "setoption name Threads value $lastThreads"
        if (first) {
            // MultiPV defaults to 1. Set Threads before allocating the final TT.
            process.send(threads, "setoption name Hash value $lastHashMb", "isready")
        } else {
            process.send(threads, "isready")
        }
        await(process, "readyok")
    }

    override fun analyse(
        fen: String, movetimeMs: Long, depth: Int, searchMoves: List<String>, cancelled: AtomicBoolean,
        history: PlayedLine?,
    ) = search(fen, movetimeMs, depth, searchMoves, null, cancelled, history, null)

    override fun ponder(
        fen: String, ponderMove: String, movetimeMs: Long, depth: Int,
        stopFlag: AtomicBoolean, history: PlayedLine?, onUpdate: (BestMove) -> Unit,
    ) = search(fen, movetimeMs, depth, emptyList(), ponderMove, stopFlag, history, onUpdate)

    private fun search(
        fen: String, movetimeMs: Long, depth: Int, moves: List<String>, prediction: String?,
        cancelled: AtomicBoolean, history: PlayedLine?, onUpdate: ((BestMove) -> Unit)?,
    ): BestMove? = synchronized(owner) {
        val process = current.get() ?: return null
        if (cancelled.get() || !process.alive || !validSearch(fen, movetimeMs, depth, moves, prediction)) return null
        if (prediction != null) activePonder.set(cancelled)
        try {
            configure(process, first = false)
            if (cancelled.get()) return null
            val go = if (depth > 0) "go depth $depth" else "go movetime $movetimeMs"
            val position = history?.takeIf { it.fen == fen }?.uci(prediction)
                ?: if (prediction == null) "position fen $fen" else "position fen $fen moves $prediction"
            if (prediction != null) {
                // Ask Stockfish for the exact target, including usable en-passant rights.
                process.send(position, "d", go)
            } else {
                val command = if (moves.isEmpty()) go else "$go searchmoves ${moves.joinToString(" ")}"
                process.send(position, command)
            }
            val budget = if (depth > 0) PonderSession.SEARCH_TIMEOUT_MS else movetimeMs + timeoutMs
            consume(process, fen, budget, cancelled, onUpdate)
        } catch (failure: Throwable) {
            discard(process)
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            if (failure !is Exception) throw failure
            null
        } finally {
            if (prediction != null) activePonder.compareAndSet(cancelled, null)
        }
    }

    private fun consume(
        process: UciProcess, fen: String, budgetMs: Long, cancelled: AtomicBoolean,
        onUpdate: ((BestMove) -> Unit)?,
    ): BestMove? {
        var end = deadline(budgetMs)
        var stopping = false
        var target: String? = if (onUpdate == null) fen else null
        var exact: BestMove? = null
        var mate = false
        while (true) {
            if (!stopping && cancelled.get()) {
                process.send("stop")
                stopping = true
                end = deadline(minOf(timeoutMs, 800L))
            }
            val line = process.next(end)
            if (line.startsWith("bestmove ")) {
                if (stopping || cancelled.get() || target == null) return null
                val words = line.split(' ')
                val move = words[1]
                if (move == "(none)" || move == "0000") {
                    return BestMove("(none)", null, 0, isMate = mate, positionFen = target)
                }
                if (!PositionRules.isMove(move)) return null
                val next = if (words.getOrNull(2) == "ponder")
                    words.getOrNull(3)?.takeIf(PositionRules::isMove) else null
                // Only pair a final move with its own completed, exact score.
                val info = exact?.takeIf { it.uci == move }
                return BestMove(move, next, info?.scoreCp, info?.depth ?: 0, info?.isMate == true, target, info?.stats)
            }
            if (stopping) continue
            if (line.startsWith("Fen: ")) target = line.substring(5).trim()
            if (line.startsWith("info depth 0 ")) mate = " score mate 0" in line
            val pv = PonderInfo.parse(line, target) ?: continue
            exact = pv
            if (!cancelled.get()) onUpdate?.invoke(pv)
        }
    }

    override fun wakeReader() {
        current.get()?.wakeReader()
    }

    override fun stopPonder() {
        activePonder.get()?.set(true)
        wakeReader()
    }

    /** Never wait for the search lock. Closing the process wakes the reader. */
    override fun stop() {
        retired = true
        current.getAndSet(null)?.close()
    }

    private fun discard(process: UciProcess) {
        current.compareAndSet(process, null)
        process.close()
    }

    private fun deadline(ms: Long) = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)

    private companion object {
        const val CPU_PREFIX = "info string ChessPilot CPU "
    }
}

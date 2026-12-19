package com.chessassist.engine

import com.chessassist.PonderLimits
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One prediction and its completed search iterations, isolated from later rounds. */
internal class PonderSession(
    val fen: String,
    val prediction: String,
    history: List<String>,
    val limits: PonderLimits = PonderLimits(),
    private val startedAtNanos: Long = System.nanoTime(),
    val engine: EngineClient? = null,
    private val expectedFen: String? = null,
) {
    @Volatile private var history = history.toList()
    val stopFlag = AtomicBoolean(false)
    @Volatile private var cancelled = false
    @Volatile var thread: Thread? = null
    @Volatile var result: BestMove? = null
        private set
    private var completed: BestMove? = null
    private var checkedContinuation = false
    @Volatile var continuation: BestMove? = null
        private set

    /** Only spend the existing draw-check budget once, after the full
     * prediction budget has been met and while it is still their turn. */
    @Synchronized fun beginContinuation(): BestMove? {
        if (checkedContinuation || stopFlag.get()) return null
        val best = readyResult() ?: return null
        checkedContinuation = true
        return best
    }

    @Synchronized fun rememberContinuation(alternative: BestMove) {
        if (!stopFlag.get()) continuation = alternative
    }

    /** Only the reader owns the stream. Wake the board worker on a new
     * principal variation (rate-limited) and always on reader completion,
     * including EOF, cancellation and errors. */
    fun start(changes: WorkerSignal, search: ((BestMove) -> Unit) -> BestMove?): Thread {
        check(thread == null)
        val task = Thread({
            var previous: Long? = null
            try {
                val best = search { iteration ->
                    update(iteration)
                    val now = System.nanoTime()
                    val last = previous
                    if (!stopFlag.get() && (last == null || now - last >= PROGRESS_NS)) {
                        previous = now
                        changes.signal()
                    }
                }
                if (best != null) complete(best)
            } finally {
                thread = null
                changes.signal()
            }
        }, "ponder").apply { isDaemon = true }
        thread = task
        task.start()
        return task
    }

    @Synchronized fun update(best: BestMove) {
        if (!stopFlag.get()) result = best
    }

    @Synchronized fun complete(best: BestMove) {
        if (stopFlag.get()) return
        completed = best
        result = best
    }

    /** A streamed PV is for display. Handoff requires the final engine reply. */
    @Synchronized fun readyResult(now: Long = System.nanoTime()): BestMove? {
        val best = completed ?: return null
        if (cancelled || thread?.isAlive == true) return null
        if (best.uci == "(none)") return best
        return best.takeIf {
            if (limits.depth > 0) it.depth >= limits.depth else elapsedMs(now) >= limits.movetimeMs
        }
    }

    @Synchronized fun isWaiting(now: Long = System.nanoTime()): Boolean {
        if (stopFlag.get()) return false
        val elapsed = elapsedMs(now)
        val deadline = if (limits.depth > 0) SEARCH_TIMEOUT_MS else limits.movetimeMs + RESULT_GRACE_MS
        if (thread?.isAlive == true) return elapsed < deadline
        return completed?.uci?.let { it != "(none)" } == true &&
            limits.depth == 0 && elapsed < limits.movetimeMs
    }

    /** Progress is signalled by the reader. A single deadline covers a hung
     * reader or an early final result that still has time left on its gate. */
    @Synchronized fun nextUpdateMs(now: Long = System.nanoTime()): Long? {
        if (stopFlag.get()) return null
        val elapsed = elapsedMs(now)
        if (thread?.isAlive == true) {
            val deadline = if (limits.depth > 0) SEARCH_TIMEOUT_MS else limits.movetimeMs + RESULT_GRACE_MS
            return (deadline - elapsed).coerceAtLeast(1L)
        }
        return (limits.movetimeMs - elapsed).takeIf {
            it > 0 && limits.depth == 0 && completed != null && completed?.uci != "(none)"
        }
    }

    private fun elapsedMs(now: Long) = TimeUnit.NANOSECONDS.toMillis(now - startedAtNanos)

    @Synchronized fun cancel() {
        cancelled = true
        stopFlag.set(true)
        completed = null
        continuation = null
        result = null
    }

    /** Freeze completed work while stopping its reader, without discarding the cache. */
    @Synchronized fun stopSearch() { stopFlag.set(true) }

    /** The full game state may complete the source FEN's history after we started. */
    @Synchronized fun updateSourceHistory(fen: String, moves: List<String>) {
        if (!cancelled && this.fen == fen && moves.size > history.size &&
            history.indices.all { moves[it].equals(history[it], ignoreCase = true) }) {
            history = moves.toList()
            checkedContinuation = false
            continuation = null
        }
    }

    fun canKeep(fen: String, prediction: String, limits: PonderLimits = this.limits): Boolean =
        !cancelled && this.fen == fen && this.prediction == prediction && this.limits == limits

    @Synchronized fun matches(fen: String, moves: List<String>): Boolean {
        if (cancelled) return false
        val target = result?.positionFen ?: expectedFen
        if (expectedFen != null && !samePosition(expectedFen, fen)) return false
        val targetMatches = target != null && samePosition(target, fen)
        if (target != null && !targetMatches) return false
        // When a lesson omits move history, the engine's exact target position
        // can still confirm the hit. Otherwise require exactly one new move.
        if (moves.isEmpty() && targetMatches) return true
        // A raw FEN update can arrive before the opponent's move is appended.
        // Only accept unchanged source history when the engine's complete target
        // FEN independently confirms the prediction. Conflicting histories still fail.
        if (targetMatches && moves.size == history.size &&
            history.indices.all { moves[it].equals(history[it], ignoreCase = true) }) return true
        if (moves.size != history.size + 1 ||
            history.indices.any { !moves[it].equals(history[it], ignoreCase = true) } ||
            !moves.last().equals(prediction, ignoreCase = true)) return false
        return true
    }

    companion object {
        const val SEARCH_TIMEOUT_MS = 180_000L
        private const val PROGRESS_NS = 150_000_000L
        private const val RESULT_GRACE_MS = 10_000L

        /** FEN writers disagree on whether to include a double-push target.
         * Stockfish drops it if every capturing pawn is pinned, too. Only that
         * field may differ and no legal capture can be lost in normalization. */
        internal fun samePosition(a: String, b: String): Boolean {
            if (a == b) return a.count { it == ' ' } == 5 && a.count { it == '/' } == 7
            val left = a.split(' ')
            val right = b.split(' ')
            if (left.size != 6 || right.size != 6 ||
                left.indices.any { it != 3 && left[it] != right[it] }) return false
            val withTarget = when {
                left[3] == "-" -> b
                right[3] == "-" -> a
                else -> return false
            }
            val board = PositionRules.load(withTarget) ?: return false
            return board.enPassantTarget == com.github.bhlangonijr.chesslib.Square.NONE
        }
    }
}

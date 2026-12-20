package io.github.a1175815821.chesspilot

/**
 * Publishes snapshots/commands between the hook process and the companion app.
 *
 * Transport v2 is loopback TCP ([BridgeClient]/`BridgeServer`): Duolingo cannot resolve
 * our ContentProvider authority on Android 11+ (package visibility — the old
 * `Unknown authority com.chessassist.bridge` failure), so the provider path is dead.
 * This object keeps the shared command state (latest bestmove + staleness) that
 * [ArrowPainter] relies on; the actual I/O lives in [BridgeClient].
 */
object BridgePublisher {

    /** Immutable command triples: one @Volatile reference swap — no torn reads.
     * The old three independent volatiles let the reader thread (CommandLoop)
     * interleave with the main thread (ArrowPainter) into "old move + new fen",
     * painting a stale arrow onto a fresh board. */
    data class BestCmd(val uci: String?, val fen: String?, val at: Long)

    /**
     * Companion's predicted enemy reply (red arrow). Strictly display-only:
     * never feeds autoplay freshness, staleness gates, or the (fen,move) best
     * path. Repainted on renders while it matches the analysed FEN, cleared by
     * any bestmove draw (draw path resets arrows first) or "clearponder".
     */
    data class PonderCmd(val uci: String?, val fen: String?, val at: Long)

    @Volatile var bestCmd = BestCmd(null, null, 0)
        private set
    @Volatile var ponderCmd = PonderCmd(null, null, 0)
        private set

    /** Tearing-free granular accessors — existing readers keep their API. */
    val lastBestMove: String? get() = bestCmd.uci
    val lastBestMoveFen: String? get() = bestCmd.fen
    val lastBestMoveAt: Long get() = bestCmd.at
    val lastPonderMove: String? get() = ponderCmd.uci
    val lastPonderFen: String? get() = ponderCmd.fen
    val lastPonderAt: Long get() = ponderCmd.at

    /** Writer entries — called from the socket reader thread (CommandLoop). */
    fun publishBest(uci: String, fen: String) {
        bestCmd = BestCmd(uci, fen, monotonicMs())
    }

    fun publishPonder(uci: String, fen: String) {
        ponderCmd = PonderCmd(uci, fen, monotonicMs())
    }

    fun clearPonder() {
        ponderCmd = PonderCmd(null, null, 0)
    }
    /**
     * Prediction paint confirmation (self-healing repaint model): the one-shot
     * needDraw gate used to be consumed on command arrival, so an arrow wiped
     * by a board transition (or lost to a bridge drop) never came back while
     * the overlay text ("预测xxxx") sat there claiming otherwise. Now a render
     * repaints the pending prediction until a paint CONFIRMS (or the pair is
     * superseded/cleared/expired) — throttled, so no invoke storms.
     */
    @Volatile var ponderConfirmedFen: String? = null
    @Volatile var ponderConfirmedMove: String? = null
    @Volatile var lastPonderAttemptAt: Long = 0
    /**
     * Best-arrow paint confirmation (same self-healing model as the prediction:
     * renders repaint the pending bestmove until a paint CONFIRMS, throttled).
     */
    @Volatile var bestConfirmedFen: String? = null
    @Volatile var bestConfirmedMove: String? = null
    @Volatile var lastBestAttemptAt: Long = 0
    @Volatile var lastAnalyzedFen: String? = null

    /** Drop recommendations and force a snapshot on a game transition. */
    @Synchronized
    fun resetPosition() {
        lastAnalyzedFen = null
        lastPublishKey = null
        boardChangedAt = null
        bestCmd = BestCmd(null, null, 0)
        ponderCmd = PonderCmd(null, null, 0)
        ponderConfirmedFen = null
        ponderConfirmedMove = null
        lastPonderAttemptAt = 0
        bestConfirmedFen = null
        bestConfirmedMove = null
        lastBestAttemptAt = 0
    }

    // Trigger accounting for stuck-game diagnosis (see StateBridge call sites).
    // A stuck episode with triggers flowing (all dup-suppressed) means Duolingo is
    // alive but emitting no NEW position (lesson gating on real input?) — versus
    // zero triggers, which means the game side itself went quiet.
    @Volatile private var trigCtor = 0L
    @Volatile private var trigRender = 0L
    @Volatile private var trigFen = 0L
    @Volatile private var trigFallback = 0L
    @Volatile private var pubSent = 0L
    @Volatile private var pubDup = 0L
    @Volatile private var lastHbAt = 0L

    /** Duplicate getters and unchanged renders are not board transitions.
     * Measure the existing animation guard only from a real position change. */
    @Volatile private var boardChangedAt: Long? = null
    internal fun monotonicMs() = System.nanoTime() / 1_000_000L

    internal fun remainingPaintDelay(nowMs: Long = monotonicMs()): Long {
        val changed = boardChangedAt ?: return 0
        return (250L - (nowMs - changed)).coerceIn(0L, 250L)
    }

    fun noteTrigger(src: String) {
        when (src) {
            "ctor" -> trigCtor++
            "render" -> trigRender++
            "fen" -> trigFen++
            "fb" -> trigFallback++
        }
        val now = monotonicMs()
        if (now - lastHbAt > 10_000) {
            lastHbAt = now
            MainHook.log(
                "hb: pub=$pubSent dup=$pubDup ctor=$trigCtor render=$trigRender " +
                    "fen=$trigFen fb=$trigFallback fen=${lastAnalyzedFen?.take(24)}…"
            )
        }
    }

    // lastAnalyzedFen stays FEN-only: ArrowPainter's staleness gate and autoplay
    // freshness compare against move FENs, so this must never become a composite.
    // Metadata corrections, including delayed move history, travel in this key.
    private data class PublishKey(
        val fen: String?, val turn: String?, val user: String?, val moves: List<String>,
        val gameId: String?, val end: GameEnd?, val timers: PvpTimers?, val rendered: Boolean,
    )
    @Volatile private var lastPublishKey: PublishKey? = null

    @Synchronized
    fun publishSnapshot(
        fen: String?, userColor: String?, turnColor: String?, moves: List<String>,
        gameId: String? = null, end: GameEnd? = null, timers: PvpTimers? = null, rendered: Boolean = false,
    ) {
        // FEN construction precedes the game-state constructor. The first FEN
        // therefore often carries the previous history; the completed state must
        // republish its corrected moves even when FEN and both colors are equal.
        // Keep an immutable history copy so later list mutation cannot change the key.
        // (Companion restarts are covered by BridgeClient's reconnect flush.)
        val key = PublishKey(fen, turnColor, userColor, moves, gameId, end, timers, rendered)
        val previous = lastPublishKey
        if (key == previous) {
            pubDup++
            return
        }
        if (previous == null || previous.fen != fen || previous.gameId != gameId || previous.user != userColor) {
            boardChangedAt = monotonicMs()
        }
        lastPublishKey = key.copy(moves = moves.toList())
        lastAnalyzedFen = fen
        try {
            BridgeClient.sendPosition(fen, userColor, turnColor, moves, gameId, end, timers?.read(), rendered)
            pubSent++
            if (previous == null || previous.fen != fen || previous.end != end) {
                MainHook.log("published: ply=${moves.size} turn=$turnColor user=$userColor rendered=$rendered")
            }
        } catch (t: Throwable) {
            MainHook.log("publish failed: $t")
        }
    }

    fun markArrowDrawn(uci: String) {
        try {
            BridgeClient.sendAck(uci)
        } catch (_: Throwable) {
        }
    }
}

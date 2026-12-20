package com.chessassist.engine

import android.content.Context
import android.util.Log
import com.chessassist.BridgeServer
import com.chessassist.BridgeSettings
import com.chessassist.OverlayManager
import io.github.a1175815821.chesspilot.GameEnd
import io.github.a1175815821.chesspilot.MatchClocks
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The real-time loop:
 *
 *   hook publishes position ──► [onPosition] ──► dedupe ──► Stockfish analyse
 *        ▲                                                        │
 *        │                                                        ▼
 *   hook draws/autoplays ◄── BridgeServer pushes bestmove ──► draw + optional autoplay
 *
 * Transport is loopback TCP (BridgeServer/BridgeClient): Duolingo cannot resolve our
 * ContentProvider authority on Android 11+ (package visibility), so the provider is
 * diagnostics-only.
 *
 * Reliability rules implemented here:
 *  - The worker sleeps until a board event, setting change or search deadline.
 *    The opponent's turn can run a bounded prediction if enabled.
 *  - A single analysis slot; a newer position cancels interest in the older one.
 *  - Engine crashes are contained: restart with backoff, request the hook to re-send.
 *  - Arrow + autoplay only ever target the FEN they were computed for (staleness guard).
 */
object EngineLoop {

    private const val TAG = "EngineLoop"
    private const val INVALID_POSITION = "收到不完整或不合法的局面，等待棋盘更新"
    private const val MAX_RESTARTS = 5
    private const val MAX_EVENTS = 30

    const val STATE_STOPPED = "stopped"
    const val STATE_STARTING = "starting"
    const val STATE_RUNNING = "running"
    const val STATE_FAILED = "failed"

    private val running = AtomicBoolean(false)
    val serviceRunning: Boolean get() = running.get()
    private val changes = WorkerSignal()

    internal fun onPonderSettingsChanged() {
        synchronized(pendingLock) { analysis?.takeIf { it.speculative }?.cancel() }
        changes.signal()
    }
    @Volatile private var client: EngineClient? = null
    // Incremented even if the engine is still in its startup handshake.
    private var clientRevision = 0L
    private var appContext: Context? = null
    private var worker: Thread? = null

    /**
     * Lifecycle generation (B4): start()/stop() run on the main thread, but an old
     * worker stuck in blocking I/O (readLine is not interruptible) can outlive
     * stop(). Without this, a quick stop→start lets the stale worker observe
     * running==true again and continue as a DUPLICATE loop — second engine process,
     * duplicate bestmove pushes, battery drain. Every loop/checkpoint verifies it
     * still owns the current generation.
     */
    @Volatile private var workerGen = 0L

    // Last observed position for diagnostics. The immutable pending snapshot drives play.
    @Volatile var currentFen: String? = null
        private set

    /** Engine lifecycle for the status screen: stopped|starting|running|failed. */
    @Volatile var engineState: String = STATE_STOPPED
        private set

    @Volatile var lastError: String? = null
        private set

    @Volatile var lastBestMove: String? = null
        private set
    @Volatile var lastBestMoveAt: Long = 0
        private set
    @Volatile var lastScoreCp: Int? = null
        private set
    @Volatile var lastScoreStm: String? = null
        private set
    @Volatile var lastScoreUser: String? = null
        private set

    /** Final search depth of the last analysis (0 = unknown): engine-health readout. */
    @Volatile var lastDepth: Int = 0
        private set
    private var lastStats: SearchStats? = null
    private var lastResponseMs = 0L

    /** Last time the hook published a position (0 = never: LSPosed side not working). */
    @Volatile var lastPositionAt: Long = 0
        private set
    @Volatile private var hookAdapterStatus: String? = null
    @Volatile private var awaitingBoard = false

    /** Last activity, including observed board changes and completed analyses.
     * An idle worker sleeps until notified and has no periodic heartbeat. */
    @Volatile var lastLoopAt: Long = 0
        private set

    /** Only a diagnostic timestamp. A stationary board is normal during play. */
    private const val STALE_AFTER_MS = 45_000L

    private data class Position(
        val fen: String? = null, val user: String? = null, val turn: String? = null,
        val moves: List<String> = emptyList(), val gameId: String? = null, val end: GameEnd? = null,
        val clocks: MatchClocks? = null, val rendered: Boolean = false,
        val firstSeenNs: Long = System.nanoTime(), val recentFens: List<String> = emptyList(),
    )

    @Volatile private var pending = Position()
    private val pendingLock = Any()
    private val retiredGames = LinkedHashSet<String>()
    private var analysis: Analysis? = null
    private class Analysis(val engine: EngineClient, val speculative: Boolean, val alternative: Boolean) {
        val cancelled = AtomicBoolean()
        fun cancel() {
            cancelled.set(true)
            engine.wakeReader()
        }
    }

    private fun isPlayable(position: Position): Boolean {
        val latest = pending
        return !awaitingBoard && latest.gameId == position.gameId && latest.fen == position.fen &&
            latest.user == position.user && latest.firstSeenNs == position.firstSeenNs && latest.end == null
    }

    // The foreground search and a prediction never overlap. Only the worker
    // waits for a cancelled prediction to drain. Service callbacks never join.
    private const val PONDER_STOP_JOIN_MS = 1200L

    /** Engine's predicted opponent reply from the last analysis (null = none). */
    @Volatile private var lastPonderMove: String? = null
    @Volatile private var ponderSession: PonderSession? = null
    @Volatile private var lastPonderHit: String? = null
    @Volatile private var lastResultFromPonder = false
    @Volatile private var lastPushedPonderKey: String? = null

    private val eventsLock = Any()
    private val events = ArrayDeque<String>()

    private val timeFmt = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)

    fun start(context: Context) = synchronized(pendingLock) {
        if (!running.compareAndSet(false, true)) return
        appContext = context.applicationContext
        engineState = STATE_RUNNING
        lastError = null
        note("服务已就绪，收到棋盘后启动引擎")
        val gen = ++workerGen
        worker = Thread({ runLoop(gen) }, "engine-loop").apply { start() }
    }

    fun stop() {
        val engine = synchronized(pendingLock) {
            running.set(false)
            workerGen++
            worker?.interrupt()
            worker = null
            engineState = STATE_STOPPED
            pending = Position()
            currentFen = null
            lastPositionAt = 0
            awaitingBoard = false
            hookAdapterStatus = null
            retiredGames.clear()
            clearRecommendation()
            BridgeServer.discardQueuedMoves()
            detachClient()
        }
        changes.signal()
        closeAsync(engine)
    }

    /** Called under pendingLock. A detached engine is never installed again. */
    private fun detachClient(): EngineClient? {
        clientRevision++
        analysis?.cancelled?.set(true)
        analysis = null
        ponderSession?.cancel()
        ponderSession = null
        return client.also { client = null }
    }

    private fun closeAsync(engine: EngineClient?) {
        if (engine == null) return
        Thread({
            try { engine.stop() } catch (e: Exception) { Log.w(TAG, "Engine cleanup failed", e) }
        }, "engine-close").apply { isDaemon = true; start() }
    }

    private fun ensurePonderStopped(gen: Long) {
        val session = synchronized(pendingLock) {
            if (gen != workerGen) return
            ponderSession.also {
                ponderSession = null
                it?.cancel()
            }
        }
        stopPonderSearch(session)
    }

    private fun stopPonderSearch(session: PonderSession?) {
        if (session == null) return
        session.stopSearch()
        val t = session.thread ?: return
        if (!t.isAlive || Thread.currentThread() === t) return
        val engine = session.engine
        engine?.stopPonder()
        t.join(PONDER_STOP_JOIN_MS)
        if (t.isAlive && engine != null) {
            // Reusing an unread UCI stream could play the wrong side's move.
            synchronized(pendingLock) {
                if (client === engine) {
                    client = null
                    note("极限思考未能及时停止，正在重建引擎")
                }
            }
            engine.stop()
        }
    }

    /**
     * Push the red prediction arrow (or retire it) on change only. The bridge
     * is latest-only, so a dropped push just means "same as displayed" — the
     * hook repaints from its stored pair on every render anyway.
     */
    private fun pushPonderGuessOrClear(position: Position, fen: String, pred: String?) = synchronized(pendingLock) {
        if (!isPlayable(position)) return@synchronized
        val key = pred?.let { "$fen|$it" }
        if (key == lastPushedPonderKey) return@synchronized
        lastPushedPonderKey = key
        if (pred != null) BridgeServer.pushPonderGuess(pred, fen, position.gameId)
        else BridgeServer.pushClearPonder(position.gameId)
    }

    /**
     * True when this fen's ponder guess already went out. The bridge is
     * latest-only: a clear pushed AFTER the ponder push wins the race and
     * eats the prediction (the "shows once at game start, then never" bug),
     * so the turn-flip clear must skip fens with a live guess — the
     * prediction draw resets arrows itself before painting.
     */
    private fun isPonderPushedFor(fen: String): Boolean =
        lastPushedPonderKey?.startsWith("$fen|") == true

    private fun maybePonder(position: Position, board: CheckedPosition, gen: Long) {
        val fen = board.fen
        if (!isPlayable(position) || gen != workerGen) return
        val prediction = lastPonderMove?.takeIf { BridgeSettings.ponderEnabled }
        if (prediction == null) {
            pushPonderGuessOrClear(position, fen, null)
            ensurePonderStopped(gen)
            return
        }
        val limits = BridgeSettings.ponderLimits
        val existing = ponderSession
        if (existing?.canKeep(fen, prediction, limits) == true) {
            pushPonderGuessOrClear(position, fen, prediction)
            existing.updateSourceHistory(fen, position.moves)
            if (existing.thread?.isAlive == true && !existing.isWaiting()) stopPonderSearch(existing)
            if (client?.isRunning() == true) prepareContinuation(existing, board, position, gen)
            return
        }
        ensurePonderStopped(gen)
        val engine = engineFor(position, gen) ?: return
        // The user may have moved a different piece. Only predict legal replies
        // from this board. Compute the target now in case a FEN-only lesson
        // reports the opponent's reply before the first PV arrives.
        val target = board.after(prediction)
        pushPonderGuessOrClear(position, fen, prediction.takeIf { target != null })
        if (target == null) return
        val session = PonderSession(fen, prediction, position.moves, limits, engine = engine, expectedFen = target)
        val line = board.line
        synchronized(pendingLock) {
            if (!running.get() || gen != workerGen || !isPlayable(position) || client !== engine ||
                !BridgeSettings.ponderEnabled || BridgeSettings.ponderLimits != limits) return
            ponderSession = session
            lastPonderHit = null
            session.start(changes) { update ->
                try {
                    engine.ponder(fen, prediction, limits.movetimeMs, limits.depth, session.stopFlag, line, update)
                } catch (e: Exception) {
                    Log.w(TAG, "Ponder failed", e)
                    null
                }
            }
        }
    }

    private fun prepareContinuation(
        session: PonderSession, source: CheckedPosition, position: Position, gen: Long,
    ) {
        val best = session.beginContinuation() ?: return
        if (best.isMate || best.scoreCp == null || best.uci == "(none)") return
        val forecast = source.project(session.prediction) ?: return
        if (!forecast.accepts(best) || forecast.automaticEnd(position.user) != null) return
        val choice = preferContinuation(position, forecast, best, gen)
        if (choice !== best) session.rememberContinuation(choice)
    }

    private sealed interface PonderHandoff {
        data object Waiting : PonderHandoff
        data class Ready(val session: PonderSession, val best: BestMove) : PonderHandoff
    }

    /** Keep a matching search running until its configured budget is met. */
    private fun ponderHandoff(fen: String, moves: List<String>, gen: Long): PonderHandoff? {
        val session = ponderSession ?: return null
        if (BridgeSettings.ponderEnabled && session.limits == BridgeSettings.ponderLimits && session.matches(fen, moves)) {
            if (session.isWaiting()) return PonderHandoff.Waiting
            session.readyResult()?.let { return PonderHandoff.Ready(session, it) }
            Log.w(TAG, "ponder finished without a reply at ${session.limits.label()}")
        }
        ensurePonderStopped(gen)
        return null
    }

    // ------------------------------------------------- backend policy -----
    // Auto backend (remote preferred, local fallback): remote is tried first;
    // ANY failure sticks to local until the next game (remoteDownSticky) with
    // a 15 s retry floor (remoteCoolUntil) so a dead PC doesn't hammer
    // reconnects every loop iteration. A fresh game re-prefers remote.
    private const val REMOTE_RETRY_MS = 15_000L
    @Volatile private var remoteDownSticky: Boolean = false
    @Volatile private var remoteCoolUntil: Long = 0L

    /** Which engine actually served the last analysis (status + overlay livery). */
    @Volatile var lastBackendUsed: String = "本地"
        private set

    private fun useRemote(): Boolean =
        BridgeSettings.backend != BridgeSettings.BACKEND_LOCAL &&
            !remoteDownSticky &&
            System.currentTimeMillis() >= remoteCoolUntil

    /** Remote failed: stick to local, note once (per game) why. */
    private fun markRemoteDown(cause: String?) {
        remoteCoolUntil = System.currentTimeMillis() + REMOTE_RETRY_MS
        if (!remoteDownSticky) {
            remoteDownSticky = true
            lastBackendUsed = "本地"
            val why = cause?.take(100) ?: "连接中断"
            note("远程算力不可用，已切本地：$why（下局重连）")
            Log.w(TAG, "remote down, local fallback: $why")
        } else {
            lastBackendUsed = "本地"
        }
    }

    /** Create a client only after a real board arrives. A settings change,
     * game end or service stop can invalidate a slow startup handshake. */
    private fun engineFor(position: Position, gen: Long): EngineClient? {
        val revision = synchronized(pendingLock) {
            if (gen != workerGen || !isPlayable(position)) return null
            val existing = client
            if (existing?.isRunning() == true) return existing
            if (existing is RemoteEngineClient && !existing.reconnectAfterCancel) markRemoteDown("连接中断")
            closeAsync(detachClient())
            engineState = STATE_STARTING
            clientRevision
        }
        fun current() = gen == workerGen && clientRevision == revision &&
            !awaitingBoard && pending.gameId == position.gameId && pending.end == null
        // Register before blocking. A disconnect, terminal board, setting
        // change or shutdown can then close the starting process/socket too.
        fun launch(engine: EngineClient): EngineClient? {
            synchronized(pendingLock) {
                if (!current()) return null
                client = engine
            }
            try {
                engine.start()
            } catch (error: Throwable) {
                synchronized(pendingLock) {
                    if (client === engine) client = null
                    if (!current()) return null
                }
                throw error
            }
            synchronized(pendingLock) {
                if (current() && client === engine) {
                    engineState = STATE_RUNNING
                    lastError = null
                    lastBackendUsed = if (engine is RemoteEngineClient) "远程" else "本地"
                    note("${lastBackendUsed}引擎已就绪 · ${engineResLine(engine)}")
                    return engine
                }
                if (client === engine) client = null
            }
            engine.stop()
            return null
        }

        if (useRemote()) {
            try {
                return launch(RemoteEngineClient())
            } catch (e: Exception) {
                synchronized(pendingLock) {
                    if (!current()) return null
                    markRemoteDown(e.message)
                }
            }
        }
        return launch(StockfishClient(requireNotNull(appContext)))
    }

    /** One-line backend state for the status screen. */
    fun backendLine(): String {
        val want = BridgeSettings.backendShort()
        return if (want == "本地") "本地引擎"
        else "$want（当前$lastBackendUsed）"
    }

    /**
     * Test the PC connection (call on a background thread): connects, runs
     * the info+ping handshake, reports engine name + RTT. Never throws.
     */
    fun testRemote(): String {
        if (BridgeSettings.pcHost.trim().isEmpty()) return "先填电脑IP（高级设置→算力后端）"
        return try {
            val rc = RemoteEngineClient().also { it.start() }
            val msg = "远程可用：${rc.loadedNnue ?: "?"} · " +
                "${rc.lastThreads}线 ${rc.lastHashMb}MB · RTT ${rc.lastRttMs}ms"
            try { rc.stop() } catch (_: Throwable) {}
            note("测试远程连接：$msg")
            msg
        } catch (e: Throwable) {
            val msg = "远程不通：${e.message?.take(120)}"
            note("测试远程连接：$msg")
            msg
        }
    }

    fun restartEngine(reason: String) {
        val old = synchronized(pendingLock) {
            if (!running.get()) return
            note("引擎设置变更（$reason）")
            remoteDownSticky = false
            remoteCoolUntil = 0L
            lastPushedPonderKey = null
            detachClient()
        }
        changes.signal()
        closeAsync(old)
    }

    // Raw FENs can represent discarded animation frames. Once the live board
    // renders, or history and the predicted target independently agree, allow
    // a shorter settling period. The hook still verifies the live board at tap time.
    private const val SETTLE_MS = 250L
    private const val CONFIRMED_MS = 48L

    private fun settleRemaining(position: Position, fen: String): Long {
        val session = ponderSession
        val expected = session != null && BridgeSettings.ponderEnabled &&
            session.limits == BridgeSettings.ponderLimits &&
            position.moves.lastOrNull() == session.prediction && session.result?.positionFen != null &&
            session.matches(fen, position.moves)
        val confirmed = position.user != null && (position.rendered || expected)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - position.firstSeenNs)
        return (if (confirmed) CONFIRMED_MS else SETTLE_MS) - elapsedMs
    }

    /** A terminal snapshot applies to its entire game, including later render updates. */
    fun onPosition(
        fen: String?, userColor: String?, turnColor: String?, moves: List<String>,
        gameId: String? = null, end: GameEnd? = null, clocks: MatchClocks? = null,
        rendered: Boolean = false,
    ) = receivePosition(Position(fen, userColor, turnColor, moves, gameId, end, clocks, rendered))

    private fun receivePosition(position: Position, fromEngine: Boolean = false) {
        val engineToStop = synchronized(pendingLock) {
            val previous = pending
            val gameId = position.gameId
            val newGame = gameId != previous.gameId
            if (fromEngine && !isPlayable(position)) return
            if ((gameId == null && previous.gameId != null) || gameId in retiredGames) return
            if (newGame) {
                previous.gameId?.let(retiredGames::add)
                if (retiredGames.size > 64) retiredGames.remove(retiredGames.first())
            }

            // Legacy senders have no identity. Their only explicit game boundary
            // is a return to startpos. Current modules always send a game ID.
            val legacyStart = gameId == null && position.fen == STARTPOS_FEN && previous.fen != STARTPOS_FEN
            val priorEnd = if (newGame || legacyStart) null else previous.end
            // A delayed render or reconnect cannot replace the final board. Still
            // allow a later result (e.g. a confirmed outcome after checkmate).
            if (priorEnd != null && position.end == null && previous.fen != null) return
            val end = position.end?.let { priorEnd?.followedBy(it) ?: it } ?: priorEnd
            val fen = position.fen ?: previous.fen.takeUnless { newGame }
            val user = chessColor(position.user) ?: previous.user.takeUnless { newGame || legacyStart }
            val turn = chessColor(fen?.split(' ')?.getOrNull(1)) ?: chessColor(position.turn)
            val colorChanged = previous.fen != null && !newGame && !legacyStart && previous.user != user
            val recent = when {
                newGame || legacyStart || previous.fen == null -> emptyList()
                previous.fen == fen -> previous.recentFens
                else -> (previous.recentFens + previous.fen).takeLast(MAX_REVERSIBLE_PLIES)
            }
            val sameBoard = !newGame && previous.fen == fen && previous.user == user
            pending = position.copy(
                fen = fen, user = user, turn = turn, end = end, recentFens = recent,
                firstSeenNs = if (sameBoard) previous.firstSeenNs else position.firstSeenNs,
                rendered = position.rendered || (sameBoard && previous.rendered),
            )
            if (position.fen != null) lastPositionAt = System.currentTimeMillis()
            else if (newGame) lastPositionAt = 0
            val resynced = awaitingBoard && (position.fen != null || newGame || end != null)
            if (resynced) awaitingBoard = false

            val endedNow = end != null && priorEnd == null
            if (!sameBoard || endedNow) BridgeServer.discardQueuedMoves()
            val cancelled = if (newGame || endedNow || colorChanged || legacyStart) {
                clearRecommendation()
                currentFen = fen
                if (colorChanged) BridgeServer.pushClear(gameId)
                val switchBackend = (newGame || legacyStart) && BridgeSettings.backend != BridgeSettings.BACKEND_LOCAL &&
                    client is StockfishClient
                val startingOldGame = (newGame || legacyStart) && engineState == STATE_STARTING
                if (endedNow || startingOldGame || analysis != null || ponderSession?.thread?.isAlive == true || switchBackend) {
                    detachClient()
                } else {
                    ponderSession?.cancel()
                    ponderSession = null
                    null
                }
            } else {
                // A new sample can invalidate an optional search even when the
                // position is unchanged. Do not interrupt the main evaluation.
                analysis?.let {
                    if (!sameBoard || it.alternative && !pending.hasTimeLead()) it.cancel()
                }
                null
            }

            if (end != null) {
                currentFen = fen
                if (running.get()) engineState = STATE_RUNNING
                if (end != priorEnd) {
                    val title = endTitle(end)
                    val detail = endDetail(end)
                    note(listOf(title, detail).filter(String::isNotEmpty).joinToString(" · "))
                    OverlayManager.showStatus(title, detail)
                    if (fromEngine && fen != null) BridgeServer.pushGameEnd(fen, gameId, end)
                    BridgeServer.pushClear(gameId)
                }
            } else if (resynced && sameBoard && hasRecommendation(pending)) {
                repaintOnly()
            } else if (newGame && previous.end != null) {
                OverlayManager.showStatus("ChessPilot", "等待新对局…")
            }
            cancelled
        }
        changes.signal()
        // Socket/process teardown can block. Keep snapshot and command gates live.
        closeAsync(engineToStop)
    }

    private fun chessColor(color: String?) = color?.lowercase()?.takeIf { it == "w" || it == "b" }

    private fun clearRecommendation() {
        analysedAtNs = null
        autoDispatched = false
        lastBestMove = null
        lastBestMoveAt = 0
        lastScoreCp = null
        lastScoreStm = null
        lastScoreUser = null
        lastDepth = 0
        lastStats = null
        lastResponseMs = 0
        lastPonderMove = null
        lastPonderHit = null
        lastPushedPonderKey = null
        lastResultFromPonder = false
        lastError = null
    }

    private fun endTitle(end: GameEnd) = if (end.reason == "LEFT_BOARD") "已离开对局" else "对局结束"

    private fun endDetail(end: GameEnd): String {
        val reason = when (end.reason) {
            "CHECKMATE" -> "将死"
            "TIMEOUT" -> "超时"
            "TIMEOUT_VS_INSUFFICIENT_MATERIAL" -> "超时且对方子力不足"
            "RESIGNATION" -> "认输"
            "ABANDONED" -> "弃局"
            "DISCONNECTION" -> "断线"
            "AGREEMENT" -> "协议和棋"
            "STALEMATE" -> "逼和"
            "REPETITION" -> "局面重复"
            "INSUFFICIENT_MATERIAL" -> "子力不足"
            "FIFTY_MOVES" -> "五十回合规则"
            "SEVENTY_FIVE_MOVES" -> "七十五回合规则"
            "NO_LEGAL_MOVES" -> "无合法着法"
            "COMPLETED", "LEFT_BOARD" -> ""
            else -> end.reason
        }
        val outcome = when (end.outcome) {
            "WIN" -> "胜利"
            "LOSS" -> "失败"
            "DRAW" -> "和棋"
            "RESIGN" -> "认输"
            "WHITE" -> "白方胜"
            "BLACK" -> "黑方胜"
            else -> ""
        }
        return listOf(outcome, reason).filter(String::isNotEmpty).distinct().joinToString(" · ")
    }

    fun onArrowAck(uci: String) {
        Log.d(TAG, "hook confirmed arrow drawn: $uci")
        note("对局端已画出箭头：$uci")
    }

    /** A socket opening says nothing about which board is on screen. Wait for
     * this generation's first snapshot before repainting or starting work. */
    fun onHookConnected(verified: Boolean) = synchronized(pendingLock) {
        hookAdapterStatus = null
        note("对局端已连接" + if (verified) " · 已校验" else " · 兼容模式")
        pauseForBoard()
        if (awaitingBoard) OverlayManager.showStatus("对局端已连接", "等待棋盘同步…")
        changes.signal()
    }

    fun onHookDisconnected() = synchronized(pendingLock) {
        hookAdapterStatus = null
        note("对局端已断开，等待重新连接")
        pauseForBoard()
        if (awaitingBoard) OverlayManager.showStatus("对局端已断开", "等待重新连接…")
        changes.signal()
    }

    private fun pauseForBoard() {
        if (awaitingBoard || pending.fen == null || pending.end != null) return
        awaitingBoard = true
        lastError = null
        autoDispatched = false
        lastPushedPonderKey = null
        BridgeServer.discardQueuedMoves()
        if (running.get()) engineState = STATE_RUNNING
        closeAsync(detachClient())
    }

    fun cancelAutoplay() = synchronized(pendingLock) {
        val fen = pending.fen
        if (!autoDispatched || fen == null || !hasRecommendation(pending)) return@synchronized
        BridgeServer.discardQueuedMoves()
        BridgeServer.pushCancelPlay(fen, pending.gameId)
        repaintOnly()
    }

    /** Never re-arm an automatic tap after a reconnect or when disabling auto. */
    private fun repaintOnly() {
        val move = lastBestMove ?: return
        val fen = pending.fen ?: return
        autoDispatched = false
        BridgeServer.pushBestmove(move, fen, false, BridgeSettings.autoPlayDelayMs, lastResultFromPonder, pending.gameId)
        OverlayManager.showBestMove(move, fen, lastScoreCp, false, pending.user, lastDepth, lastResultFromPonder)
    }

    /** Called by [BridgeServer] on fatal bridge errors (e.g. port occupied). */
    fun onBridgeError(msg: String) {
        lastError = msg
        note(msg)
    }

    fun onHookAdapterStatus(status: String) {
        if (status.isBlank() || hookAdapterStatus == status) return
        hookAdapterStatus = status
        note(status)
    }

    private fun hookConnectionLine(): String {
        if (BridgeServer.hookConnected()) {
            val mode = if (BridgeServer.hookVerified()) "已校验" else "兼容模式"
            return listOfNotNull("已连接（$mode）", hookAdapterStatus).joinToString("\n")
        }
        return if (lastPositionAt > 0) "上次收到局面：${ago(lastPositionAt)}"
        else "未连接（LSPosed 模块未上报局面）"
    }

    /** Manual help applies only to this occurrence of the current board. */
    fun onNeedHelp(code: String, uci: String, gameId: String?, fen: String?) = synchronized(pendingLock) {
        if (gameId != null && gameId != pending.gameId || fen != null && fen != pending.fen) return@synchronized
        if (!hasRecommendation(pending) || lastBestMove != uci) return@synchronized
        autoDispatched = false
        if (code == "promotion") {
            val title = when (uci.lastOrNull()) {
                'q' -> "请手动升变为后"
                'r' -> "请手动升变为车"
                'b' -> "请手动升变为象"
                'n' -> "请手动升变为马"
                else -> "请手动升变"
            }
            note("$title · $uci")
            OverlayManager.showStatus(title, uci)
        } else {
            note("请手动走棋：$uci")
            OverlayManager.showStatus("请手动走棋", uci)
        }
    }

    /** Recent lifecycle events for the in-app status screen (newest last). */
    fun recentEvents(): List<String> = synchronized(eventsLock) { events.toList() }

    private fun note(msg: String) {
        Log.i(TAG, msg)
        val line = LocalTime.now().format(timeFmt) + " " + msg
        synchronized(eventsLock) {
            events.addLast(line)
            while (events.size > MAX_EVENTS) events.removeFirst()
        }
    }

    /**
     * One-line ponder state for the status screen. Ponder used to be a black box
     * here, which is exactly why the wrong-move/freeze saga took so long to
     * localize — never again: any future ponder incident shows its face here.
     */
    fun ponderLine(): String {
        if (!BridgeSettings.ponderEnabled) return "关"
        if (pending.end != null) return "本局已停止"
        val limits = BridgeSettings.ponderLimits
        val session = ponderSession?.takeIf { it.limits == limits }
        val best = session?.result
        val continuation = session?.continuation
        val hit = lastPonderHit
        return when {
            session != null && best != null -> "预测 ${session.prediction} → 应招 ${best.uci} · 深度${best.depth}" +
                when {
                    continuation != null -> "（避和备选 ${continuation.uci}）"
                    session.readyResult() != null -> "（已备好）"
                    session.isWaiting() -> "（计算中 · ${limits.label()}）"
                    else -> "（预算未完成）"
                }
            session?.thread?.isAlive == true -> "预测 ${session.prediction} · 预计算中 · ${limits.label()}"
            hit != null -> hit
            client?.isRunning() == true -> "待机（引擎在线）"
            else -> "开·引擎未启动"
        }
    }

    /** Active process resources. Search depth belongs to the last result. */
    private fun engineResLine(c: EngineClient?): String {
        val res = if (c != null && c.lastThreads > 0) {
            "${c.lastThreads}线 · ${c.lastHashMb}MB"
        } else "—"
        // Remote resources come from the PC: label them remote instead of mixing
        // the local berserk switch with PC threads/hash on one line.
        val mode = if (c is RemoteEngineClient) "远程" else BridgeSettings.modeShort()
        val cpu = (c as? StockfishClient)?.cpuVariant?.let {
            " · " + if (it == "armv8-dotprod") "NEON DotProd" else "ARMv8 NEON"
        } ?: ""
        val limit = (c as? StockfishClient)?.resourceLimit?.let { " · $it" }.orEmpty()
        return "$mode · $res$cpu$limit"
    }

    /** A new board supersedes in-flight work. The owner must drain its
     * response before returning, even if the same FEN comes back meanwhile. */
    private fun analyse(
        position: Position, board: CheckedPosition, engine: EngineClient, gen: Long, budget: Long,
        depth: Int = 0, allowed: List<String> = emptyList(),
    ): BestMove? {
        val request = Analysis(engine, speculative = board.fen != position.fen, alternative = allowed.isNotEmpty())
        synchronized(pendingLock) {
            if (gen != workerGen || !isPlayable(position) || client !== engine) return null
            if (request.alternative && !request.speculative && !pending.hasTimeLead()) return null
            if (request.speculative && (!BridgeSettings.ponderEnabled ||
                    ponderSession?.limits != BridgeSettings.ponderLimits)) return null
            analysis = request
            if (allowed.isEmpty()) OverlayManager.showThinking(BridgeSettings.autoPlayEnabled && position.user != null)
        }
        return try {
            engine.analyse(board.fen, budget, depth, allowed, request.cancelled, board.line)
                ?.takeUnless { request.cancelled.get() }
        } finally {
            synchronized(pendingLock) {
                if (analysis === request) analysis = null
            }
        }
    }

    private fun preferContinuation(
        position: Position, board: CheckedPosition, best: BestMove, generation: Long, prepared: BestMove? = null,
    ): BestMove {
        val speculative = board.fen != position.fen
        if (!isPlayable(position) || generation != workerGen) return best
        return DrawPolicy.choose(
            board.fen, position.moves, position.user, position.clocks, best,
            // Never infer a lead from time the opponent might be using.
            // Check the live clocks again on the actual position.
            now = { if (speculative) position.clocks?.sampledAtMs ?: 0L else android.os.SystemClock.elapsedRealtime() },
            position = board, prepared = prepared?.takeIf(board::accepts),
        ) { allowed, budget ->
            val engine = client?.takeIf { it.isRunning() } ?: return@choose null
            try {
                analyse(position, board, engine, generation, budget, allowed = allowed)?.takeIf(board::accepts)
            } catch (e: Exception) {
                Log.w(TAG, "Alternative search failed", e)
                null
            }
        }
    }

    private fun Position.hasTimeLead(): Boolean =
        DrawPolicy.timeLead(user, clocks) { android.os.SystemClock.elapsedRealtime() } > 0

    /** A FEN can arrive before the move list and clocks. Keep a legal main
     * result, but decide whether to avoid a draw against the newest evidence.
     * Only the final validation and dispatch hold the snapshot lock. */
    private fun deliver(
        position: Position, board: CheckedPosition, history: GameHistory, best: BestMove, gen: Long,
        engine: EngineClient? = null, session: PonderSession? = null,
    ) {
        val continuation = session?.continuation
        var alternative = continuation
        // Allow one in-place correction during the optional search. If the
        // history keeps changing, yield to the worker's normal board checks.
        repeat(2) { attempt ->
            val latest = synchronized(pendingLock) {
                if (gen != workerGen || !isPlayable(position)) return
                pending
            }
            if (latest.moves != position.moves || attempt > 0) {
                history.record(board, latest.moves, latest.recentFens)
                if (board.automaticEnd(latest.user) != null) return
            }
            val candidate = preferContinuation(latest, board, best, gen, alternative)
            synchronized(pendingLock) {
                if (gen != workerGen || !isPlayable(position)) return
                if (pending.moves != latest.moves) {
                    if (candidate !== best) alternative = candidate
                    return@repeat
                }
                val chosen = if (candidate !== best && pending.hasTimeLead()) candidate else best
                if (session == null) {
                    if (client !== engine) return
                } else {
                    if (ponderSession !== session || !BridgeSettings.ponderEnabled ||
                        session.limits != BridgeSettings.ponderLimits || !session.matches(board.fen, pending.moves)) return
                    ponderSession = null
                    session.cancel()
                    lastPonderHit = if (chosen === best) {
                        "命中 ${session.prediction} → ${chosen.uci} · 深度${chosen.depth}"
                    } else "命中 ${session.prediction}，避和改走 ${chosen.uci}"
                }
                if (chosen !== best) note("避和 ${best.uci} → ${chosen.uci}")
                val hit = session != null && (chosen === best || chosen === continuation)
                publishBestLocked(pending, chosen, ponderHit = hit)
                return
            }
        }
    }

    /** Caller holds pendingLock, so the next snapshot cannot overtake this command. */
    private fun publishBestLocked(position: Position, best: BestMove, ponderHit: Boolean) {
        val fen = requireNotNull(position.fen)
        val stm = position.turn
        val user = position.user
        val autoplay = BridgeSettings.autoPlayEnabled && user != null && user == stm
        analysedAtNs = position.firstSeenNs
        autoDispatched = autoplay
        lastBestMove = best.uci
        lastBestMoveAt = System.currentTimeMillis()
        lastScoreCp = best.scoreCp
        lastScoreStm = stm
        lastScoreUser = user
        lastDepth = best.depth
        lastStats = best.stats
        lastResponseMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - position.firstSeenNs).coerceAtLeast(0)
        lastPonderMove = best.ponder
        lastResultFromPonder = ponderHit
        lastError = null
        val wr = ChessMath.formatWinRate(best.scoreCp, stm, user)
        val ponderNote = if (best.ponder != null) "，ponder ${best.ponder}" else ""
        note("推荐 ${best.uci}（深度 ${best.depth}，$wr$ponderNote）· 响应 $lastResponseMs ms")
        if (ponderHit) note("极限思考${lastPonderHit.orEmpty()}，复用预计算结果")
        BridgeServer.pushBestmove(
            best.uci, fen, autoplay, BridgeSettings.autoPlayDelayMs, ponderHit, position.gameId,
        )
        OverlayManager.showBestMove(
            best.uci, fen, best.scoreCp, autoplay, user,
            best.depth, ponderHit = ponderHit,
        )
    }

    /** Second banner line while waiting: keep the last conclusion visible. */
    private fun lastConclusionLine(): String {
        val m = lastBestMove ?: return ""
        return "$m · ${ChessMath.formatWinRate(lastScoreCp, lastScoreStm, lastScoreUser)}"
    }

    private fun ago(ts: Long): String {
        if (ts <= 0) return "从未"
        val s = (System.currentTimeMillis() - ts) / 1000
        return if (s < 60) "$s 秒前" else "${s / 60} 分钟前"
    }

    /** Minutes since the last published position, or -1 when fresh/never. */
    fun staleMinutes(): Long {
        if (pending.end != null) return -1
        if (lastPositionAt <= 0) return -1
        val idle = System.currentTimeMillis() - lastPositionAt
        return if (idle > STALE_AFTER_MS) idle / 60_000 else -1
    }

    data class StatusSnapshot(
        val engineLabel: String,
        val engineColor: Int,
        val hookLine: String,
        val nnue: String,
        val engineResLine: String,
        val ponderLine: String,
        val backendLine: String,
        val fen: String,
        val userColor: String?,
        val bestMove: String?,
        val bestAgo: String,
        val winText: String,
        val winRate01: Double?,
        val settingsLine: String,
        val autoLine: String,
        val heartbeatAgo: String,
        val staleMinOrNull: Long?,
        val oursTurnWaiting: Boolean,
        val awaitingBoard: Boolean,
        val autoDispatched: Boolean,
        val error: String?,
        val gameStatus: String?,
        val gameResult: String,
        val serviceRunning: Boolean,
        val connected: Boolean,
        val searching: Boolean,
        val performance: String,
        val response: String,
        val fromPonder: Boolean,
        val positionAgo: String,
    )

    fun snapshot(): StatusSnapshot = synchronized(pendingLock) {
        val c = client
        val position = pending
        val end = position.end
        val fresh = hasRecommendation(position)
        val stale = staleMinutes()
        val hit = fresh && lastResultFromPonder
        val hookState = hookConnectionLine()
        val engineLabel = when (engineState) {
            STATE_RUNNING -> if (client == null) "待机" else "运行中"
            STATE_STARTING -> "启动中…"
            STATE_FAILED -> "启动失败"
            else -> "已停止"
        }
        val engineColor = when (engineState) {
            STATE_RUNNING -> ChessMath.C_WIN
            STATE_STARTING -> ChessMath.C_MID
            STATE_FAILED -> ChessMath.C_LOSE
            else -> ChessMath.C_DIM
        }
        StatusSnapshot(
            engineLabel = engineLabel,
            engineColor = engineColor,
            hookLine = hookState,
            nnue = c?.loadedNnue ?: "-",
            engineResLine = engineResLine(c),
            ponderLine = ponderLine(),
            backendLine = backendLine(),
            fen = position.fen ?: "-",
            userColor = position.user,
            bestMove = lastBestMove.takeIf { fresh },
            bestAgo = if (fresh) ago(lastBestMoveAt) else "",
            winText = if (fresh) {
                ChessMath.formatWinRate(lastScoreCp, lastScoreStm, lastScoreUser)
            } else "",
            winRate01 = if (fresh) {
                ChessMath.userWinRate01(lastScoreCp, lastScoreStm, lastScoreUser)
            } else null,
            settingsLine = BridgeSettings.describe(),
            autoLine = if (end != null && BridgeSettings.autoPlayEnabled) "本局已停止"
                else if (BridgeSettings.autoPlayEnabled) {
                "开（${BridgeSettings.autoPlayDelayMs}ms）"
            } else "关",
            heartbeatAgo = ago(lastLoopAt),
            staleMinOrNull = stale.takeIf { it >= 0 },
            oursTurnWaiting = stale >= 0 && position.turn != null && position.turn == position.user,
            awaitingBoard = awaitingBoard,
            autoDispatched = fresh && autoDispatched,
            error = lastError,
            gameStatus = end?.let(::endTitle),
            gameResult = end?.let(::endDetail).orEmpty(),
            serviceRunning = running.get(),
            connected = BridgeServer.hookConnected(),
            searching = analysis != null,
            performance = lastStats?.summary(lastDepth).orEmpty().ifEmpty {
                if (lastDepth > 0) "深度 $lastDepth" else "—"
            },
            response = if (lastBestMove == null) "—" else
                (if (lastResultFromPonder) "预判命中" else "常规搜索") + " · $lastResponseMs ms",
            fromPonder = hit,
            positionAgo = if (lastPositionAt > 0) ago(lastPositionAt) else "尚未收到",
        )
    }

    // FEN alone cannot identify a board that goes A → B → A. Use the
    // occurrence tracked by receivePosition, also shared by overlay taps.
    @Volatile private var analysedAtNs: Long? = null
    private var autoDispatched = false
    private fun hasRecommendation(position: Position) =
        !awaitingBoard && position.end == null && lastBestMove != null && analysedAtNs == position.firstSeenNs

    /**
     * Semi-auto entry: play the latest pushed bestmove on user tap (banner button).
     * Same freshness rules as autoplay — never plays a stale move.
     */
    fun playPendingBestmove() = synchronized(pendingLock) {
        val m = lastBestMove
        val f = pending.fen
        if (!hasRecommendation(pending) || autoDispatched || pending.user == null || pending.user != pending.turn ||
            m == null || f == null) {
            note("点走棋：当前无可走招法")
            return@synchronized
        }
        BridgeServer.pushPlay(m, f, BridgeSettings.autoPlayDelayMs, pending.gameId)
        note("手动走棋已发送：$m")
    }

    fun statusText(): String {
        val s = snapshot()
        return buildString {
            appendLine("引擎状态  ${s.engineLabel}")
            appendLine("Hook 连接  ${s.hookLine}")
            appendLine("NNUE  ${s.nnue}")
            appendLine("引擎配置  ${s.engineResLine}")
            appendLine("算力后端  ${s.backendLine}")
            appendLine("思考设置  ${s.settingsLine}")
            appendLine("极限思考  ${s.ponderLine}")
            appendLine("上次搜索  ${s.performance}")
            appendLine("上次响应  ${s.response}")
            appendLine("自动走棋  ${s.autoLine}")
            appendLine("当前 FEN  ${s.fen}")
            appendLine("最近棋盘  ${s.positionAgo}")
            appendLine("执棋颜色  ${s.userColor ?: "待确认"}")
            s.bestMove?.let { appendLine("当前推荐  $it · ${s.winText} · ${s.bestAgo}") }
            s.gameStatus?.let { appendLine("$it  ${s.gameResult}") }
            s.error?.let { appendLine("最近错误  $it") }
        }
    }

    // ------------------------------------------------------------------ loop

    /** Exact initial position: consecutive lessons often restart here. */
    private const val STARTPOS_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"

    private fun runLoop(gen: Long) {
        var restarts = 0
        var prevFen: String? = null
        var validated: CheckedPosition? = null
        var history = GameHistory()
        var previousGameId: String? = null
        var lastSkippedFen: String? = null
        var lastWaitingDetail: String? = null
        fun isStale(): Boolean = gen != workerGen
        while (running.get() && !isStale()) {
            val revision = changes.revision
            lastLoopAt = System.currentTimeMillis()
            val position = pending
            try {
                if (position.end != null || awaitingBoard) {
                    lastSkippedFen = null
                    lastWaitingDetail = null
                    changes.awaitChange(revision)
                    continue
                }
                val (fen, user, turn, moves, gameId) = position
                if (fen == null) {
                    changes.awaitChange(revision)
                    continue
                }
                // Board identity handles rematches with an identical FEN, including
                // mini matches that start from a custom position.
                val legacyStart = gameId == null && fen == STARTPOS_FEN && prevFen != STARTPOS_FEN
                if (gameId != previousGameId || legacyStart) {
                    validated = null
                    history = GameHistory()
                    lastSkippedFen = null
                    lastWaitingDetail = null
                    if (legacyStart) {
                        synchronized(pendingLock) { if (isPlayable(position)) clearRecommendation() }
                        ensurePonderStopped(gen)
                    }
                    // A new game can retry the PC. receivePosition has already
                    // detached the local fallback if necessary.
                    remoteDownSticky = false
                    remoteCoolUntil = 0L
                    note("新开局，已清空上局残留")
                }
                previousGameId = gameId
                prevFen = fen
                if (!isPlayable(position)) continue
                val board = validated?.takeIf { it.fen == fen } ?: run {
                    val decoded = PositionRules.load(fen)
                    if (decoded == null) {
                        if (lastError != INVALID_POSITION) {
                            note(INVALID_POSITION)
                            OverlayManager.showStatus("等待有效局面", INVALID_POSITION)
                        }
                        lastError = INVALID_POSITION
                        null
                    } else {
                        if (lastError == INVALID_POSITION) lastError = null
                        CheckedPosition(fen, decoded).also { validated = it }
                    }
                }
                if (board == null) {
                    changes.awaitChange(revision)
                    continue
                }
                // Five identical positions require at least 16 reversible
                // plies. Verify the line before starting an engine in that case.
                if (board.board.halfMoveCounter in 16 until MAX_REVERSIBLE_PLIES) {
                    val remaining = settleRemaining(position, fen)
                    if (remaining > 0) {
                        changes.awaitChange(revision, remaining)
                        continue
                    }
                    history.record(board, moves, position.recentFens)
                }
                val end = board.automaticEnd(user)
                if (end != null) {
                    val remaining = settleRemaining(position, fen)
                    if (remaining > 0) {
                        changes.awaitChange(revision, remaining)
                    } else if (!isStale() && isPlayable(position)) {
                        receivePosition(position.copy(end = end), fromEngine = true)
                    }
                    continue
                }
                if (hasRecommendation(position)) {
                    changes.awaitChange(revision)
                    continue
                }
                // A completed prediction is self-contained. Rebuilding a dead
                // backend here would discard it before handoff. Warm a cold
                // engine during board confirmation only if there is no job.
                val warm = if (ponderSession == null) engineFor(position, gen) ?: continue else null
                if (!isPlayable(position)) continue
                val settleMs = settleRemaining(position, fen)
                if (settleMs > 0) {
                    changes.awaitChange(revision, settleMs)
                    continue
                }
                currentFen = fen
                history.record(board, position.moves, position.recentFens)

                val stm = turn
                // Only analyse when it's the user's move (their decision is what we assist).
                if (user != null && stm != user) {
                    // Opponent's clock is free thinking time when ponder is on.
                    // Start the job BEFORE painting so the overlay suffix below
                    // reflects the live job, not last iteration's state.
                    val observed = client
                    maybePonder(position, board, gen)
                    if (!isPlayable(position)) continue
                    if (fen != lastSkippedFen) {
                        lastSkippedFen = fen
                        // Turn flipped to the opponent: retire OUR yellow arrow
                        // from the board — BUT only when no ponder guess went
                        // out for this fen (see isPonderPushedFor): the bridge
                        // is latest-only and a clear would eat the prediction.
                        // Otherwise the lingering yellow reads as a "yellow
                        // prediction" through fast opponent turns. Text
                        // conclusion survives in the overlay either way.
                        if (!isPonderPushedFor(fen)) BridgeServer.pushClear(gameId)
                        lastWaitingDetail = null
                    }
                    // Update on new completed iterations too, not only a new FEN.
                    val conclusion = lastConclusionLine()
                    val guess = if (BridgeSettings.ponderEnabled) "极限思考：${ponderLine()}" else ""
                    val detail = listOf(conclusion, guess).filter(String::isNotEmpty).joinToString("\n")
                    if (detail != lastWaitingDetail) {
                        lastWaitingDetail = detail
                        synchronized(pendingLock) {
                            if (isPlayable(position)) OverlayManager.showStatus("等待对手走棋…", detail)
                        }
                    }
                    if (client !== observed) continue
                    changes.awaitChange(revision, ponderSession?.nextUpdateMs() ?: 0L)
                    continue
                }

                when (val handoff = ponderHandoff(fen, moves, gen)) {
                    PonderHandoff.Waiting -> {
                        val detail = ponderLine()
                        if (detail != lastWaitingDetail) {
                            lastWaitingDetail = detail
                            synchronized(pendingLock) {
                                if (isPlayable(position)) OverlayManager.showStatus("预测命中，继续思考…", detail)
                            }
                        }
                        changes.awaitChange(revision, ponderSession?.nextUpdateMs() ?: 1L)
                        continue
                    }
                    is PonderHandoff.Ready -> {
                        val session = handoff.session
                        if (!board.accepts(handoff.best)) {
                            note("预计算结果与当前棋盘不符，已放弃")
                            ensurePonderStopped(gen)
                            continue
                        }
                        deliver(position, board, history, handoff.best, gen, session = session)
                        continue
                    }
                    null -> Unit
                }
                lastWaitingDetail = null
                // Cancelling a missed or failed search can wait for its reader.
                if (!isPlayable(position)) continue
                val engine = warm ?: engineFor(position, gen) ?: continue
                if (client !== engine || !engine.isRunning()) continue
                val mt = if (engine is RemoteEngineClient) BridgeSettings.remoteMovetimeMs else BridgeSettings.movetimeMs
                val dp = if (engine is RemoteEngineClient) BridgeSettings.remoteDepth else BridgeSettings.searchDepth
                val best = analyse(position, board, engine, gen, mt, dp)?.takeIf(board::accepts)
                lastLoopAt = System.currentTimeMillis()
                // Stale generation waking from a blocking analyse: never publish —
                // the current worker already owns this position (or a newer one).
                if (isStale()) return
                if (!isPlayable(position) || engine !== client) continue
                if (best != null) {
                    restarts = 0
                    if (best.depth <= 1 && dp == 0 && mt >= 500) {
                        Log.w(TAG, "suspicious shallow result: depth=${best.depth} " +
                            "for ${mt}ms budget (uci=${best.uci})")
                        note("分析深度异常：${mt}ms 只搜到深度${best.depth}（${best.uci}），结果仍采用")
                    }
                    deliver(position, board, history, best, gen, engine = engine)
                } else if (engine is RemoteEngineClient) {
                    synchronized(pendingLock) {
                        if (client === engine && !isStale()) {
                            markRemoteDown("未收到有效结果")
                            closeAsync(detachClient())
                        }
                    }
                } else {
                    error("本地引擎未返回有效结果")
                }
            } catch (t: Throwable) {
                // Any failure after stop() is a shutdown race (stop() interrupted
                // our sleep or destroyed the engine process under us): exit
                // quietly instead of flashing ERROR + STATE_FAILED on every stop.
                // Same for a superseded generation after a quick stop→start.
                if (!running.get() || isStale()) {
                    Log.i(TAG, "loop stopped (${t.javaClass.simpleName})")
                    return
                }
                if (!isPlayable(position)) continue
                lastError = t.toString().take(200)
                engineState = STATE_FAILED
                note("引擎错误 · $lastError")
                synchronized(pendingLock) {
                    if (isStale()) return
                    closeAsync(detachClient())
                }
                if (++restarts > MAX_RESTARTS) {
                    lastError = "引擎反复启动失败，已退避 30 秒（NNUE 缺失？）"
                    Log.e(TAG, "engine keeps failing; backing off 30 s")
                    try {
                        changes.awaitChange(revision, 30_000)
                    } catch (ie: InterruptedException) {
                        if (!running.get() || isStale()) return
                    }
                    restarts = 0
                } else {
                    try {
                        changes.awaitChange(revision, 1_000L * restarts)
                    } catch (ie: InterruptedException) {
                        if (!running.get() || isStale()) return
                    }
                }
                if (running.get() && !isStale()) engineState = STATE_STARTING
            }
        }
    }
}

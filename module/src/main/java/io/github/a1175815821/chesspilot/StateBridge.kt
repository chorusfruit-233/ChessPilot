package io.github.a1175815821.chesspilot

import java.lang.ref.WeakReference
import java.util.UUID
import java.util.WeakHashMap

/**
 * Reads the live chess position out of (obfuscated) model instances and publishes it as
 * a normalized position snapshot to the companion app via the loopback TCP bridge.
 *
 * All field access uses Reflect.getObjectField against the R8-minified names from
 * docs/REVERSE_ENGINEERING.md. Every accessor validates defensively — if Duolingo changes
 * a layout, we degrade to the FEN-only secondary hook instead of crashing the host app.
 */
class StateBridge(
    private val fenGetter: String = "b",
    private val moveGetter: String = "b",
    private val checkmatedKing: (Any) -> Any? = { null },
) {

    private data class Board(
        val id: String = UUID.randomUUID().toString(), val fen: String? = null,
        val user: String? = null, val orientation: String? = null, val end: GameEnd? = null,
        val rendered: Boolean = false,
    ) {
        fun isPlayable(game: String?, position: String) = id == game && fen == position && end == null
    }
    private data class ConstructedState(val setup: Any, val state: Any)

    @Volatile private var board = Board()
    val lastFen: String? get() = board.fen
    val gameId: String get() = board.id
    val lastUserColor: String? get() = board.user
    private var ownerRef: WeakReference<Any>? = null
    private var controller: Any?
        get() = ownerRef?.get()
        set(value) { ownerRef = value?.let { WeakReference(it) } }
    private var setup: Any? = null
    private var constructedState: ConstructedState? = null
    private var miniMatchId: String? = null
    private var lastMateCheckedFen: String? = null
    private var lastRenderedState: Any? = null
    private val historyReader = MoveHistoryReader(moveGetter)
    @Volatile private var sawLiveBoard = false

    /** Some view models retain a review or an earlier board after a move. */
    internal fun needsFallback(): Boolean = !sawLiveBoard && board.end == null
    private val retiredControllers = WeakHashMap<Any, Unit>()
    private val timers = WeakHashMap<Any, PvpTimers>()
    private val playerColors = WeakHashMap<Any, String>()

    @Volatile var lastTurnColor: String? = null
        private set

    @Volatile var lastMoves: List<String> = emptyList()   // uci history, e.g. ["e2e4","e7e5"]
        private set

    @Volatile var lastUpdateAt: Long = 0L
        private set

    private val lock = Any()

    /** Commit the board after Duolingo completes setup, using the position it just built. */
    fun onBoardSetup(
        owner: Any, matchId: String? = null, model: Any? = null, liveState: Any? = null,
    ): Boolean = synchronized(lock) {
        if (retiredControllers.containsKey(owner)) return@synchronized false
        val sameController = controller === owner
        val newGame = !sameController || (matchId != null && matchId != miniMatchId)
        val boardSetup = model ?: setup.takeIf { sameController }
        if (newGame) {
            if (!sameController) controller?.let { retiredControllers[it] = Unit }
            controller = owner
            miniMatchId = matchId
            board = Board(user = playerColors[owner])
            lastTurnColor = null
            lastMoves = emptyList()
            lastRenderProcessAt = 0
            lastRenderedState = null
            sawLiveBoard = false
            historyReader.clear()
            BridgeAccess.lastState = null
            BridgeAccess.boardColor = null
            BridgeAccess.boardController = owner
            CommandLoop.cancelPendingMove()
            BridgePublisher.resetPosition()
        }
        if (newGame || setup !== boardSetup) lastMateCheckedFen = null
        setup = boardSetup
        if (board.end == null) {
            // The state constructor runs inside native setup, before this hook.
            val state = liveState ?: constructedState?.takeIf {
                board.fen == null && it.setup === boardSetup
            }?.state
            if (state != null) onRenderedState(owner, state)
            if (board.fen == null) {
                if (boardSetup != null) seedFromSetup(boardSetup)
                if (newGame || board.fen != null) publishSnapshot()
            }
        }
        true
    }

    fun canPlay(game: String?, fen: String): Boolean = board.isPlayable(game, fen)

    /** The native board layout can differ from the color assigned to the player. */
    fun tapOrientation(game: String?, fen: String): String? {
        val current = board
        val user = current.user ?: return null
        if (!current.isPlayable(game, fen) || !user.equals(fen.split(' ').getOrNull(1), ignoreCase = true)) return null
        return current.orientation ?: user
    }

    fun onPlayerColor(owner: Any, color: Any, pvpSession: Any? = null) = synchronized(lock) {
        val user = colorSymbol(color) ?: return@synchronized
        if (retiredControllers.containsKey(owner)) return@synchronized
        val timerChanged = if (pvpSession == null) {
            timers.remove(owner) != null
        } else if (timers[owner]?.session === pvpSession) false else {
            timers[owner] = PvpTimers(pvpSession)
            true
        }
        playerColors[owner] = user
        if (controller === owner && board.end == null && (board.user != user || timerChanged)) {
            updatePosition(board.fen, user, board.orientation)
            publishSnapshot()
        }
    }

    private fun updatePosition(fen: String?, user: String?, orientation: String?, rendered: Boolean = false) {
        val changedColor = board.user != user
        board = board.copy(
            fen = fen, user = user, orientation = orientation,
            rendered = rendered || (fen == board.fen && board.rendered),
        )
        BridgeAccess.boardColor = orientation ?: user
        if (changedColor) {
            CommandLoop.cancelPendingMove()
            BridgePublisher.resetPosition()
        }
    }

    /** Order bridge commands against end/setup events before scheduling UI work. */
    fun onPlayableBoard(game: String?, fen: String, action: () -> Unit) = synchronized(lock) {
        if (canPlay(game, fen)) action()
    }

    fun onGameEnd(owner: Any?, end: GameEnd, onlyIfPlaying: Boolean = false) = synchronized(lock) {
        if (owner != null && owner === controller && (!onlyIfPlaying || board.end == null)) finishGame(end)
    }

    /** Engine fallback for boards that reach a terminal FEN without a match event. */
    fun onEngineGameEnd(game: String?, fen: String, end: GameEnd) = synchronized(lock) {
        if (board.id == game && board.fen == fen) finishGame(end)
    }

    private fun finishGame(end: GameEnd) {
        val previous = board.end
        val result = previous?.followedBy(end) ?: end
        if (result == previous) return
        board = board.copy(end = result)
        if (previous == null) {
            CommandLoop.cancelPendingMove()
            BridgePublisher.resetPosition()
            CommandLoop.clearArrowsAfterGame()
        }
        publishSnapshot()
        MainHook.log("game ended: ${result.reason} outcome=${result.outcome ?: "-"}")
    }

    private fun publishSnapshot() {
        BridgePublisher.publishSnapshot(
            board.fen, lastUserColor, lastTurnColor, lastMoves, board.id, board.end, timers[controller], board.rendered,
        )
    }

    /** Called from the ChessGameState constructor hook. */
    fun onGameState(state: Any, src: String = "ctor") = synchronized(lock) {
        BridgePublisher.noteTrigger(src)
        try {
            val stateSetup = Reflect.getObjectField(state, "c")
            if (src == "ctor" && stateSetup != null) constructedState = ConstructedState(stateSetup, state)
            if (board.end != null) return@synchronized
            if (src != "render" && setup != null && setup !== stateSetup) return@synchronized
            val fen = extractFen(state) ?: return@synchronized
            val orientation = extractColor(state, "d") ?: board.orientation
            val user = controller?.let(playerColors::get) ?: orientation ?: board.user
            val turn = extractColor(state, "e")   // e = turnColor
            val moves = extractMoves(state)       // f = List<Move>
            if (src == "render") {
                setup = stateSetup
                sawLiveBoard = true
            }
            BridgeAccess.lastState = state
            updatePosition(fen, user, orientation, rendered = src == "render")
            lastTurnColor = turn
            lastMoves = moves
            lastUpdateAt = System.currentTimeMillis()
            val end = if (src == "render") checkmate(state, fen, user) else null
            if (end != null) finishGame(end) else publishSnapshot()
        } catch (t: Throwable) {
            MainHook.log("onGameState failed: $t")
        }
    }

    private fun checkmate(state: Any, fen: String, user: String?): GameEnd? {
        if (fen == lastMateCheckedFen) return null
        val loser = try {
            val king = checkmatedKing(state)
            lastMateCheckedFen = fen
            king?.let(::colorSymbol)
        } catch (e: Exception) {
            MainHook.log("king state unavailable: $e")
            null
        } ?: return null
        if (loser != fen.split(' ').getOrNull(1)) return null
        val outcome = user?.let { if (it == loser) "LOSS" else "WIN" }
        return GameEnd("CHECKMATE", outcome)
    }

    /** Flatten fallback state into bootstrap-owned values, never module data classes. */
    fun saveForReload(saved: MutableMap<String, Any>) = synchronized(lock) {
        saved["game"] = board.id
        board.end?.let {
            saved["end"] = it.reason
            it.outcome?.let { outcome -> saved["outcome"] = outcome }
        }
        miniMatchId?.let { saved["miniMatchId"] = it }
        lastFen?.let { saved["fen"] = it }
        lastUserColor?.let { saved["user"] = it }
        controller?.let(playerColors::get)?.let { saved["assignedColor"] = it }
        board.orientation?.let { saved["orientation"] = it }
        lastTurnColor?.let { saved["turn"] = it }
        timers[controller]?.session?.let { saved["pvp"] = java.lang.ref.WeakReference(it) }
        saved["moves"] = java.util.ArrayList(lastMoves)
    }

    /** FEN-only courses may have no retained game-state object to re-extract. */
    fun restoreAfterReload(saved: Map<*, *>, owner: Any?) = synchronized(lock) {
        controller = owner
        miniMatchId = saved["miniMatchId"] as? String
        val end = (saved["end"] as? String)?.let { GameEnd(it, saved["outcome"] as? String) }
        val assigned = saved["assignedColor"] as? String
        if (owner != null && assigned != null) playerColors[owner] = assigned
        if (owner != null) (saved["pvp"] as? java.lang.ref.WeakReference<*>)?.get()?.let {
            timers[owner] = PvpTimers(it)
        }
        val user = assigned ?: saved["user"] as? String
        val orientation = saved["orientation"] as? String
        board = Board(saved["game"] as? String ?: board.id, saved["fen"] as? String, user, orientation, end)
        lastTurnColor = saved["turn"] as? String
        lastMoves = (saved["moves"] as? List<*>)?.filterIsInstance<String>() ?: emptyList()
        lastUpdateAt = System.currentTimeMillis()
        BridgeAccess.boardColor = orientation ?: user
        publishSnapshot()
    }

    /** Called from the ChessFen constructor hook (secondary path). */
    fun onFen(fenObj: Any) = synchronized(lock) {
        if (board.end != null) return@synchronized
        BridgePublisher.noteTrigger("fen")
        try {
            val fen = extractFenFrom(fenObj) ?: return@synchronized
            if (fen == board.fen) return@synchronized
            val turn = fen.split(" ").getOrNull(1)?.lowercase()
            board = board.copy(fen = fen, rendered = false)
            lastTurnColor = turn
            lastUpdateAt = System.currentTimeMillis()
            publishSnapshot()
        } catch (t: Throwable) {
            MainHook.log("onFen failed: $t")
        }
    }

    private fun extractFenFrom(fenObj: Any): String? {
        // Preferred: the app's own full-FEN getter.
        try {
            val full = Reflect.callMethod(fenObj, fenGetter) as? String
            if (full != null && full.count { it == ' ' } >= 5) return full
        } catch (_: Throwable) { }
        val placement = Reflect.getObjectField(fenObj, "a") as? String ?: return null
        if (!placement.contains('/')) return null
        val turn = colorSymbol(Reflect.getObjectField(fenObj, "b") ?: return null)
        val castling = buildString {
            if (bool(fenObj, "c")) append('K')
            if (bool(fenObj, "d")) append('Q')
            if (bool(fenObj, "e")) append('k')
            if (bool(fenObj, "f")) append('q')
            if (isEmpty()) append('-')
        }
        val ep = (Reflect.getObjectField(fenObj, "g") as? String).orEmpty().ifEmpty { "-" }
        val half = Reflect.getIntField(fenObj, "h")
        val fullmove = Reflect.getIntField(fenObj, "i")
        return "$placement $turn $castling $ep $half $fullmove"
    }

    @Volatile private var lastRenderProcessAt: Long = 0

    /** Called with the board controller's current live state. */
    fun onRenderedState(owner: Any, state: Any): Boolean = synchronized(lock) {
        if (controller == null) return@synchronized onBoardSetup(owner, liveState = state)
        if (controller !== owner || board.end != null) return@synchronized false
        // Render polling can fire dozens of times per second on the UI thread, each
        // doing full reflection extraction. Throttle the heavy part: states change
        // far slower than frames (ctor path is unthrottled and covers new states).
        val now = System.nanoTime()
        // A constructor can have reported a tentative FEN after this very
        // state was rendered. The next live getter must undo it immediately.
        if (board.rendered && state === lastRenderedState && BridgeAccess.lastState === state &&
            now - lastRenderProcessAt < 200_000_000L) return@synchronized true
        lastRenderedState = state
        lastRenderProcessAt = now
        onGameState(state, "render") // re-publish: rendered state is authoritative for the UI
        board.end == null
    }

    /** The setup contains an explicit FEN, or defaults to startpos for an empty history. */
    private fun seedFromSetup(model: Any) {
        try {
            val history = Reflect.getObjectField(model, "b") as? List<*> ?: return
            val fen = Reflect.getObjectField(model, "a") as? String
                ?: if (history.isEmpty()) STARTPOS else return
            val parts = fen.split(' ')
            if (parts.size != 6 || parts[0].count { it == '/' } != 7) return
            val turn = parts[1].lowercase()
            if (turn != "w" && turn != "b") return
            val orientation = if (Reflect.getBooleanField(model, "c")) turn else if (turn == "w") "b" else "w"
            val user = controller?.let(playerColors::get) ?: orientation
            updatePosition(fen, user, orientation)
            lastTurnColor = turn
            lastMoves = moveUcis(history)
            lastUpdateAt = System.currentTimeMillis()
        } catch (t: Throwable) {
            MainHook.log("board setup position unavailable: $t")
        }
    }

    /** Called by ViewModelFallback when a FEN-shaped string is mined from kept-name classes. */
    fun acceptExternalFen(fen: String, game: String = gameId) = synchronized(lock) {
        if (game != gameId || !needsFallback() || fen == lastFen) return@synchronized
        BridgePublisher.noteTrigger("fb")
        board = board.copy(fen = fen, rendered = false)
        lastTurnColor = fen.split(" ").getOrNull(1)?.lowercase()
        lastUpdateAt = System.currentTimeMillis()
        publishSnapshot()
        MainHook.log("fen(fallback): $fen")
    }

    // ------------------------------------------------------------ extractors

    /** ChessGameState.a (fen: ChessFen) → full FEN string. Same extraction as [extractFenFrom]. */
    internal fun extractFen(state: Any): String? {
        val fenObj = Reflect.getObjectField(state, "a") ?: return null
        return extractFenFrom(fenObj)
    }

    private fun extractColor(state: Any, field: String): String? {
        return try {
            colorSymbol(Reflect.getObjectField(state, field) ?: return null)
        } catch (_: Throwable) { null }
    }

    private fun colorSymbol(colorObj: Any): String? = when ((colorObj as? Enum<*>)?.name) {
        "WHITE" -> "w"
        "BLACK" -> "b"
        else -> try {
            (Reflect.callMethod(colorObj, "getSymbol") as? String)?.lowercase()?.takeIf { it == "w" || it == "b" }
        } catch (_: Throwable) { null }
    }

    /** ChessGameState.f contains the moves in play order. */
    private fun extractMoves(state: Any): List<String> {
        return try {
            val list = Reflect.getObjectField(state, "f") as? List<*> ?: return emptyList()
            moveUcis(list)
        } catch (_: Throwable) { emptyList() }
    }

    private fun moveUcis(moves: List<*>): List<String> = try {
        historyReader.read(moves)
    } catch (_: Exception) {
        // Keep publishing the FEN when a host move class changes shape.
        emptyList()
    }

    private fun bool(obj: Any, field: String): Boolean = try {
        Reflect.getBooleanField(obj, field)
    } catch (_: Throwable) { false }

    companion object {
        private const val STARTPOS = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
    }
}

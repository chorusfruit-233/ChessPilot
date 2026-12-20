package io.github.a1175815821.chesspilot

import android.view.MotionEvent
import android.view.View
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Optional auto-play: executes Stockfish's move on the real board by dispatching
 * MotionEvent down/move/up on the Rive board view, running **inside** the Duolingo
 * process — no root-shell input injection needed.
 *
 * Coordinate mapping (CONFIRMED from bytecode, see docs/REVERSE_ENGINEERING.md):
 *   - `cl5.f(col: 1..8, row: 1..8)` maps a tap to a Square:
 *       WHITE: U(col-1, row-1)  → tap(1,1)=a1, tap(2,5)=e2   (row counted from rank 1)
 *       BLACK: U(8-col, 8-row)  → board is ROTATED 180°, not mirrored (a1 at top-right)
 *   - Therefore, screen position of square (file, rank):
 *       white: x = left + file*cell,            y = top + (7-(rank-1))*cell
 *       black: x = left + (7-file)*cell,        y = top + (rank-1)*cell
 *
 * For a promotion, wait for the native board to accept the destination, then
 * submit the requested piece through the picker callback.
 */
class AutoPlayer internal constructor(
    private val bridge: StateBridge, remap: Remap, loader: ClassLoader,
) {

    private val mainHandler = GenerationHandler(android.os.Looper.getMainLooper())
    private val liveState = remap.method(loader, "liveState")

    private data class PromotionAttempt(
        val request: TapRequest, val controller: Any, val view: View,
    ) {
        val previewAccepted = AtomicBoolean()
    }

    private val pendingPromotion = AtomicReference<PromotionAttempt?>()
    private val promotion = try {
        remap.promotionPicker(loader)?.also { picker ->
            HookRuntime.before(picker.choose, "promotion-choice") { chain ->
                val pending = pendingPromotion.get()
                if (pending != null && chain.thisObject === pending.controller) {
                    pendingPromotion.compareAndSet(pending, null)
                }
            }
            HookRuntime.after(picker.preview, "promotion-preview") { chain, _ ->
                val pending = pendingPromotion.get() ?: return@after
                val move = chain.getArg(0) ?: return@after
                if (chain.thisObject === pending.controller && chain.getArg(1) == true &&
                    picker.matchesPreview(move, pending.request.uci) && pending.previewAccepted.compareAndSet(false, true)
                ) {
                    // Run after the native tap handler has finished showing the picker.
                    mainHandler.post { HookRuntime.runIfActive { selectPromotion(picker, pending) } }
                }
            }
        }
    } catch (e: Exception) {
        MainHook.log("native promotion unavailable: $e")
        null
    }

    fun close() {
        mainHandler.close()
        cancelPending()
    }

    @Synchronized fun cancelPending() {
        gate.cancel()
        pendingPromotion.set(null)
        mainHandler.cancelPending()
    }
    private val rand = java.util.Random()

    companion object {
        const val DEFAULT_GAP_MS = 450L
        /** Max tap attempts per (fen, move). Bounded: a systematically-wrong geometry
         * must degrade to asking the user, never to an endless tap storm. */
        const val MAX_ATTEMPTS = 3
        private const val LAYOUT_RETRIES = 4
        private const val PROMOTION_RENDER_CHECKS = 12
        private const val PROMOTION_RENDER_INTERVAL_MS = 100L
        private val UCI_RE = Regex("[a-h][1-8][a-h][1-8][qrbn]?")

        /** Real UCI only (e2e4 / e7e8q): rejects engine markers like "(none)". */
        fun isLegalUci(u: String): Boolean = UCI_RE.matches(u)
    }

    private val gate = TapGate()

    @Synchronized
    fun performMove(uci: String, cmdFen: String, gameId: String?, gapMs: Long? = null) {
        val orientation = bridge.tapOrientation(gameId, cmdFen) ?: return
        if (!HookRuntime.active || !isLegalUci(uci)) return
        val request = TapRequest(
            uci, cmdFen, gameId, orientation == "b", (gapMs ?: DEFAULT_GAP_MS).coerceIn(150L, 1500L),
        )
        if (!gate.begin(request)) return
        mainHandler.cancelPending()
        pendingPromotion.set(null)
        if (request.promotes && promotion == null) {
            manual(request, "promotion")
            return
        }
        if (!mainHandler.post { startWhenReady(request) }) finish(request)
    }

    private fun View.ready() = isAttachedToWindow && isShown && hasWindowFocus() && width > 0 && height > 0

    /** A position can arrive before the board's first layout. Retry lookup
     * briefly, without consuming a gesture attempt or tapping a hidden view. */
    private fun startWhenReady(request: TapRequest, check: Int = 0) {
        if (!current(request)) return
        try {
            val view = if (check == 0 || check == LAYOUT_RETRIES) RiveViewFinder.ensure()
                else RiveViewFinder.bestRiveView()
            if (view == null || !view.ready()) {
                if (check < LAYOUT_RETRIES) {
                    mainHandler.postDelayed({ startWhenReady(request, check + 1) }, (check + 1) * 50L)
                } else manual(request)
                return
            }
            if (request.promotes && !canPreparePromotion(request.uci, request.fen)) {
                manual(request, "promotion")
                return
            }
            tapMove(view, request, request.gapMs)
        } catch (t: Throwable) {
            MainHook.log("autoplay start failed: $t")
            manual(request)
        }
    }

    private fun tapMove(view: View, request: TapRequest, gap: Long) {
        if (!current(request)) return
        if (!view.ready() || !onLivePosition(request) || !gate.takeAttempt(request)) {
            manual(request)
            return
        }
        val jittered = (gap * (0.8 + rand.nextDouble() * 0.4)).toLong()
        tapSquare(view, request.uci.take(2), request.flipped)
        mainHandler.postDelayed({
            try {
                if (!current(request)) return@postDelayed
                if (!view.ready() || !onLivePosition(request)) {
                    manual(request)
                    return@postDelayed
                }
                if (request.promotes) {
                    val controller = BridgeAccess.boardController ?: return@postDelayed manual(request)
                    if (!preparePicker(PromotionAttempt(request, controller, view))) return@postDelayed
                }
                if (!current(request)) return@postDelayed
                tapSquare(view, request.uci.substring(2, 4), request.flipped)
                if (current(request)) scheduleAppliedCheck(view, request, gap)
            } catch (t: Throwable) {
                MainHook.log("autoplay destination failed: $t")
                manual(request)
            }
        }, jittered)
    }

    @Synchronized private fun preparePicker(pending: PromotionAttempt): Boolean {
        if (!gate.current(pending.request)) return false
        pendingPromotion.set(pending)
        return true
    }

    /** A constructor snapshot can precede the host's actual position update. */
    private fun onLivePosition(request: TapRequest): Boolean {
        val owner = BridgeAccess.boardController ?: return false
        val state = liveState.invoke(owner) ?: return false
        return bridge.onRenderedState(owner, state) && bridge.extractFen(state) == request.fen && current(request)
    }

    private fun current(request: TapRequest): Boolean {
        val orientation = if (request.flipped) "b" else "w"
        if (gate.current(request) && HookRuntime.active &&
            bridge.tapOrientation(request.gameId, request.fen) == orientation
        ) return true
        finish(request)
        return false
    }

    @Synchronized private fun finish(request: TapRequest): Boolean {
        if (!gate.finish(request)) return false
        pendingPromotion.set(null)
        return true
    }

    private fun manual(request: TapRequest, code: String = "stuck") {
        if (current(request) && finish(request)) {
            BridgeClient.sendHelp(code, request.uci, request.gameId, request.fen)
        }
    }

    private fun canPreparePromotion(uci: String, fen: String): Boolean {
        val picker = promotion ?: return false
        val controller = BridgeAccess.boardController ?: return false
        val state = picker.readState(controller) ?: return false
        return bridge.extractFen(state) == fen && picker.canPrepare(state, uci)
    }

    private fun selectPromotion(
        picker: PromotionPicker, pending: PromotionAttempt, checksLeft: Int = PROMOTION_RENDER_CHECKS,
    ) {
        if (pendingPromotion.get() !== pending) return
        var waiting = false
        try {
            bridge.onPlayableBoard(pending.request.gameId, pending.request.fen) {
                if (BridgeAccess.boardController !== pending.controller ||
                    !pending.view.ready() || !current(pending.request)
                ) return@onPlayableBoard
                val state = picker.readState(pending.controller) ?: return@onPlayableBoard
                if (bridge.extractFen(state) != pending.request.fen) return@onPlayableBoard
                val pawn = picker.selectedPawnId(state, pending.request.uci) ?: return@onPlayableBoard
                val column = picker.displayColumn(pending.request.uci, pending.request.flipped)
                when (val menu = picker.menu.choice(pending.view, pawn, pending.request.uci[4], column)) {
                    is RivePromotionMenu.Choice.Legacy -> {
                        // Its own promotion callback clears pendingPromotion.
                        if (pendingPromotion.get() === pending) {
                            menu.select()
                            waiting = true
                        }
                    }
                    is RivePromotionMenu.Choice.DataBound -> {
                        if (pendingPromotion.compareAndSet(pending, null)) {
                            picker.select(pending.controller, pending.request.uci, pending.request.flipped) { piece ->
                                if (BridgeAccess.boardController === pending.controller &&
                                    bridge.gameId == pending.request.gameId && pending.view.isAttachedToWindow
                                ) menu.finish(piece)
                            }
                            MainHook.log("autoplay: completed native promotion ${pending.request.uci}")
                        }
                    }
                    null -> waiting = true
                }
            }
        } catch (e: Exception) {
            waiting = pendingPromotion.get() === pending
            if (!waiting || checksLeft == 1) MainHook.log("autoplay: native promotion unavailable: $e")
        }
        if (waiting && checksLeft > 1 && pendingPromotion.get() === pending) {
            // The board queues its Rive inputs after the model accepts the
            // destination. Allow the rendered menu to catch up while it is safe.
            mainHandler.postDelayed({
                HookRuntime.runIfActive { selectPromotion(picker, pending, checksLeft - 1) }
            }, PROMOTION_RENDER_INTERVAL_MS)
        }
    }

    /** A changed board retires the command. Only retry ordinary moves on a
     * verified, unchanged board. A promotion gets at most one pair of taps. */
    private fun scheduleAppliedCheck(view: View, request: TapRequest, gap: Long) {
        mainHandler.postDelayed({
            if (!current(request)) return@postDelayed
            try {
                if (request.promotes) manual(request, "promotion")
                else tapMove(view, request, (gap * 1.2).toLong())
            } catch (t: Throwable) {
                MainHook.log("autoplay verify failed: $t")
                manual(request)
            }
        }, gap + 1500)
    }

    /** Send a full tap gesture (DOWN → 2 MOVEs → UP) centered on `squareName`. */
    private fun tapSquare(view: View, squareName: String, flipped: Boolean) {
        val file = squareName[0] - 'a'
        val rank = squareName[1] - '1'
        tapSquareAt(view, file, rank, flipped)
    }

    private fun tapSquareAt(view: View, file: Int, rank: Int, flipped: Boolean) {
        val (bx, by) = squareToScreen(view, file, rank, flipped)
        // Humanize: land slightly off-center (±8% of a cell) instead of pixel-perfect.
        val cell = minOf(view.width, view.height).toFloat() / 8f
        val x = bx + (rand.nextFloat() - 0.5f) * 0.16f * cell
        val y = by + (rand.nextFloat() - 0.5f) * 0.16f * cell
        tapViewAt(view, x, y)
    }

    /**
     * Send a full tap gesture (DOWN → 2 MOVEs → UP) at target-local coordinates.
     * Must be local, not screen-absolute (see [squareToScreen]): the framework
     * only translates coordinates when descending a hierarchy.
     */
    private fun tapViewAt(target: View, x: Float, y: Float) {
        val press = 150L + rand.nextInt(80)
        val downTime = android.os.SystemClock.uptimeMillis()
        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = 1f
            size = 1f
        })
        fun dispatch(action: Int, elapsed: Long) {
            val event = MotionEvent.obtain(downTime, downTime + elapsed, action, 1, props, coords,
                0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
            try {
                target.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }
        dispatch(MotionEvent.ACTION_DOWN, 0)
        dispatch(MotionEvent.ACTION_MOVE, press / 3)
        dispatch(MotionEvent.ACTION_MOVE, 2 * press / 3)
        dispatch(MotionEvent.ACTION_UP, press)
    }

    /**
     * Square (file 0-7, rank 0-7 from white's side) → VIEW-LOCAL coordinates.
     * White: a1 bottom-left. Black: board rotated 180°.
     *
     * Must be local, not screen-absolute: View.dispatchTouchEvent consumes the event
     * as-is (the framework only translates coordinates when descending a hierarchy).
     * Passing screen coords to a view at (0,650) shifted every tap ~5 ranks down —
     * out of bounds, accepted (true) but ignored. That silently disabled autoplay.
     */
    private fun squareToScreen(view: View, file: Int, rank: Int, flipped: Boolean): Pair<Float, Float> {
        val boardSize = minOf(view.width, view.height).toFloat()
        val left = (view.width - boardSize) / 2f
        val top = (view.height - boardSize) / 2f
        val cell = boardSize / 8f

        val col = if (flipped) 7 - file else file
        val rowFromTop = if (flipped) rank else 7 - rank
        return (left + col * cell + cell / 2f) to (top + rowFromTop * cell + cell / 2f)
    }
}

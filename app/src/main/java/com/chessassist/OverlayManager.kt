package com.chessassist

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.chessassist.engine.ChessMath
import com.chessassist.engine.EngineLoop
import com.chessassist.ui.Ui
import java.lang.ref.WeakReference
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The foreground service owns one small model. Attach a view only while
 * permitted and outside the control screen. Keep the last update even when
 * Android has not yet granted overlay permission. Never retain an Activity.
 */
object OverlayManager {
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var latest = Banner()
    private var scheduled = false
    private var owner: WeakReference<Session>? = null
    private var controls = 0
    @Volatile private var spinning = false

    private data class Banner(
        val title: String = "ChessPilot",
        val detail: String = "等待对局…",
        val color: Int = Ui.T2,
        val automatic: Boolean = false,
        val canPlay: Boolean = false,
        val thinking: Boolean = false,
    )

    /** Main-thread lifecycle callbacks. More than one activity can be started
     * during a rotation or when the user opens a notification in split screen. */
    fun controlStarted() {
        controls++
        owner?.get()?.reconcile()
    }

    fun controlStopped() {
        controls = (controls - 1).coerceAtLeast(0)
        owner?.get()?.reconcile()
    }

    // The service owns the window, including its display context. No static
    // reference should keep either alive after the service has gone away.
    class Session {
        private lateinit var app: Context
        private var window: BannerWindow? = null

        fun start(context: Context) {
            app = context.applicationContext
            synchronized(lock) { owner = WeakReference(this) }
            reconcile()
        }

        fun release() {
            synchronized(lock) {
                if (owner?.get() === this) {
                    owner = null
                    latest = Banner()
                    scheduled = false
                    main.removeCallbacks(render)
                }
            }
            detach()
        }

        internal fun reconcile() {
            if (controls > 0 || !Settings.canDrawOverlays(app)) {
                detach()
                return
            }
            if (window != null) return
            try {
                val context = if (Build.VERSION.SDK_INT >= 30) {
                    val display = app.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
                        ?: return
                    app.createDisplayContext(display).createWindowContext(LayoutParams.TYPE_APPLICATION_OVERLAY, null)
                } else app
                val created = BannerWindow(context)
                val current = synchronized(lock) { latest }
                created.bind(current)
                created.show()
                window = created
                spinning = current.thinking
            } catch (e: RuntimeException) {
                android.util.Log.w("ChessPilot", "Could not attach overlay", e)
            }
        }

        private fun detach() {
            window?.dismiss()
            window = null
            spinning = false
        }

        internal fun refresh() {
            val visible = window ?: return
            val current = synchronized(lock) { latest }
            visible.bind(current)
            spinning = current.thinking
        }
    }

    private val render = Runnable {
        val session = synchronized(lock) {
            scheduled = false
            owner?.get()
        }
        session?.refresh()
    }

    // Ordering is supplied by the engine's position gate. Coalesce rapid
    // transitions instead of guessing which update is newer from its title.
    private fun publish(banner: Banner) = synchronized(lock) {
        if (owner?.get() == null) return@synchronized
        latest = banner
        if (!scheduled) scheduled = main.post(render)
    }

    fun showStatus(title: String, detail: String = "") = publish(Banner(title, detail))

    fun showThinking(autoplay: Boolean) = publish(Banner(
        if (autoplay) "自动走棋中…" else "正在思考…",
        "正在计算…", automatic = autoplay, thinking = true,
    ))

    fun showBestMove(
        uci: String, fen: String, scoreCp: Int? = null,
        autoplay: Boolean = false, userColor: String? = null,
        depth: Int = 0, ponderHit: Boolean = false,
    ) {
        val stm = fen.substringAfter(' ', "").take(1)
        val rate = ChessMath.userWinRate01(scoreCp, stm, userColor)
        val detail = buildString {
            if (ponderHit) append("预测命中 · ")
            if (depth > 0) append("深度$depth · ")
            append(ChessMath.formatWinRate(scoreCp, stm, userColor))
        }
        publish(Banner(
            if (autoplay) "自动走棋中：$uci" else "推荐：$uci",
            detail, ChessMath.winRateColor(rate), automatic = autoplay,
            canPlay = !autoplay && userColor != null && userColor.equals(stm, ignoreCase = true),
        ))
    }

    fun isSpinning() = spinning

    private class BannerWindow(context: Context) {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private val wm = requireNotNull(context.getSystemService(WindowManager::class.java))
        private val prefs = context.getSharedPreferences("chessassist", Context.MODE_PRIVATE)
        private val metrics = context.resources.displayMetrics
        private fun dp(size: Int) = (size * metrics.density).roundToInt()
        private fun pill(color: Int, radius: Int) = GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
        }
        private fun Context.label(size: Float, color: Int, lines: Int) = TextView(this).apply {
            textSize = size
            setTextColor(color)
            maxLines = lines
            ellipsize = TextUtils.TruncateAt.END
        }

        private val layout = LayoutParams(
            LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, LayoutParams.TYPE_APPLICATION_OVERLAY,
            LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT,
        ).apply {
            val fallback = if (prefs.contains("overlay_x")) Gravity.START else Gravity.CENTER_HORIZONTAL
            gravity = prefs.getInt("overlay_gravity", Gravity.TOP or fallback)
            x = prefs.getInt("overlay_x", 0)
            y = prefs.getInt("overlay_y", 0)
        }
        private val background = pill(Color.parseColor("#F0141A22"), 20)
        private val badgeBg = pill(Ui.GOLD, 6)
        private val badge = context.label(11f, Color.WHITE, 1).apply {
            background = badgeBg
            setPadding(dp(7), dp(2), dp(7), dp(2))
            paint.isFakeBoldText = true
        }
        private val spinner = SpinView(context)
        private val title = context.label(16f, Ui.T1, 2).apply { paint.isFakeBoldText = true }
        private val detail = context.label(13f, Ui.T2, 4)
        private val enabledBg = pill(Ui.GOLD, 20)
        private val disabledBg = pill(Ui.TRACK, 20)
        private val play = Button(context).apply {
            textSize = 13f
            minimumWidth = dp(64)
            minWidth = dp(64)
            minimumHeight = dp(40)
            minHeight = dp(40)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            setOnClickListener { EngineLoop.playPendingBestmove() }
        }
        private val root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = this@BannerWindow.background
            setPadding(dp(12), dp(9), dp(10), dp(9))
            val wrap = LayoutParams.WRAP_CONTENT
            addView(badge, LinearLayout.LayoutParams(wrap, wrap).apply { marginEnd = dp(8) })
            addView(spinner, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) })
            val labels = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(title)
                addView(detail)
            }
            addView(labels, LinearLayout.LayoutParams(wrap, wrap, 1f))
            addView(play, LinearLayout.LayoutParams(wrap, wrap).apply { marginStart = dp(10) })
            setOnTouchListener(Drag())
        }

        fun show() {
            wm.addView(root, layout)
            if (ValueAnimator.areAnimatorsEnabled()) {
                root.alpha = 0f
                root.translationY = -dp(8).toFloat()
                root.animate().alpha(1f).translationY(0f).setDuration(180).start()
            }
        }

        fun dismiss() {
            root.animate().cancel()
            try { wm.removeViewImmediate(root) } catch (_: IllegalArgumentException) { }
        }

        fun bind(state: Banner) {
            val remote = EngineLoop.lastBackendUsed == "远程" && BridgeSettings.backend != BridgeSettings.BACKEND_LOCAL
            val boosted = remote || BridgeSettings.berserk
            val accent = if (remote) ChessMath.C_WIN else Color.rgb(255, 87, 34)
            if (boosted) {
                badge.text = if (remote) "算力" else "狂暴"
                badge.setTextColor(if (remote) Ui.BG else Color.WHITE)
                badgeBg.setColor(accent)
            }
            badge.visibility = if (boosted) View.VISIBLE else View.GONE
            background.setStroke(dp(if (boosted) 2 else 1).coerceAtLeast(1), if (boosted) accent else Ui.LINE)
            title.text = state.title
            detail.text = state.detail
            detail.setTextColor(state.color)
            detail.visibility = if (state.detail.isEmpty()) View.GONE else View.VISIBLE
            spinner.visibility = if (state.thinking) View.VISIBLE else View.GONE
            play.isEnabled = state.canPlay
            play.text = if (state.automatic) "自动" else "走棋"
            play.paint.isFakeBoldText = state.canPlay
            play.setTextColor(if (state.canPlay) Ui.ON_GOLD else Ui.T3)
            play.background = if (state.canPlay) enabledBg else disabledBg
        }

        /** Consume DOWN on the banner body to receive subsequent MOVE events.
         * Child buttons keep their own gesture. Clamp before saving offsets. */
        private inner class Drag : View.OnTouchListener {
            private val origin = IntArray(2)
            private var downX = 0f
            private var downY = 0f
            private var baseX = 0
            private var baseY = 0
            private var dragging = false

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX
                        downY = event.rawY
                        baseX = layout.x
                        baseY = layout.y
                        v.getLocationOnScreen(origin)
                        dragging = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - downX).roundToInt()
                        val dy = (event.rawY - downY).roundToInt()
                        if (!dragging && abs(dx) <= slop && abs(dy) <= slop) return true
                        dragging = true
                        layout.x = baseX + dx.coerceIn(-origin[0],
                            (metrics.widthPixels - v.width).coerceAtLeast(0) - origin[0])
                        layout.y = baseY + dy.coerceIn(-origin[1],
                            (metrics.heightPixels - v.height).coerceAtLeast(0) - origin[1])
                        if (v.isAttachedToWindow) {
                            try { wm.updateViewLayout(v, layout) } catch (_: IllegalArgumentException) { }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (dragging) {
                            prefs.edit().putInt("overlay_x", layout.x).putInt("overlay_y", layout.y)
                                .putInt("overlay_gravity", layout.gravity).apply()
                        } else if (event.actionMasked == MotionEvent.ACTION_UP) v.performClick()
                        dragging = false
                    }
                }
                return true
            }
        }
    }

    /** Draw only while visible. No reflective animator, timer or per-frame allocation. */
    private class SpinView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Ui.GOLD
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 3f * resources.displayMetrics.density
        }
        private val rect = RectF()
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            val pad = paint.strokeWidth
            rect.set(pad, pad, w - pad, h - pad)
        }

        override fun onDraw(canvas: Canvas) {
            val angle = (SystemClock.uptimeMillis() % 1000) * 0.36f
            canvas.drawArc(rect, angle, 270f, false, paint)
            if (isShown && ValueAnimator.areAnimatorsEnabled()) postInvalidateOnAnimation()
        }
    }
}

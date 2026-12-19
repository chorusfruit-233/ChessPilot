package com.chessassist

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowInsets
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.chessassist.engine.ChessMath
import com.chessassist.engine.EngineLoop
import com.chessassist.ui.FenBoardView
import com.chessassist.ui.Ui

/**
 * 控制页（设计系统 v1.0，见 docs/design/DESIGN_SYSTEM.md）。
 *
 * 信息层级：对局雷达卡（状态/最佳招法/胜率/FEN 小棋盘）→ 连接与引擎状态（KV）
 * → 快捷操作 → 功能设置（三开关，默认展开）→ 高级设置（折叠）→ 最近事件（折叠）。
 * 纯 framework 控件，无新增依赖。状态每秒刷新，无需 adb 即可看清运行状态。
 *
 * 业务行为与旧版一致：四项滑杆映射、开关持久化、后端切换重启引擎、
 * 通知权限请求、onResume 全量同步、控制页可见时隐藏悬浮窗。
 */
class MainActivity : Activity() {

    // 对局雷达卡
    private lateinit var dotTv: TextView
    private lateinit var stateLabel: TextView
    private lateinit var modeBadge: TextView
    private lateinit var moveCap: TextView
    private lateinit var bestMoveTv: TextView
    private lateinit var winRateTv: TextView
    private lateinit var winBar: Ui.WinBar
    private lateinit var bestSub: TextView
    private lateinit var forecast: TextView
    private lateinit var board: FenBoardView
    private var pulseAnim: ObjectAnimator? = null

    // KV 状态卡
    private lateinit var details: Ui.Section
    private lateinit var kvPerformance: TextView
    private lateinit var kvResponse: TextView
    private lateinit var kvHook: TextView
    private lateinit var kvModule: TextView
    private lateinit var kvNnue: TextView
    private lateinit var kvEngine: TextView
    private lateinit var kvBackend: TextView
    private lateinit var kvFen: TextView
    private lateinit var kvUserColor: TextView
    private lateinit var kvThink: TextView
    private lateinit var kvAuto: TextView
    private lateinit var kvPonder: TextView
    private lateinit var kvHeartbeat: TextView
    private lateinit var errorRow: LinearLayout
    private lateinit var errorValue: TextView

    // 操作与设置
    private lateinit var toggleBtn: Button
    private lateinit var reloadBtn: Button
    private lateinit var overlayBtn: Button
    private var toggleRunning: Boolean? = null
    private var lastBadge = ""
    private var lastEvents: List<String>? = null
    private var lastSnapshot: EngineLoop.StatusSnapshot? = null
    private var lastModuleStatus = ""
    private var lastReloadBusy = false
    private var restoringSettings = false
    private var settingsDirty = false
    private val persistSettings = Runnable {
        if (settingsDirty) BridgeSettings.save(this)
        settingsDirty = false
    }
    private lateinit var funcSection: Ui.Section
    private lateinit var autoRow: Ui.SwitchRow
    private lateinit var berserkRow: Ui.SwitchRow
    private lateinit var ponderRow: Ui.SwitchRow
    private lateinit var ponderDepthRow: Ui.SliderRow
    private lateinit var ponderTimeRow: Ui.SliderRow
    private lateinit var advSection: Ui.Section
    private lateinit var timeRow: Ui.SliderRow
    private lateinit var depthRow: Ui.SliderRow
    private lateinit var speedRow: Ui.SliderRow
    private lateinit var backendSeg: Ui.Segmented
    private lateinit var hostInput: EditText
    private lateinit var portInput: EditText
    private lateinit var remoteTimeRow: Ui.SliderRow
    private lateinit var remoteDepthRow: Ui.SliderRow
    private lateinit var testBtn: Button
    private lateinit var eventsSection: Ui.Section
    private lateinit var eventsText: TextView
    private lateinit var eventsScroll: ScrollView

    private val ui = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            val snapshot = EngineLoop.snapshot()
            val module = ModuleConnection.status
            val busy = ModuleConnection.busy
            if (snapshot != lastSnapshot || module != lastModuleStatus || busy != lastReloadBusy) {
                renderStatus(snapshot)
                lastSnapshot = snapshot
                lastModuleStatus = module
                lastReloadBusy = busy
            }
            val events = EngineLoop.recentEvents()
            eventsSection.preview.showText(events.lastOrNull() ?: "暂无事件")
            if (eventsSection.open && events != lastEvents) {
                val follow = lastEvents == null || !eventsScroll.canScrollVertically(1)
                eventsText.showText(if (events.isEmpty()) "暂无事件" else events.joinToString("\n"))
                if (follow) eventsScroll.post { eventsScroll.fullScroll(View.FOCUS_DOWN) }
                lastEvents = events
            }
            ui.postDelayed(this, if (snapshot.searching || busy) 400L else 1000L)
        }
    }

    private fun TextView.showText(value: String) {
        if (!TextUtils.equals(text, value)) text = value
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BridgeSettings.load(this)

        fun dp(v: Int): Int = Ui.dp(this, v.toFloat())
        val pad = dp(16)

        val content = object : LinearLayout(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val available = MeasureSpec.getSize(widthMeasureSpec)
                val width = minOf(available, dp(560))
                super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightMeasureSpec)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        // ================= Header =================
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(4), dp(2), dp(14))
        }
        header.addView(TextView(this).apply {
            text = "♞"
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(Ui.ON_GOLD)
            background = GradientDrawable().apply {
                setColor(Ui.GOLD)
                cornerRadius = dp(12).toFloat()
            }
        }, LinearLayout.LayoutParams(dp(40), dp(40)))
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        titleCol.addView(TextView(this).apply {
            setText(R.string.app_name)
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Ui.T1)
        })
        titleCol.addView(Ui.caption(this, "多邻国国际象棋助手"))
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        try {
            val vn = packageManager.getPackageInfo(packageName, 0).versionName ?: ""
            if (vn.isNotEmpty()) {
                header.addView(TextView(this).apply {
                    text = getString(R.string.version, vn)
                    textSize = 11f
                    typeface = Typeface.MONOSPACE
                    setTextColor(Ui.GOLD)
                    background = GradientDrawable().apply {
                        setColor(Ui.GOLD_DIM)
                        cornerRadius = dp(8).toFloat()
                    }
                    setPadding(dp(8), dp(3), dp(8), dp(3))
                })
            }
        } catch (_: Throwable) {
        }
        content.addView(header)

        // ================= 对局雷达卡 =================
        val hero = Ui.card(this)
        val stateRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        dotTv = TextView(this).apply {
            text = "●"
            textSize = 13f
            setTextColor(Ui.T3)
        }
        stateRow.addView(dotTv)
        stateLabel = TextView(this).apply {
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Ui.T1)
            setPadding(dp(8), 0, 0, 0)
        }
        stateRow.addView(stateLabel)
        stateRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        modeBadge = TextView(this).apply {
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(7), dp(2), dp(7), dp(2))
            visibility = View.GONE
        }
        stateRow.addView(modeBadge)
        hero.addView(stateRow)

        val heroMid = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val heroLeft = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        moveCap = Ui.caption(this, "最佳招法")
        heroLeft.addView(moveCap)
        bestMoveTv = TextView(this).apply {
            textSize = 27f
            maxLines = 1
            setAutoSizeTextTypeUniformWithConfiguration(16, 27, 1, TypedValue.COMPLEX_UNIT_SP)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(Ui.T1)
        }
        heroLeft.addView(bestMoveTv)
        winRateTv = TextView(this).apply {
            textSize = 13f
            setTextColor(Ui.T2)
        }
        heroLeft.addView(winRateTv)
        winBar = Ui.WinBar(this)
        heroLeft.addView(winBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(5)
        ).apply { topMargin = dp(8) })
        bestSub = Ui.mono(this, "", 11f).apply { setTextColor(Ui.T3) }
        heroLeft.addView(bestSub, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(7) })
        heroMid.addView(heroLeft, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        board = FenBoardView(this).apply { setOnClickListener { showBoard() } }
        heroMid.addView(board, LinearLayout.LayoutParams(dp(112), dp(112)).apply {
            marginStart = dp(14)
        })
        hero.addView(heroMid, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) })
        forecast = Ui.caption(this).apply {
            setTextColor(Ui.GOLD)
            visibility = View.GONE
        }
        hero.addView(forecast, topMargin(dp(10)))
        content.addView(hero, bottomMargin(dp(12)))

        // ================= 连接与引擎状态卡 =================
        details = Ui.section(this, "连接与诊断", openDefault = false)
        val kvCard = details.body
        fun kv(label: String, mono: Boolean = false): TextView {
            val row = Ui.kvRow(this, label)
            if (mono) {
                row.value.typeface = Typeface.MONOSPACE
                row.value.setSingleLine(true)
                row.value.ellipsize = TextUtils.TruncateAt.END
            }
            if (kvCard.childCount > 0) kvCard.addView(Ui.hairline(this))
            kvCard.addView(row.root)
            return row.value
        }
        kvHook = kv("Hook 连接")
        kvModule = kv("模块状态")
        kvNnue = kv("NNUE")
        kvEngine = kv("引擎配置")
        kvPerformance = kv("上次搜索")
        kvResponse = kv("上次响应")
        kvBackend = kv("算力后端")
        kvFen = kv("当前局面", mono = true)
        kvUserColor = kv("执棋颜色")
        kvThink = kv("思考设置")
        kvAuto = kv("自动走棋")
        kvPonder = kv("极限思考")
        kvHeartbeat = kv("最近棋盘")
        errorRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Ui.DANGER_DIM)
                cornerRadius = dp(8).toFloat()
            }
            setPadding(dp(9), dp(7), dp(9), dp(7))
            visibility = View.GONE
        }
        errorRow.addView(TextView(this).apply {
            text = "最近错误"
            textSize = 12f
            setTextColor(Ui.DANGER)
        }, LinearLayout.LayoutParams(dp(88), ViewGroup.LayoutParams.WRAP_CONTENT))
        errorValue = TextView(this).apply {
            textSize = 13f
            setTextColor(Ui.DANGER)
        }
        errorRow.addView(errorValue, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        kvCard.addView(errorRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })
        kvFen.setOnClickListener { copyFen(EngineLoop.snapshot().fen) }

        // ================= 快捷操作 =================
        toggleBtn = Ui.primaryButton(this)
        toggleBtn.setOnClickListener { onToggleService() }
        content.addView(toggleBtn)
        val quickRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val openDuo = Ui.secondaryButton(this).apply {
            text = "打开多邻国"
            setOnClickListener { openDuolingo() }
        }
        overlayBtn = Ui.secondaryButton(this).apply {
            text = "悬浮窗授权"
            setOnClickListener {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                } catch (_: ActivityNotFoundException) {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }
            }
        }
        quickRow.addView(openDuo, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        quickRow.addView(overlayBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(10)
        })
        content.addView(quickRow, topMargin(dp(10)))
        reloadBtn = Ui.secondaryButton(this).apply {
            text = "热重载多邻国模块"
            setOnClickListener {
                ModuleConnection.reloadUpdatedModule()
                renderStatus(EngineLoop.snapshot())
            }
        }
        kvCard.addView(reloadBtn, topMargin(dp(12)))
        kvCard.addView(Ui.secondaryButton(this).apply {
            text = "复制诊断信息"
            setOnClickListener { copyDiagnostics() }
        }, topMargin(dp(8)))
        kvCard.addView(Ui.caption(this, "包含棋盘、搜索数据和最近事件，复制后可自行检查。"), topMargin(dp(8)))
        content.addView(details.card, topMargin(dp(14)))
        content.addView(View(this), LinearLayout.LayoutParams(1, dp(12)))

        // ================= 功能设置（默认展开） =================
        funcSection = Ui.section(this, "功能设置", openDefault = true)
        autoRow = Ui.switchRow(this, "自动走棋", "按推荐招法落子，请遵守对局规则",
            BridgeSettings.autoPlayEnabled) { on ->
            if (restoringSettings) return@switchRow
            BridgeSettings.autoPlayEnabled = on
            if (!on) EngineLoop.cancelAutoplay()
            BridgeSettings.save(this@MainActivity)
            autoRow.captionTv.setTextColor(if (on) ChessMath.C_MID else Ui.T3)
            syncFuncPreview()
        }
        autoRow.captionTv.setTextColor(if (BridgeSettings.autoPlayEnabled) ChessMath.C_MID else Ui.T3)
        funcSection.body.addView(autoRow.root)
        funcSection.body.addView(Ui.hairline(this))
        berserkRow = Ui.switchRow(this, "狂暴模式", "增加本地线程和缓存，耗电量更高",
            BridgeSettings.berserk) { on ->
            if (restoringSettings) return@switchRow
            BridgeSettings.berserk = on
            BridgeSettings.save(this@MainActivity)
            // Live-apply: the loop recreates the engine same-generation.
            EngineLoop.restartEngine(if (on) "狂暴开" else "狂暴关")
            syncFuncPreview()
            try { renderStatus(EngineLoop.snapshot()) } catch (_: Throwable) {}
        }
        funcSection.body.addView(berserkRow.root)
        funcSection.body.addView(Ui.hairline(this))
        ponderRow = Ui.switchRow(this, "极限思考", "对手思考时预先搜索，命中后复用完整结果",
            BridgeSettings.ponderEnabled) { on ->
            if (restoringSettings) return@switchRow
            BridgeSettings.ponderEnabled = on
            BridgeSettings.save(this@MainActivity)
            // No engine restart: the loop reads the flag live every iteration.
            syncFuncPreview()
            syncPonderControls()
            try { renderStatus(EngineLoop.snapshot()) } catch (_: Throwable) {}
        }
        funcSection.body.addView(ponderRow.root)
        val limits = BridgeSettings.ponderLimits
        ponderDepthRow = Ui.sliderRow(this, "极限思考固定深度", PonderLimits.MAX_DEPTH, limits.depth) { savePonderLimits() }
        funcSection.body.addView(ponderDepthRow.root)
        ponderTimeRow = Ui.sliderRow(this, "极限思考时间", PonderLimits.TIME_STEPS - 1,
            (limits.movetimeMs / PonderLimits.TIME_STEP_MS).toInt() - 1) { savePonderLimits() }
        funcSection.body.addView(ponderTimeRow.root)
        syncPonderControls()
        content.addView(funcSection.card, bottomMargin(dp(12)))

        // ================= 高级设置（折叠） =================
        advSection = Ui.section(this, "高级设置", openDefault = false)
        timeRow = Ui.sliderRow(this, "思考时间", 29,
            ((BridgeSettings.movetimeMs / 100).toInt() - 1).coerceIn(0, 29)) { refreshSettings() }
        advSection.body.addView(timeRow.root)
        depthRow = Ui.sliderRow(this, "固定深度", 30,
            BridgeSettings.searchDepth.coerceIn(0, 30)) { refreshSettings() }
        advSection.body.addView(depthRow.root)
        speedRow = Ui.sliderRow(this, "走棋间隔", 27,
            ((BridgeSettings.autoPlayDelayMs - 150) / 50).toInt().coerceIn(0, 27)) { refreshSettings() }
        advSection.body.addView(speedRow.root)
        advSection.body.addView(Ui.hairline(this), topMargin(dp(8)))
        advSection.body.addView(TextView(this).apply {
            text = "算力后端"
            textSize = 14f
            setTextColor(Ui.T1)
        }, topMargin(dp(12)))
        val backendValues = listOf(
            BridgeSettings.BACKEND_LOCAL,
            BridgeSettings.BACKEND_AUTO,
            BridgeSettings.BACKEND_REMOTE,
        )
        val backendLabels = listOf("本地", "自动", "远程电脑")
        backendSeg = Ui.segmented(this, backendLabels) { i ->
            BridgeSettings.backend = backendValues[i]
            BridgeSettings.save(this@MainActivity)
            // Re-resolve engines through the new policy (also lifts any remote
            // quarantine). 1~2 s gap, game untouched.
            EngineLoop.restartEngine("后端切换到${backendLabels[i]}")
            syncAdvPreview()
            try { renderStatus(EngineLoop.snapshot()) } catch (_: Throwable) {}
        }
        advSection.body.addView(backendSeg.root, topMargin(dp(6)))

        val inputRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        hostInput = Ui.input(this, "电脑IP，如 192.168.1.5", numeric = false).apply {
            setText(BridgeSettings.pcHost)
            addTextChangedListener(saveOnType { s ->
                BridgeSettings.pcHost = s.trim().take(64)
            })
        }
        inputRow.addView(hostInput, LinearLayout.LayoutParams(0, dp(42), 1.6f))
        portInput = Ui.input(this, "端口 41718", numeric = true).apply {
            // The PC endpoint uses ASCII digits even with a different device locale.
            setText(String.format(java.util.Locale.ROOT, "%d", BridgeSettings.pcPort))
            addTextChangedListener(saveOnType { s ->
                BridgeSettings.pcPort = s.toIntOrNull()?.coerceIn(1, 65535) ?: 41718
            })
        }
        inputRow.addView(portInput, LinearLayout.LayoutParams(0, dp(42), 1f).apply {
            marginStart = dp(10)
        })
        advSection.body.addView(inputRow, topMargin(dp(12)))

        remoteTimeRow = Ui.sliderRow(this, "远程思考时间", 19,
            ((BridgeSettings.remoteMovetimeMs / 500).toInt() - 1).coerceIn(0, 19)) { refreshSettings() }
        advSection.body.addView(remoteTimeRow.root)
        remoteDepthRow = Ui.sliderRow(this, "远程固定深度", 40,
            BridgeSettings.remoteDepth.coerceIn(0, 40)) { refreshSettings() }
        advSection.body.addView(remoteDepthRow.root)

        testBtn = Ui.secondaryButton(this).apply {
            text = "测试远程连接"
            setOnClickListener {
                val host = hostInput.text.toString().trim()
                val port = portInput.text.toString().toIntOrNull()
                if (host.isEmpty() || host.length > 64 || host.any(Char::isWhitespace)) {
                    hostInput.error = "请输入电脑的局域网 IP 或主机名"
                    hostInput.requestFocus()
                    return@setOnClickListener
                }
                if (port == null || port !in 1..65535) {
                    portInput.error = "请输入 1 到 65535 之间的端口"
                    portInput.requestFocus()
                    return@setOnClickListener
                }
                saveHostPort()
                isEnabled = false
                text = "正在测试连接…"
                Thread {
                    val msg = EngineLoop.testRemote()
                    // Success means the new host/port works: re-resolve now so it
                    // takes effect without waiting for a new game.
                    ui.post {
                        if (isFinishing || isDestroyed) return@post
                        isEnabled = true
                        text = "测试远程连接"
                        if (host != BridgeSettings.pcHost || port != BridgeSettings.pcPort) return@post
                        if (msg.startsWith("远程可用") && BridgeSettings.backend != BridgeSettings.BACKEND_LOCAL) {
                            EngineLoop.restartEngine("远程连通性确认")
                        }
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                        try { renderStatus(EngineLoop.snapshot()) } catch (_: Throwable) {}
                    }
                }.start()
            }
        }
        advSection.body.addView(testBtn, topMargin(dp(10)))
        advSection.body.addView(Ui.caption(
            this,
            "自动模式优先连接电脑，断线后本局改用手机，下局重连。固定深度开启时，思考时间不生效。走棋间隔对两端都有效。"
        ), topMargin(dp(10)))
        content.addView(advSection.card, bottomMargin(dp(12)))

        // ================= 最近事件（折叠） =================
        eventsSection = Ui.section(this, "最近事件", openDefault = false)
        eventsScroll = ScrollView(this).apply { isNestedScrollingEnabled = true }
        eventsText = TextView(this).apply {
            text = "暂无事件"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Ui.T2)
            setLineSpacing(0f, 1.35f)
        }
        eventsScroll.addView(eventsText)
        eventsScroll.background = GradientDrawable().apply {
            setColor(Ui.INSET)
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), Ui.LINE)
        }
        eventsScroll.setPadding(dp(12), dp(10), dp(12), dp(10))
        eventsSection.body.addView(eventsScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(200)
        ))
        content.addView(eventsSection.card, bottomMargin(dp(4)))

        // ================= 脚注 =================
        content.addView(TextView(this).apply {
            setText(R.string.footer)
            textSize = 11f
            setTextColor(Ui.T3)
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.6f)
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) })

        // 宽屏适配：内容列 max 560dp 居中（设计规范 §3）
        val frame = FrameLayout(this)
        frame.addView(content, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL
        ))
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Ui.BG)
            addView(frame)
        }
        // Android 15+ lays the window behind system bars. Include the
        // keyboard so the last setting remains reachable on a narrow screen.
        if (Build.VERSION.SDK_INT >= 35) {
            scroll.setOnApplyWindowInsetsListener { view, insets ->
                val mask = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
                val safe = insets.getInsets(mask)
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
                insets
            }
        }
        setContentView(scroll)

        syncFuncPreview()
        refreshSettings()
    }

    private fun bottomMargin(px: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = px }

    private fun topMargin(px: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = px }

    // ================= 状态渲染 =================

    private fun renderStatus(s: EngineLoop.StatusSnapshot) {
        dotTv.setTextColor(s.engineColor)
        setPulse(s.searching || EngineLoop.engineState == EngineLoop.STATE_STARTING)
        stateLabel.showText(if (s.serviceRunning && s.engineLabel == "待机") "服务已启动" else s.engineLabel)
        val remote = s.serviceRunning && s.nnue != "-" && EngineLoop.lastBackendUsed == "远程"
        val badge = when {
            remote -> "远程电脑"
            s.nnue == "-" && BridgeSettings.backend != BridgeSettings.BACKEND_LOCAL -> BridgeSettings.backendShort()
            BridgeSettings.berserk -> "本地 · 狂暴"
            else -> "本地"
        }
        if (badge != lastBadge) {
            modeBadge.text = badge
            modeBadge.setTextColor(if (remote) ChessMath.C_WIN else Ui.GOLD)
            modeBadge.background = GradientDrawable().apply {
                setColor(if (remote) 0x2200E676 else Ui.GOLD_DIM)
                cornerRadius = Ui.dp(this@MainActivity, 7f).toFloat()
            }
            modeBadge.visibility = View.VISIBLE
            lastBadge = badge
        }
        val hasBoard = s.fen != "-"
        val turn = s.fen.substringAfter(' ', "").firstOrNull()?.toString()
        val side = when (s.userColor) {
            "b" -> "执黑"
            "w" -> "执白"
            else -> "颜色待确认"
        }
        val ourTurn = s.userColor != null && s.userColor == turn
        val opponent = hasBoard && s.userColor != null && !ourTurn
        val ready = s.bestMove != null
        val active = s.serviceRunning && hasBoard && s.gameStatus == null
        val auto = s.autoDispatched
        moveCap.showText(when {
            s.gameStatus != null -> "本局结果"
            s.awaitingBoard -> "$side · 上次局面"
            !hasBoard -> if (s.connected) "对局端已连接" else "对局助手"
            s.fromPonder -> "$side · 预判命中"
            auto -> "$side · 自动走棋"
            ourTurn -> "$side · 我方回合"
            opponent -> "$side · 对手回合"
            else -> side
        })
        bestMoveTv.showText(when {
            s.gameStatus != null -> s.gameStatus
            s.awaitingBoard -> if (s.connected) "同步棋盘" else "等待重连"
            s.bestMove != null -> s.bestMove
            !s.serviceRunning -> "准备就绪"
            s.error != null -> "需要检查"
            !hasBoard -> "等待对局"
            opponent -> "等待对手"
            else -> "思考中…"
        })
        bestMoveTv.setTextColor(if (auto || s.fromPonder) Ui.GOLD else Ui.T1)
        val scoreColor = ChessMath.winRateColor(s.winRate01)
        winRateTv.showText(when {
            s.gameStatus != null -> s.gameResult
            ready -> s.winText
            !s.serviceRunning -> "启动服务后打开多邻国"
            s.error != null -> "展开连接与诊断查看详情"
            !s.connected -> "等待多邻国模块连接"
            s.awaitingBoard -> "收到新局面后继续分析"
            !hasBoard -> "进入棋局后自动识别"
            opponent -> if (BridgeSettings.ponderEnabled) "极限思考已开启" else "轮到你时自动分析"
            else -> if (remote) "电脑引擎正在计算" else "正在分析当前棋盘"
        })
        winRateTv.setTextColor(if (ready) scoreColor else Ui.T2)
        winBar.visibility = if (ready) View.VISIBLE else View.GONE
        winBar.set(s.winRate01?.toFloat(), scoreColor)
        bestSub.showText(when {
            ready -> s.response
            active -> "更新于 " + s.positionAgo
            else -> ""
        })
        bestSub.visibility = if (bestSub.text.isEmpty()) View.GONE else View.VISIBLE
        board.setFen(s.fen, s.userColor, s.bestMove)
        val showForecast = active && !s.awaitingBoard && BridgeSettings.ponderEnabled && (opponent || s.ponderLine.startsWith("预测"))
        forecast.visibility = if (showForecast) View.VISIBLE else View.GONE
        if (showForecast) forecast.showText(s.ponderLine)

        details.preview.showText(when {
            s.error != null -> "查看错误"
            s.connected -> if (hasBoard) "Hook 在线 · $side" else "Hook 在线"
            ModuleConnection.canReload() -> "模块已就绪"
            else -> "Hook 未连接"
        })
        details.preview.setTextColor(when {
            s.error != null -> Ui.DANGER
            s.connected -> ChessMath.C_WIN
            else -> Ui.T2
        })
        kvHook.showText(s.hookLine)
        kvHook.setTextColor(if (s.connected) ChessMath.C_WIN else Ui.T2)
        kvModule.showText(ModuleConnection.status)
        reloadBtn.isEnabled = ModuleConnection.canReload()
        reloadBtn.alpha = if (reloadBtn.isEnabled) 1f else 0.55f
        reloadBtn.showText(if (ModuleConnection.busy) "正在热重载…" else "热重载多邻国模块")
        kvNnue.showText(s.nnue)
        kvEngine.showText(s.engineResLine)
        kvBackend.showText(s.backendLine)
        kvPerformance.showText(s.performance)
        kvResponse.showText(s.response)
        kvFen.showText(if (hasBoard) s.fen else "—")
        kvFen.isEnabled = hasBoard
        kvFen.setTextColor(if (hasBoard) Ui.GOLD else Ui.T2)
        kvFen.contentDescription = if (hasBoard) "复制 FEN，${s.fen}" else "尚无局面"
        kvUserColor.showText(side)
        kvThink.showText(s.settingsLine)
        kvAuto.showText(s.autoLine)
        kvAuto.setTextColor(if (s.autoLine.startsWith("开")) ChessMath.C_MID else Ui.T2)
        kvPonder.showText(s.ponderLine)
        kvHeartbeat.showText(s.positionAgo)
        kvHeartbeat.setTextColor(if (s.oursTurnWaiting) Ui.GOLD else Ui.T2)
        errorRow.visibility = if (s.error == null) View.GONE else View.VISIBLE
        if (s.error != null) errorValue.showText(s.error)
        if (toggleRunning != s.serviceRunning) {
            Ui.styleToggleButton(toggleBtn, s.serviceRunning)
            toggleRunning = s.serviceRunning
        }
    }

    private fun showBoard() {
        val snapshot = EngineLoop.snapshot()
        if (snapshot.fen == "-") return
        val large = FenBoardView(this).apply {
            setFen(snapshot.fen, snapshot.userColor, snapshot.bestMove)
            isClickable = false
            contentDescription = "棋盘快照"
        }
        val pad = Ui.dp(this, 20f)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
            addView(large, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(Ui.mono(this@MainActivity, snapshot.fen).apply { setTextIsSelectable(true) }, topMargin(pad / 2))
        }
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("棋盘快照" + (snapshot.bestMove?.let { " · $it" } ?: ""))
            .setView(ScrollView(this).apply { addView(content) })
            .setNegativeButton("关闭", null)
            .setPositiveButton("复制 FEN") { _, _ -> copyFen(snapshot.fen) }
            .create()
        dialog.show()
        dialog.window?.setLayout((Ui.contentWidth(this) * 0.94f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun copyFen(fen: String) {
        if (fen != "-") copy("FEN", fen)
    }

    private fun copyDiagnostics() {
        val host = BridgeSettings.pcHost.trim()
        val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        val report = buildString {
            appendLine("ChessPilot $version · Android ${Build.VERSION.RELEASE} · API ${Build.VERSION.SDK_INT}")
            appendLine("模块  ${ModuleConnection.status}")
            appendLine("悬浮窗  " + if (Settings.canDrawOverlays(this@MainActivity)) "已授权" else "未授权")
            appendLine(EngineLoop.statusText())
            appendLine("最近事件")
            EngineLoop.recentEvents().forEach { appendLine(it) }
        }
        copy("诊断信息", if (host.isEmpty()) report else report.replace(host, "[电脑]"))
    }

    private fun copy(label: String, value: String) {
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, value))
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, "已复制$label", Toast.LENGTH_SHORT).show()
    }

    private fun setPulse(on: Boolean) {
        if (on) {
            if (pulseAnim == null) {
                pulseAnim = ObjectAnimator.ofFloat(dotTv, "alpha", 1f, 0.35f).apply {
                    duration = 1000
                    repeatMode = ValueAnimator.REVERSE
                    repeatCount = ValueAnimator.INFINITE
                    start()
                }
            }
        } else {
            pulseAnim?.cancel()
            pulseAnim = null
            dotTv.alpha = 1f
        }
    }

    // ================= 行为 =================

    private fun onToggleService() {
        if (EngineLoop.engineState == EngineLoop.STATE_STOPPED) {
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            }
            startForegroundService(Intent(this, AssistService::class.java))
        } else {
            stopService(Intent(this, AssistService::class.java))
        }
    }

    private fun openDuolingo() {
        val intent = packageManager.getLaunchIntentForPackage("com.duolingo")
        if (intent != null) {
            startActivity(intent)
        } else {
            Toast.makeText(this, "没找到多邻国", Toast.LENGTH_SHORT).show()
        }
    }

    /** Persist backend host/port edits as the user types (no restart; the test
     * button or backend switch re-resolves engines when the user is done). */
    private fun saveOnType(onChange: (String) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) {
            if (restoringSettings) return
            onChange(s?.toString().orEmpty())
            scheduleSettingsSave()
        }
    }

    private fun scheduleSettingsSave() {
        if (restoringSettings) return
        settingsDirty = true
        ui.removeCallbacks(persistSettings)
        ui.postDelayed(persistSettings, 250)
    }

    private fun saveHostPort() {
        BridgeSettings.pcHost = hostInput.text.toString().trim().take(64)
        BridgeSettings.pcPort = portInput.text.toString().toIntOrNull()?.coerceIn(1, 65535) ?: 41718
        BridgeSettings.save(this)
    }

    private fun syncFuncPreview() {
        funcSection.preview.text = buildString {
            append(if (BridgeSettings.autoPlayEnabled) "自动开" else "自动关")
            append(" · ")
            append(if (BridgeSettings.berserk) "狂暴开" else "狂暴关")
            append(" · ")
            append(if (BridgeSettings.ponderEnabled) "极限 ${BridgeSettings.ponderLimits.label()}" else "极限关")
        }
    }

    private var editedLimits: PonderLimits? = null
    private val applyPonder = Runnable {
        editedLimits?.let {
            editedLimits = null
            BridgeSettings.ponderLimits = it
            scheduleSettingsSave()
            syncFuncPreview()
        }
    }

    private fun savePonderLimits() {
        // Update the label while dragging, commit once the slider settles.
        // Otherwise each intermediate depth restarts a live prediction.
        editedLimits = PonderLimits(
            (ponderTimeRow.bar.progress + 1) * PonderLimits.TIME_STEP_MS, ponderDepthRow.bar.progress,
        )
        syncPonderControls()
        ui.removeCallbacks(applyPonder)
        ui.postDelayed(applyPonder, 180)
    }

    private fun syncPonderControls() {
        val limits = editedLimits ?: BridgeSettings.ponderLimits
        val visibility = if (BridgeSettings.ponderEnabled) View.VISIBLE else View.GONE
        ponderDepthRow.root.visibility = visibility
        ponderTimeRow.root.visibility = visibility
        ponderDepthRow.setChip(if (limits.depth == 0) "按时间" else "${limits.depth} 层")
        ponderTimeRow.setChip("${limits.movetimeMs}ms")
        ponderTimeRow.setEnabledRow(limits.depth == 0)
    }

    private fun syncAdvPreview() {
        advSection.preview.text = buildString {
            if (BridgeSettings.searchDepth > 0) append("深度${BridgeSettings.searchDepth}层")
            else append("${BridgeSettings.movetimeMs}ms")
            append(" · ").append(BridgeSettings.backendShort())
        }
    }

    private fun refreshSettings() {
        BridgeSettings.movetimeMs = ((timeRow.bar.progress + 1) * 100).toLong()
        BridgeSettings.searchDepth = depthRow.bar.progress
        BridgeSettings.autoPlayDelayMs = 150L + speedRow.bar.progress * 50L
        BridgeSettings.remoteMovetimeMs = ((remoteTimeRow.bar.progress + 1) * 500).toLong()
        BridgeSettings.remoteDepth = remoteDepthRow.bar.progress
        scheduleSettingsSave()

        // Fixed depth makes the time slider meaningless — grey it out instead
        // of explaining it in small print.
        val byTime = BridgeSettings.searchDepth == 0
        timeRow.setEnabledRow(byTime)
        timeRow.setChip("${BridgeSettings.movetimeMs}ms")
        depthRow.setChip(if (BridgeSettings.searchDepth > 0) "${BridgeSettings.searchDepth} 层" else "关")
        speedRow.setChip("${BridgeSettings.autoPlayDelayMs}ms")
        val rByTime = BridgeSettings.remoteDepth == 0
        remoteTimeRow.setEnabledRow(rByTime)
        remoteTimeRow.setChip("${BridgeSettings.remoteMovetimeMs}ms")
        remoteDepthRow.setChip(if (BridgeSettings.remoteDepth > 0) "${BridgeSettings.remoteDepth} 层" else "关")
        syncAdvPreview()
    }

    override fun onStart() {
        super.onStart()
        OverlayManager.controlStarted()
    }

    override fun onStop() {
        OverlayManager.controlStopped()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        restoringSettings = true
        BridgeSettings.load(this)
        overlayBtn.text = if (Settings.canDrawOverlays(this)) "悬浮窗已授权" else "授权悬浮窗"
        autoRow.switch.isChecked = BridgeSettings.autoPlayEnabled
        autoRow.captionTv.setTextColor(if (BridgeSettings.autoPlayEnabled) ChessMath.C_MID else Ui.T3)
        berserkRow.switch.isChecked = BridgeSettings.berserk
        ponderRow.switch.isChecked = BridgeSettings.ponderEnabled
        ponderDepthRow.bar.progress = BridgeSettings.ponderLimits.depth
        ponderTimeRow.bar.progress = (BridgeSettings.ponderLimits.movetimeMs / PonderLimits.TIME_STEP_MS).toInt() - 1
        syncPonderControls()
        syncFuncPreview()
        backendSeg.select(
            when (BridgeSettings.backend) {
                BridgeSettings.BACKEND_AUTO -> 1
                BridgeSettings.BACKEND_REMOTE -> 2
                else -> 0
            }
        )
        if (hostInput.text.toString() != BridgeSettings.pcHost) {
            hostInput.setText(BridgeSettings.pcHost)
        }
        val portStr = BridgeSettings.pcPort.toString()
        if (portInput.text.toString() != portStr) {
            portInput.setText(portStr)
        }
        remoteTimeRow.bar.progress = ((BridgeSettings.remoteMovetimeMs / 500).toInt() - 1).coerceIn(0, 19)
        remoteDepthRow.bar.progress = BridgeSettings.remoteDepth.coerceIn(0, 40)
        timeRow.bar.progress = ((BridgeSettings.movetimeMs / 100).toInt() - 1).coerceIn(0, 29)
        depthRow.bar.progress = BridgeSettings.searchDepth.coerceIn(0, 30)
        speedRow.bar.progress = ((BridgeSettings.autoPlayDelayMs - 150) / 50).toInt().coerceIn(0, 27)
        refreshSettings()
        restoringSettings = false
        lastSnapshot = null
        ui.removeCallbacks(refresh)
        refresh.run()
    }

    override fun onPause() {
        ui.removeCallbacks(refresh)
        ui.removeCallbacks(applyPonder)
        applyPonder.run()
        ui.removeCallbacks(persistSettings)
        persistSettings.run()
        setPulse(false)
        super.onPause()
    }
}

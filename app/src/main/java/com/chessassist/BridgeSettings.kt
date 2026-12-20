package com.chessassist

import android.content.Context
import com.chessassist.engine.EngineLoop

data class PonderLimits(val movetimeMs: Long = 700L, val depth: Int = 0) {
    fun label(): String = if (depth > 0) "深度${depth}层" else "${movetimeMs}ms"

    companion object {
        const val TIME_STEP_MS = 100L
        const val TIME_STEPS = 100
        const val MAX_DEPTH = 40
    }
}

/**
 * Runtime settings shared by UI, service and engine loop (same process).
 * Persisted in SharedPreferences so toggles survive restarts/updates.
 */
object BridgeSettings {
    private const val PREFS = "chessassist"
    private const val K_AUTOPLAY = "autoplay"
    private const val K_MOVETIME = "movetime_ms"
    private const val K_DEPTH = "search_depth"
    private const val K_DELAY = "autoplay_delay_ms"
    private const val K_PONDER = "ponder"
    private const val K_PONDER_TIME = "ponder_movetime_ms"
    private const val K_PONDER_DEPTH = "ponder_depth"
    private const val K_BERSERK = "berserk"
    private const val K_BACKEND = "backend"
    private const val K_PCHOST = "pc_host"
    private const val K_PCPORT = "pc_port"
    private const val K_RMOVETIME = "remote_movetime_ms"
    private const val K_RDEPTH = "remote_depth"

    const val BACKEND_LOCAL = "local"
    const val BACKEND_AUTO = "auto"
    const val BACKEND_REMOTE = "remote"

    /** Auto-play Stockfish's move on the real board. Default OFF (ToS/ban risk). */
    @Volatile var autoPlayEnabled: Boolean = false

    /** Think time per move when [searchDepth] == 0. Range 100..3000 ms. */
    @Volatile var movetimeMs: Long = 700L

    /**
     * Fixed search depth (plies). 0 = by time ([movetimeMs]).
     * Range 0..30; depth mode ignores movetime. Deep values are slow on phones.
     */
    @Volatile var searchDepth: Int = 0

    /**
     * Base gap between the select-tap and the destination-tap. Actual gap gets
     * ±20% random jitter per move. Range 150..1500 ms. Longer = more reliable
     * (too fast and the app drops the tap / the piece snaps back).
     */
    @Volatile var autoPlayDelayMs: Long = 450L

    /** Request a larger local thread and hash budget. Thermal and memory
     * limits still apply. */
    @Volatile var berserk: Boolean = false

    /** On the opponent's turn, search the predicted position with the same
     * engine. Live updates are previews. Only a finished reply satisfying
     * [ponderLimits] is eligible for handoff. Changing a limit wakes the worker. */
    @Volatile var ponderEnabled: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            EngineLoop.onPonderSettingsChanged()
        }
    @Volatile var ponderLimits = PonderLimits()
        set(value) {
            if (field == value) return
            field = value
            EngineLoop.onPonderSettingsChanged()
        }

    /** Local by default. Both PC modes fall back to the phone for the
     * remainder of a game after a connection failure. */
    @Volatile var backend: String = BACKEND_LOCAL

    /** PC engine host (LAN IP) for remote/auto backends. Blank = unset. */
    @Volatile var pcHost: String = ""

    /** PC engine port (pc_engine.py --port, default 41718). */
    @Volatile var pcPort: Int = 41718

    /**
     * Remote think time/depth (phone sliders for the PC engine, sent with
     * every request — the PC script's --movetime/--depth are only defaults
     * for clients that omit them). Desktop budgets can exceed phone ones:
     * 500..10000 ms / depth 0..40. Local sliders are untouched by these.
     */
    @Volatile var remoteMovetimeMs: Long = 3000L
    @Volatile var remoteDepth: Int = 0

    fun load(context: Context) {
        try {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            autoPlayEnabled = p.getBoolean(K_AUTOPLAY, false)
            movetimeMs = p.getLong(K_MOVETIME, 700L).coerceIn(100L, 3000L)
            searchDepth = p.getInt(K_DEPTH, 0).coerceIn(0, 30)
            autoPlayDelayMs = p.getLong(K_DELAY, 450L).coerceIn(150L, 1500L)
            berserk = p.getBoolean(K_BERSERK, false)
            ponderEnabled = p.getBoolean(K_PONDER, false)
            backend = p.getString(K_BACKEND, BACKEND_LOCAL)?.takeIf {
                it == BACKEND_LOCAL || it == BACKEND_AUTO || it == BACKEND_REMOTE
            } ?: BACKEND_LOCAL
            pcHost = p.getString(K_PCHOST, "")?.trim().orEmpty().take(64)
            pcPort = p.getInt(K_PCPORT, 41718).coerceIn(1, 65535)
            remoteMovetimeMs = p.getLong(K_RMOVETIME, 3000L).coerceIn(500L, 10000L)
            remoteDepth = p.getInt(K_RDEPTH, 0).coerceIn(0, 40)
            // Existing installs previously inherited the configured backend's
            // analysis limits. Use those values to initialize the new controls.
            val preferRemote = backend != BACKEND_LOCAL && pcHost.isNotEmpty()
            val time = p.getLong(K_PONDER_TIME, if (preferRemote) remoteMovetimeMs else movetimeMs)
            val depth = p.getInt(K_PONDER_DEPTH, if (preferRemote) remoteDepth else searchDepth)
            ponderLimits = PonderLimits(
                time.coerceIn(PonderLimits.TIME_STEP_MS, PonderLimits.TIME_STEP_MS * PonderLimits.TIME_STEPS),
                depth.coerceIn(0, PonderLimits.MAX_DEPTH),
            )
        } catch (_: Throwable) {
        }
    }

    fun save(context: Context) {
        try {
            val limits = ponderLimits
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(K_AUTOPLAY, autoPlayEnabled)
                .putLong(K_MOVETIME, movetimeMs)
                .putInt(K_DEPTH, searchDepth)
                .putLong(K_DELAY, autoPlayDelayMs)
                .putBoolean(K_BERSERK, berserk)
                .putBoolean(K_PONDER, ponderEnabled)
                .putLong(K_PONDER_TIME, limits.movetimeMs)
                .putInt(K_PONDER_DEPTH, limits.depth)
                .putString(K_BACKEND, backend)
                .putString(K_PCHOST, pcHost)
                .putInt(K_PCPORT, pcPort)
                .putLong(K_RMOVETIME, remoteMovetimeMs)
                .putInt(K_RDEPTH, remoteDepth)
                .apply()
        } catch (_: Throwable) {
        }
    }

    fun describe(): String =
        (if (searchDepth > 0) "固定深度 $searchDepth 层" else "思考时间 ${movetimeMs}ms") +
            if (ponderEnabled) " · 极限思考 ${ponderLimits.label()}" else ""

    fun modeShort(): String = if (berserk) "狂暴" else "普通"

    fun backendShort(): String = when (backend) {
        BACKEND_REMOTE -> "远程"
        BACKEND_AUTO -> "自动"
        else -> "本地"
    }

    /** Normal mode reserves two cores when possible and uses up to four. */
    fun threadsFor(berserk: Boolean, cores: Int): Int =
        if (berserk) cores.coerceIn(1, 12) else (cores - 2).coerceIn(1, 4)

    /** Desired hash size in MiB. The client trims it to fit available memory. */
    fun hashMbFor(berserk: Boolean, totalMemMb: Long): Int =
        if (!berserk) 128
        else minOf(512, maxOf(128, (totalMemMb / 10).toInt()))
}

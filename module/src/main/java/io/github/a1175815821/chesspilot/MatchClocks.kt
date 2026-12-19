package io.github.a1175815821.chesspilot

import android.os.SystemClock
import java.lang.ref.WeakReference

/** Both processes share Android's elapsed-realtime clock, even across a bridge reconnect. */
data class MatchClocks(val whiteMs: Long, val blackMs: Long, val sampledAtMs: Long) {
    companion object {
        // Distinguish a timed match whose clocks could not be read from an untimed game.
        val UNAVAILABLE = MatchClocks(-1, -1, -1)
    }
}

/** Optional PvP metadata. A changed timer layout must never disable position updates. */
class PvpTimers internal constructor(session: Any) {
    private val owner = WeakReference(session)
    // The field on the session moved between builds. Identify its type by the match
    // data and the pair of lazy white/black clocks shared by the supported builds.
    private val timerField = runCatching {
        session.javaClass.declaredFields.singleOrNull { field ->
            val fields = field.type.declaredFields.associateBy { it.name }
            fields["a"]?.type?.name == "com.duolingo.data.chess.pvp.domain.ChessPvpMatchStartData" &&
                fields["i"] != null && fields["i"]?.type == fields["j"]?.type
        }?.apply { isAccessible = true }
    }.getOrNull()

    internal val session: Any? get() = owner.get()

    internal fun read(nowMs: Long = SystemClock.elapsedRealtime()): MatchClocks = try {
        val timers = requireNotNull(timerField?.get(owner.get()))
        fun remaining(key: String): Long {
            val lazy = requireNotNull(Reflect.getObjectField(timers, key))
            val clock = requireNotNull(Reflect.callMethod(lazy, "getValue"))
            val millis = requireNotNull(Reflect.getObjectField(clock, "b"))
            return (Reflect.callMethod(millis, "getValue") as Number).toLong()
        }
        MatchClocks(remaining("i"), remaining("j"), nowMs)
    } catch (_: Exception) {
        MatchClocks.UNAVAILABLE
    }
}

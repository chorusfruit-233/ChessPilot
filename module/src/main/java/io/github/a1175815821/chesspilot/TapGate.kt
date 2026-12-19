package io.github.a1175815821.chesspilot

/** A distinct identity for each accepted command, even after cancelling and
 * reissuing the exact same move on the same position. */
internal class TapRequest(
    val uci: String, val fen: String, val gameId: String?, val flipped: Boolean, val gapMs: Long,
) {
    val promotes = uci.length == 5

    fun sameBudget(other: TapRequest): Boolean =
        gameId == other.gameId && fen == other.fen &&
            (uci == other.uci || (promotes && other.promotes))
}

/** Commands arrive on the socket thread. Gestures and verification run on the
 * UI thread. Never let a late callback consume or finish a newer command. */
internal class TapGate {
    @Volatile private var active: TapRequest? = null
    private var last: TapRequest? = null
    private var attempts = 0

    @Synchronized fun begin(request: TapRequest): Boolean {
        if (active?.sameBudget(request) == true) return false
        if (last?.sameBudget(request) != true) attempts = 0
        if (attempts >= limit(request)) return false
        last = request
        active = request
        return true
    }

    fun current(request: TapRequest): Boolean = active === request

    @Synchronized fun takeAttempt(request: TapRequest): Boolean {
        if (!current(request) || attempts >= limit(request)) return false
        attempts++
        return true
    }

    @Synchronized fun finish(request: TapRequest): Boolean {
        if (!current(request)) return false
        active = null
        return true
    }

    @Synchronized fun cancel() {
        active = null
        last = null
        attempts = 0
    }

    // Never tap the pawn a second time into an open promotion menu.
    private fun limit(request: TapRequest) = if (request.promotes) 1 else AutoPlayer.MAX_ATTEMPTS
}

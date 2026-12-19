package com.chessassist

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Process
import com.chessassist.engine.EngineLoop

/**
 * ADB diagnostics only. Android checks the DUMP permission at the provider
 * boundary. Also verify the UID for call(), where the provider is responsible
 * for checking permissions. Live traffic uses the loopback bridge exclusively.
 */
class BridgeProvider : ContentProvider() {

    companion object {
        // com.android.shell (adb) is intentionally allowed: shell already has full
        // device control, and this keeps field diagnostics (`content call`) working.
        private const val SHELL_UID = 2000
    }

    override fun onCreate(): Boolean = true

    private fun isCallerAllowed(): Boolean {
        val uid = Binder.getCallingUid()
        return uid == Process.myUid() || uid == SHELL_UID || uid == 0
    }

    override fun call(method: String, arg: String?, extras: android.os.Bundle?): android.os.Bundle? {
        if (!isCallerAllowed()) return null
        val out = android.os.Bundle()
        when (method) {
            "position" -> {
                val fen = extras?.getString("fen") ?: return null
                EngineLoop.onPosition(
                    fen = fen,
                    userColor = extras.getString("userColor"),
                    turnColor = extras.getString("turnColor"),
                    moves = extras.getString("moves").orEmpty().split(' ').filter { it.length >= 4 }
                )
            }
            "ack" -> {
                EngineLoop.onArrowAck(extras?.getString("drawn").orEmpty())
            }
            "fen" -> {
                out.putString("fen", EngineLoop.currentFen)
            }
        }
        return out
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor {
        // Same allowlist as call(): query() used to skip it entirely, leaking the
        // live FEN (and with it "this user runs the assistant") to any app.
        // Empty cursor instead of an exception — same contract as call() returning
        // null for denied callers.
        if (!isCallerAllowed()) return MatrixCursor(arrayOf("fen"))
        // Diagnostics for stuck games (adb shell): last processed FEN + worker
        // heartbeat age + engine state — no UI needed to tell "positions stopped"
        // apart from "worker dead".
        val now = System.currentTimeMillis()
        val loopAgo = EngineLoop.lastLoopAt.let { if (it <= 0) -1 else (now - it) / 1000 }
        val posAgo = EngineLoop.lastPositionAt.let { if (it <= 0) -1 else (now - it) / 1000 }
        val cursor = MatrixCursor(arrayOf("fen", "loopAgoSec", "posAgoSec", "engine", "spin"))
        cursor.addRow(
            arrayOf<Any?>(
                EngineLoop.currentFen, loopAgo, posAgo, EngineLoop.engineState,
                if (OverlayManager.isSpinning()) 1 else 0
            )
        )
        return cursor
    }

    override fun getType(uri: Uri): String? = "vnd.android.cursor.item/fen"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri, values: ContentValues?, selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}

package com.chessassist

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import com.chessassist.engine.EngineLoop

/** A single owner for the listener, engine, notification and overlay. */
class AssistService : Service() {
    private val overlay = OverlayManager.Session()

    override fun onCreate() {
        super.onCreate()
        startForeground(Notify.NOTIF_ID, Notify.serviceNotification(this))
        BridgeSettings.load(this)
        overlay.start(this)
        EngineLoop.start(applicationContext)
        BridgeServer.start()
        EngineTile.refresh(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        BridgeServer.stop()
        EngineLoop.stop()
        overlay.release()
        EngineTile.refresh(this)
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.chessassist.STOP"

        val active: Boolean get() = EngineLoop.serviceRunning

        fun toggle(context: Context) {
            val intent = Intent(context, AssistService::class.java)
            if (active) context.stopService(intent) else context.startForegroundService(intent)
        }
    }
}

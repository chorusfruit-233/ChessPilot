package com.chessassist.engine

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import com.chessassist.BridgeSettings

/** Avoid repeated TT reallocations. Baseline hash size is chosen once per process. */
internal data class LocalResources(val threads: Int, val hashMb: Int, val berserk: Boolean, val threadLimit: String? = null, val memoryLimited: Boolean = false) {
    companion object {
        fun read(context: Context): LocalResources {
            val info = ActivityManager.MemoryInfo()
            val am = context.getSystemService(ActivityManager::class.java)
            am?.getMemoryInfo(info)
            val power = context.getSystemService(PowerManager::class.java)
            val hot = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                (power?.currentThermalStatus ?: 0) >= PowerManager.THERMAL_STATUS_SEVERE
            return choose(
                Runtime.getRuntime().availableProcessors(),
                if (info.totalMem > 0) info.totalMem / 1_048_576 else 4096,
                info.availMem / 1_048_576, info.lowMemory || am?.isLowRamDevice == true,
                BridgeSettings.berserk, hot, power?.isPowerSaveMode == true,
            )
        }

        fun choose(
            cores: Int, totalMb: Long, availableMb: Long, lowMemory: Boolean, berserk: Boolean,
            hot: Boolean, powerSave: Boolean,
        ): LocalResources {
            val desiredThreads = BridgeSettings.threadsFor(berserk, cores)
            val desiredHash = BridgeSettings.hashMbFor(berserk, totalMb)
            val memoryCap = when {
                lowMemory || availableMb in 1..512 -> 32
                availableMb in 513..1024 -> 64
                availableMb in 1025..2048 -> 128
                availableMb in 2049..3072 -> 256
                else -> desiredHash
            }
            val hash = minOf(desiredHash, memoryCap)
            val threads = when {
                hot -> 1
                powerSave && !berserk -> minOf(2, desiredThreads)
                else -> desiredThreads
            }
            val reason = when {
                hot -> "温控"
                threads < desiredThreads -> "省电"
                else -> null
            }
            return LocalResources(threads, hash, berserk, reason, hash < desiredHash)
        }
    }
}

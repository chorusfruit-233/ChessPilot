package io.github.a1175815821.chesspilot

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Last resort while no controller has delivered a live board. Do not scan
 * game review or menu data after a matching, authoritative render. */
object ViewModelFallback {
    private val scheduled = AtomicBoolean()
    @Volatile private var lastScanAt = 0L
    private val scanner = Executors.newSingleThreadExecutor { job ->
        Thread(job, "duo-chess-vmscan").apply { isDaemon = true }
    }

    fun hook(loader: ClassLoader, bridge: StateBridge) {
        val candidates = listOf(
            "com.duolingo.feature.chess.match.ChessMatchSessionViewModel",
            "com.duolingo.feature.chess.minimatch.ChessMiniMatchSessionViewModel",
            "com.duolingo.feature.chess.minimatch.ChessMiniMatchViewModel",
            "com.duolingo.session.challenges.chess.ChessPuzzleViewModel",
        )
        var hooked = 0
        for (name in candidates) {
            val clz = try { Reflect.findClass(name, loader) } catch (_: ClassNotFoundException) { continue }
            for (method in clz.declaredMethods) {
                if (method.parameterCount != 0 || method.returnType.isPrimitive) continue
                try {
                    HookRuntime.after(method, "view-model") { _, result ->
                        if (result == null || !bridge.needsFallback()) return@after
                        val now = System.nanoTime()
                        if (lastScanAt != 0L && now - lastScanAt < 1_000_000_000L) return@after
                        if (!scheduled.compareAndSet(false, true)) return@after
                        lastScanAt = now
                        val game = bridge.gameId
                        // The executor creates its thread on the first real
                        // scan. The task releases its target on completion.
                        scanner.execute {
                            try {
                                if (!HookRuntime.active || !bridge.needsFallback()) return@execute
                                val fen = FallbackFen.find(result) ?: return@execute
                                if (HookRuntime.active) bridge.acceptExternalFen(fen, game)
                            } catch (_: Exception) {
                                // A live collection can change while it is being read.
                            } finally {
                                scheduled.set(false)
                            }
                        }
                    }
                    hooked++
                } catch (_: Exception) { }
            }
        }
        MainHook.log("ViewModelFallback hooked $hooked methods")
    }

    fun stop(): Boolean {
        scanner.shutdownNow()
        return try { scanner.awaitTermination(1500, TimeUnit.MILLISECONDS) }
        catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
    }
}

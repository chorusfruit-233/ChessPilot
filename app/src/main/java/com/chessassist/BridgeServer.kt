package com.chessassist

import android.util.Log
import com.chessassist.engine.EngineLoop
import io.github.a1175815821.chesspilot.GameEnd
import io.github.a1175815821.chesspilot.MatchClocks
import io.github.a1175815821.chesspilot.BridgeHandshake
import io.github.a1175815821.chesspilot.LineReader
import org.json.JSONObject
import java.io.OutputStream
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Loopback TCP bridge to the LSPosed hook (which runs inside com.duolingo).
 *
 * Why sockets and not the ContentProvider: on Android 11+ the *caller* needs package
 * visibility into our package to resolve ANY of our components. Duolingo's manifest
 * has no `<queries>` for us (and we cannot change it), so from Duolingo
 * `ContentResolver.call(content://com.chessassist.bridge)` throws
 * `IllegalArgumentException: Unknown authority`, and `createPackageContext(ours)`
 * throws `NameNotFoundException` (both confirmed live in the LSPosed log).
 * Loopback TCP needs no visibility from either side; both apps hold INTERNET.
 *
 * Protocol: UTF-8 JSON, one object per line.
 *   hook -> app : {"t":"position","fen":"...","user":"w","turn":"w","moves":"e2e4 .."}
 *                 Carries `game` and, on terminal snapshots, `end` and `outcome`.
 *   hook -> app : {"t":"ack","drawn":"e2e4"}
 *   hook -> app : {"t":"help","code":"promotion|stuck","move":"e7e8q"}
 *   app  -> hook: {"t":"bestmove","move":"e2e4","fen":"...","autoplay":"0","autoplayDelay":"450"}
 *   app  -> hook: {"t":"ponder","move":"e7e5","fen":"..."} (predicted enemy reply: hook draws
 *             it RED, display-only — never autoplayed, never touches bestmove state)
 *   app  -> hook: {"t":"clearponder"} (drop the red prediction, keep the yellow best arrow)
 *   app  -> hook: {"t":"clear"}
 *   app  -> hook: {"t":"play","move":"e2e4","fen":"...","autoplayDelay":"450"}
 *                 Position commands echo `game`. Engine-detected terminal FENs
 *                 send `game_end` for that exact game and FEN.
 */
object BridgeServer {

    private const val TAG = "BridgeServer"
    const val PORT = 41717

    private val running = AtomicBoolean(false)
    @Volatile private var serverGen = 0L
    private var server: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var senderThread: Thread? = null
    private val connections = Any()
    private val clients = mutableSetOf<Socket>()
    private data class Session(val socket: Socket, val output: OutputStream, val verified: Boolean)
    private var authKey: ByteArray? = null
    @Volatile private var active: Session? = null
    @Volatile var lastHookSeenAt: Long = 0
        private set

    private val sendLock = Object()
    private val pendingQueue = ArrayDeque<JSONObject>()
    private const val MAX_QUEUE = 20
    private const val MAX_CONNECTIONS = 4

    fun hookConnected(): Boolean = active != null
    fun hookVerified(): Boolean = active?.verified == true

    internal fun configureAuthentication(key: ByteArray) {
        val upgrade = synchronized(connections) {
            if (authKey.contentEquals(key)) return
            authKey = key.copyOf()
            active?.socket
        }
        // Re-negotiate if the app received the framework binder after the hook connected.
        upgrade?.closeQuietly()
    }

    private fun bindListener() = ServerSocket().apply {
        reuseAddress = true
        try {
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), MAX_CONNECTIONS)
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    @Synchronized fun start() {
        if (!running.compareAndSet(false, true)) return
        val listener = try {
            try {
                bindListener()
            } catch (e: BindException) {
                // close() wakes accept() asynchronously. On an immediate restart
                // Linux can still hold the port until that syscall returns. Only
                // wait for our previous acceptor on this exceptional path.
                val retiring = acceptThread ?: throw e
                retiring.join(50)
                bindListener()
            }
        } catch (e: Exception) {
            running.set(false)
            EngineLoop.onBridgeError("本机端口 $PORT 无法使用，${e.message}")
            return
        }
        server = listener
        val gen = ++serverGen
        acceptThread = Thread({ acceptLoop(listener, gen) }, "bridge-accept").daemonStart()
        senderThread = Thread({ senderLoop(gen) }, "bridge-send").daemonStart()
    }

    private fun Thread.daemonStart() = apply { isDaemon = true; start() }
    private fun Socket.closeQuietly() {
        try { close() } catch (_: java.io.IOException) {}
    }

    @Synchronized fun stop() {
        running.set(false)
        serverGen++
        try { server?.close() } catch (_: java.io.IOException) {}
        server = null
        val old = synchronized(connections) {
            active = null
            lastHookSeenAt = 0
            clients.toList().also { clients.clear() }
        }
        synchronized(sendLock) {
            pendingQueue.clear()
            sendLock.notifyAll()
        }
        old.forEach { it.closeQuietly() }
        acceptThread?.interrupt()
        senderThread?.interrupt()
        // Retain the acceptor until the next bind for a possible immediate restart.
        senderThread = null
    }

    fun push(obj: JSONObject) {
        synchronized(sendLock) {
            if (pendingQueue.size >= MAX_QUEUE) pendingQueue.removeFirst()
            pendingQueue.addLast(obj)
            sendLock.notify()
        }
    }

    private fun senderLoop(gen: Long) {
        while (running.get() && gen == serverGen) {
            val session: Session?
            val command = synchronized(sendLock) {
                while (running.get() && gen == serverGen && pendingQueue.isEmpty()) {
                    try { sendLock.wait() } catch (_: InterruptedException) { return }
                }
                if (!running.get() || gen != serverGen) return
                session = active
                pendingQueue.removeFirst()
            }
            if (session == null || session !== active) continue
            try {
                val bytes = (command.toString() + "\n").toByteArray(Charsets.UTF_8)
                session.output.write(bytes)
                session.output.flush()
            } catch (_: java.io.IOException) {
                session.socket.closeQuietly()
            }
        }
    }

    fun pushBestmove(
        move: String, fen: String, autoplay: Boolean, autoplayDelayMs: Long,
        ponderHit: Boolean = false, gameId: String? = null,
    ) {
        push(JSONObject().apply {
            put("t", "bestmove")
            put("move", move)
            put("fen", fen)
            put("autoplay", if (autoplay) "1" else "0")
            put("autoplayDelay", autoplayDelayMs.toString())
            put("source", if (ponderHit) "ponder" else "search")
            put("game", gameId)
        })
    }

    fun pushClear(gameId: String? = null) {
        push(JSONObject().apply { put("t", "clear"); put("game", gameId) })
    }

    fun discardQueuedMoves() = synchronized(sendLock) {
        pendingQueue.removeAll { it.optString("t") in setOf("bestmove", "play", "ponder") }
    }

    fun pushGameEnd(fen: String, gameId: String?, end: GameEnd) {
        push(JSONObject().apply {
            put("t", "game_end")
            put("fen", fen)
            put("game", gameId)
            put("end", end.reason)
            put("outcome", end.outcome)
        })
    }

    /** Ponder prediction for the hook's red display-only arrow (see protocol). */
    fun pushPonderGuess(move: String, fen: String, gameId: String?) {
        push(JSONObject().apply {
            put("t", "ponder")
            put("move", move)
            put("fen", fen)
            put("game", gameId)
        })
    }

    /** Retire the red prediction arrow without disturbing the bestmove arrow. */
    fun pushClearPonder(gameId: String? = null) {
        push(JSONObject().apply { put("t", "clearponder"); put("game", gameId) })
    }

    fun pushCancelPlay(fen: String, gameId: String?) {
        push(JSONObject().put("t", "cancelplay").put("fen", fen).put("game", gameId))
    }

    fun pushPlay(move: String, fen: String, autoplayDelayMs: Long, gameId: String?) {
        push(JSONObject().apply {
            put("t", "play")
            put("move", move)
            put("fen", fen)
            put("autoplayDelay", autoplayDelayMs.toString())
            put("game", gameId)
        })
    }

    // ------------------------------------------------------------------ server

    private fun acceptLoop(listener: ServerSocket, gen: Long) {
        while (running.get() && gen == serverGen) {
            val socket = try { listener.accept() } catch (e: java.io.IOException) {
                if (gen == serverGen && running.get()) Log.w(TAG, "Bridge listener ended", e)
                return
            }
            val assigned = synchronized(connections) {
                running.get() && gen == serverGen && clients.size < MAX_CONNECTIONS && clients.add(socket)
            }
            if (!assigned) {
                socket.closeQuietly()
                continue
            }
            Thread({ serve(socket, gen) }, "bridge-conn").daemonStart()
        }
    }

    private fun serve(socket: Socket, gen: Long) {
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 4000
            val out = socket.getOutputStream()
            val input = LineReader(socket.getInputStream())
            val first = JSONObject(input.readLine() ?: return)
            val key = synchronized(connections) { authKey }
            val verified = BridgeHandshake.accept(input, out, first, key)
            val session = Session(socket, out, verified)
            socket.soTimeout = 0
            val old = synchronized(connections) {
                if (gen != serverGen || !running.get() || authKey !== key) return
                val previous = active
                EngineLoop.onHookConnected(verified)
                synchronized(sendLock) {
                    // Never migrate a queued autoplay to a new hook connection.
                    pendingQueue.clear()
                    active = session
                }
                lastHookSeenAt = System.currentTimeMillis()
                if (first.optString("t") != "hello") handleFrame(first)
                previous?.socket
            }
            old?.closeQuietly()
            while (gen == serverGen && running.get() && active === session) {
                val line = input.readLine() ?: break
                synchronized(connections) {
                    if (active !== session || gen != serverGen || !running.get()) return
                    handleLine(line)
                }
            }
        } catch (e: Exception) {
            if (gen == serverGen && running.get()) Log.d(TAG, "Bridge closed: ${e.javaClass.simpleName}")
        } finally {
            synchronized(connections) {
                clients.remove(socket)
                if (active?.socket === socket) {
                    active = null
                    EngineLoop.onHookDisconnected()
                }
            }
            socket.closeQuietly()
        }
    }

    private fun handleLine(line: String) {
        val frame = try { JSONObject(line) } catch (_: org.json.JSONException) { return }
        handleFrame(frame)
    }

    private fun handleFrame(o: JSONObject) {
        lastHookSeenAt = System.currentTimeMillis()
        when (o.optString("t")) {
            "position" -> {
                val fen = o.optString("fen").ifEmpty { null }
                val game = o.optString("game").ifEmpty { null }
                val end = o.optString("end").ifEmpty { null }?.let {
                    GameEnd(it, o.optString("outcome").ifEmpty { null })
                }
                if (fen == null && game == null && end == null) return
                if ((fen?.length ?: 0) > 110 || (game?.length ?: 0) > 192 ||
                    (end?.reason?.length ?: 0) > 64 || (end?.outcome?.length ?: 0) > 32) return
                val raw = o.optString("moves")
                val moves = if (raw.isEmpty()) emptyList() else raw.split(' ').takeLast(1024)
                EngineLoop.onPosition(
                    fen = fen,
                    userColor = o.optString("user").ifEmpty { null },
                    turnColor = o.optString("turn").ifEmpty { null },
                    moves = moves,
                    gameId = game,
                    end = end,
                    rendered = o.optBoolean("rendered"),
                    clocks = if (o.has("clockAt")) MatchClocks(
                        o.optLong("whiteMs", -1), o.optLong("blackMs", -1), o.optLong("clockAt", -1),
                    ) else null,
                )
            }
            "adapter" -> EngineLoop.onHookAdapterStatus(o.optString("status").take(240))
            "ack" -> EngineLoop.onArrowAck(o.optString("drawn").take(5))
            "help" -> EngineLoop.onNeedHelp(
                o.optString("code").take(64), o.optString("move").take(5),
                o.optString("game").ifEmpty { null }, o.optString("fen").ifEmpty { null },
            )
        }
    }
}

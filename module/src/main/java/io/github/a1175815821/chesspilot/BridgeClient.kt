package io.github.a1175815821.chesspilot

import org.json.JSONObject
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Loopback TCP client to the companion app (com.chessassist).
 *
 * Why not the ContentProvider: on Android 11+ Duolingo cannot resolve our provider
 * authority (`Unknown authority com.chessassist.bridge`) because its manifest has no
 * `<queries>` visibility into our package — confirmed live in the LSPosed log.
 * 127.0.0.1 needs no package visibility; Duolingo holds INTERNET.
 *
 * Behavior: connect-retry loop with backoff; latest position is flushed on every
 * (re)connect so the engine catches up immediately. All I/O is wrapped — a dead
 * bridge never crashes the host game.
 *
 * THREADING: callers (including the HOST MAIN THREAD — StateBridge's render hook and
 * ArrowPainter's ack) only build a small JSONObject and enqueue. Every byte of socket
 * I/O happens on the dedicated [sendLoop] thread. The old design wrote on the caller
 * thread: if the companion ever froze while holding the socket, the loopback buffer
 * filled and `write` parked Duolingo's UI thread (ANR). Not connected ⇒ everything
 * except [lastSnapshot] is dropped — positions go stale in seconds anyway, and the
 * reconnect flush republishes the fresh one.
 */
object BridgeClient {

    const val PORT = 41717

    /** Queue cap: a stuck writer must not grow this without bound — oldest drops first. */
    private const val MAX_QUEUE = 20

    private val running = AtomicBoolean(false)
    private var worker: Thread? = null
    private var sender: Thread? = null
    @Volatile private var activeSocket: Socket? = null

    // On some ART versions close() racing socketWrite0 can kill the host.
    // Shut the socket down to wake a blocked writer, then let the reader
    // close its descriptor only after the writer has left this lock.
    private val writeLock = Any()
    private val reconnect = Object()
    @Volatile private var keyProvider: (() -> ByteArray?)? = null
    private data class Frame(val target: OutputStream, val data: JSONObject)
    @Volatile private var out: OutputStream? = null

    /** Socket writes are serialized here; offer() from any thread never blocks. */
    private val queue = LinkedBlockingQueue<Frame>(MAX_QUEUE)

    @Volatile private var lastSnapshot: JSONObject? = null
    private var adapterStatus: JSONObject? = null
    private val snapshotLock = Any()

    private fun Socket.wakeIo() {
        try { shutdownInput() } catch (_: Exception) { }
        try { shutdownOutput() } catch (_: Exception) { }
    }

    /** Fully retire this generation's socket readers/writers before allowing reload. */
    fun stopForReload(): Boolean {
        running.set(false)
        activeSocket?.wakeIo()
        synchronized(reconnect) { reconnect.notifyAll() }
        sender?.interrupt()
        worker?.interrupt()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        for (thread in listOfNotNull(sender, worker)) {
            if (thread === Thread.currentThread()) continue
            val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (left > 0) try { thread.join(left) } catch (_: InterruptedException) { }
        }
        val stopped = sender?.isAlive != true && worker?.isAlive != true
        if (stopped) {
            sender = null
            worker = null
            activeSocket = null
            out = null
            keyProvider = null
            lastSnapshot = null
            adapterStatus = null
            queue.clear()
        }
        return stopped
    }

    fun ensureStarted(key: (() -> ByteArray?)? = null) {
        if (key != null) keyProvider = key
        if (!running.compareAndSet(false, true)) return
        sender = Thread(::sendLoop, "duo-chess-bridge-send").apply {
            isDaemon = true
            start()
        }
        worker = Thread(::connectLoop, "duo-chess-bridge").apply {
            isDaemon = true
            start()
        }
    }

    fun sendPosition(
        fen: String?, userColor: String?, turnColor: String?, moves: List<String>,
        gameId: String?, end: GameEnd?, clocks: MatchClocks?, rendered: Boolean,
    ) {
        val obj = JSONObject().apply {
            put("t", "position")
            put("fen", fen ?: "")
            put("user", userColor ?: "")
            put("turn", turnColor ?: "")
            put("moves", moves.joinToString(" "))
            put("game", gameId)
            if (rendered) put("rendered", true)
            put("end", end?.reason)
            put("outcome", end?.outcome)
            if (clocks != null) {
                put("whiteMs", clocks.whiteMs)
                put("blackMs", clocks.blackMs)
                put("clockAt", clocks.sampledAtMs)
            }
        }
        synchronized(snapshotLock) {
            val changedBoard = lastSnapshot?.optString("fen") != fen
            lastSnapshot = obj
            enqueue(obj)
            if (changedBoard && out == null) synchronized(reconnect) { reconnect.notify() }
        }
    }

    fun sendAck(uci: String) {
        enqueue(JSONObject().apply {
            put("t", "ack")
            put("drawn", uci)
        })
    }

    fun sendAdapterStatus(status: String) = synchronized(snapshotLock) {
        val update = JSONObject().put("t", "adapter").put("status", status)
        adapterStatus = update
        enqueue(update)
    }

    /**
     * Ask the companion to guide the user manually (banner + event). Codes:
     * "promotion" (ask the user to promote to the piece in the UCI suffix),
     * "stuck" (taps didn't land — ask user to play the move).
     */
    fun sendHelp(code: String, uci: String, gameId: String?, fen: String) {
        enqueue(JSONObject().apply {
            put("t", "help")
            put("code", code)
            put("move", uci)
            put("game", gameId)
            put("fen", fen)
        })
        MainHook.log("asked companion for manual help: $code $uci")
    }

    /** Enqueue only; never touches the socket, never blocks the caller. */
    private fun enqueue(obj: JSONObject) {
        val frame = Frame(out ?: return, obj)
        while (!queue.offer(frame)) {
            queue.poll()
            if (out == null) return
        }
    }

    /** The ONLY thread that performs socket writes. */
    private fun sendLoop() {
        while (running.get()) {
            val frame = try { queue.take() } catch (_: InterruptedException) { return }
            if (frame.target !== out) continue
            val bytes = (frame.data.toString() + "\n").toByteArray(Charsets.UTF_8)
            synchronized(writeLock) {
                if (frame.target !== out) return@synchronized
                try {
                    frame.target.write(bytes)
                    frame.target.flush()
                } catch (_: Exception) {
                    activeSocket?.wakeIo()
                }
            }
        }
    }

    private fun connectLoop() {
        var backoff = 750L
        var lastFailure = 0L
        var knownKey: ByteArray? = null
        while (running.get()) {
            var socket: Socket? = null
            try {
                socket = Socket()
                activeSocket = socket
                if (!running.get()) return
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress("127.0.0.1", PORT), 2500)
                socket.soTimeout = 4000
                val input = LineReader(socket.getInputStream())
                val output = socket.getOutputStream()
                val key = try { keyProvider?.invoke() } catch (_: Exception) { null }
                // A transient binder failure must not downgrade a paired session.
                if (key != null) knownKey = key
                BridgeHandshake.connect(input, output, knownKey)
                socket.soTimeout = 0
                if (!running.get()) return
                MainHook.log("bridge connected to companion")
                synchronized(snapshotLock) {
                    out = output
                    adapterStatus?.let { enqueue(it) }
                    lastSnapshot?.let { enqueue(it) }
                }
                backoff = 750L
                lastFailure = 0
                readLoop(input)
            } catch (e: Exception) {
                val now = System.nanoTime()
                if (running.get() && (lastFailure == 0L || now - lastFailure >= 60_000_000_000L)) {
                    MainHook.log("bridge waiting for companion (${e.javaClass.simpleName})")
                    lastFailure = now
                }
            } finally {
                val wasConnected = out != null
                out = null
                // A delayed destination tap must not run after the service
                // has been stopped or the companion connection has died.
                if (wasConnected && HookRuntime.active) CommandLoop.cancelPendingMove()
                socket?.wakeIo()
                synchronized(writeLock) { try { socket?.close() } catch (_: Exception) {} }
                queue.clear()
                activeSocket = null
            }
            if (!running.get()) return
            try {
                // A new game should not wait out an old connection backoff.
                synchronized(reconnect) { if (running.get()) reconnect.wait(backoff) }
            } catch (_: InterruptedException) {
                return
            }
            backoff = (backoff * 2).coerceAtMost(10_000L)
        }
    }

    private fun readLoop(reader: LineReader) {
        while (running.get()) {
            val line = reader.readLine() ?: break
            if (!running.get()) return
            try {
                val cmd = cmdFromJson(line) ?: continue
                CommandLoop.handleCommand(cmd)
            } catch (t: Exception) {
                MainHook.log("command handling: $t")
            }
        }
    }

    private fun cmdFromJson(line: String): Map<String, String>? {
        val o = try {
            JSONObject(line)
        } catch (_: Throwable) {
            return null
        }
        val out = mutableMapOf<String, String>()
        for (key in o.keys()) {
            val v = o.opt(key) ?: continue
            out[key] = v.toString()
        }
        if (out.isEmpty()) return null
        // Normalize to the legacy command shape: {"cmd":...,"move":...,"fen":...,"autoplay":...}
        // Any "t" doubles as the command name when "cmd" is absent (covers "play").
        val t = out["t"]
        if (t != null && !out.containsKey("cmd")) out["cmd"] = t
        return out
    }
}

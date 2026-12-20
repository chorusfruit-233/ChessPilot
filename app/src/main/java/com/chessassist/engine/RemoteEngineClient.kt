package com.chessassist.engine

import android.util.Log
import com.chessassist.BridgeSettings
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject

/**
 * One connection per game. The search owner writes commands and consumes
 * replies in order. Other threads may wake or close it, but never touch UCI
 * state or send an unscoped stop against a subsequent search.
 */
internal class RemoteEngineClient : EngineClient {
    private val owner = Any()
    private val connection = AtomicReference<Socket?>()
    private val activePonder = AtomicReference<AtomicBoolean?>()
    @Volatile private var replies: EngineReplies? = null
    @Volatile private var retired = false
    private var reqId = 0
    private var protocol = 1

    @Volatile override var loadedNnue: String? = null
        private set
    @Volatile override var lastThreads = 0
        private set
    @Volatile override var lastHashMb = 0
        private set
    override val lastBerserk = false
    @Volatile var lastRttMs = 0L
        private set
    @Volatile var reconnectAfterCancel = false
        private set

    override fun isRunning() = connection.get()?.isClosed == false && replies?.open == true

    override fun start() = synchronized(owner) {
        val host = BridgeSettings.pcHost.trim()
        require(host.isNotEmpty()) { "未设置电脑 IP" }
        check(!retired && connection.get() == null) { "Remote engine is retired or already started" }
        val socket = Socket()
        connection.set(socket)
        try {
            check(!retired) { "Remote engine stopped during startup" }
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.connect(InetSocketAddress(host, BridgeSettings.pcPort), 2500)
            val stream = EngineReplies(socket.getInputStream(), "pc-engine-output") {
                try { socket.close() } catch (_: IOException) {}
            }
            replies = stream
            send(JSONObject().put("t", "info"))
            val info = receive(stream, after(5500)) ?: throw IOException("电脑引擎启动超时")
            check(info.optString("t", "info") == "info" && info.has("name")) { "无效的引擎信息" }
            protocol = info.optInt("protocol", 1)
            loadedNnue = "remote " + info.optString("name", "?").take(100)
            lastThreads = info.optInt("threads", 0)
            lastHashMb = info.optInt("hash", 0)
            val start = System.nanoTime()
            send(JSONObject().put("t", "ping"))
            check(receive(stream, after(2000))?.optString("t") == "pong") { "电脑引擎未响应" }
            lastRttMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            reconnectAfterCancel = false
        } catch (failure: Throwable) {
            stop()
            throw failure
        }
    }

    override fun stop() {
        retired = true
        val socket = connection.getAndSet(null)
        replies?.abort()
        try { socket?.close() } catch (_: IOException) {}
    }

    private fun send(request: JSONObject) {
        val output = connection.get()?.getOutputStream() ?: throw IOException("未连接")
        output.write((request.toString() + "\n").toByteArray(Charsets.UTF_8))
        output.flush()
    }

    private fun receive(stream: EngineReplies, deadline: Long): JSONObject? {
        val line = stream.next(deadline) ?: return null
        return if (line.isEmpty()) JSONObject() else JSONObject(line)
    }

    private fun result(obj: JSONObject): BestMove? {
        val move = obj.optString("uci")
        if (move != "(none)" && !PositionRules.isMove(move)) return null
        fun number(key: String) = obj.optLong(key, -1).takeIf { it >= 0 }
        return BestMove(
            uci = move,
            ponder = obj.optString("ponder").takeIf(PositionRules::isMove),
            scoreCp = if (obj.isNull("scoreCp")) null else obj.optInt("scoreCp"),
            depth = obj.optInt("depth", 0).coerceIn(0, 256),
            isMate = obj.optBoolean("isMate", false),
            positionFen = obj.optString("fen").takeIf { !obj.isNull("fen") && it.length in 20..110 },
            stats = SearchStats(number("timeMs"), number("nps"), number("nodes")),
        )
    }

    override fun analyse(
        fen: String, movetimeMs: Long, depth: Int, searchMoves: List<String>, cancelled: AtomicBoolean,
        history: PlayedLine?,
    ) = search(fen, movetimeMs, depth, searchMoves, null, cancelled, history, null)

    override fun ponder(
        fen: String, ponderMove: String, movetimeMs: Long, depth: Int, stopFlag: AtomicBoolean,
        history: PlayedLine?, onUpdate: (BestMove) -> Unit,
    ) = search(fen, movetimeMs, depth, emptyList(), ponderMove, stopFlag, history, onUpdate)

    private fun search(
        fen: String, movetimeMs: Long, depth: Int, moves: List<String>, prediction: String?,
        cancelled: AtomicBoolean, history: PlayedLine?, update: ((BestMove) -> Unit)?,
    ): BestMove? = synchronized(owner) {
        val stream = replies ?: return null
        if (!isRunning() || cancelled.get() || !validSearch(fen, movetimeMs, depth, moves, prediction)) return null
        val id = ++reqId
        if (prediction != null) activePonder.set(cancelled)
        try {
            send(JSONObject().apply {
                put("t", if (prediction == null) "analyse" else "ponder")
                put("id", id)
                put("fen", fen)
                put("movetimeMs", movetimeMs)
                put("depth", depth)
                if (protocol >= 2 && history?.fen == fen) {
                    put("historyFen", history.root)
                    put("historyMoves", JSONArray(history.moves))
                }
                if (moves.isNotEmpty()) put("searchMoves", JSONArray(moves))
                if (prediction != null) {
                    put("ponderMove", prediction)
                    put("bounded", true)
                    if (protocol >= 2) put("autoResult", true)
                }
            })
            collect(stream, id, movetimeMs, depth, cancelled, update)
        } catch (e: Exception) {
            reconnectAfterCancel = cancelled.get()
            if (!reconnectAfterCancel) Log.w("RemoteEngine", "Remote request failed", e)
            stop()
            if (e is InterruptedException) Thread.currentThread().interrupt()
            null
        } finally {
            if (prediction != null) activePonder.compareAndSet(cancelled, null)
        }
    }

    private fun collect(
        stream: EngineReplies, id: Int, moveMs: Long, depth: Int,
        cancelled: AtomicBoolean, update: ((BestMove) -> Unit)?,
    ): BestMove? {
        val ponder = update != null
        val budget = if (depth > 0) PonderSession.SEARCH_TIMEOUT_MS else moveMs
        // Protocol 1 requires the phone to request the final result. Protocol 2
        // sends it after Stockfish stops naturally, without a round trip.
        var needsHit = ponder && protocol < 2
        var deadline = after(if (needsHit) budget else budget + RESPONSE_GRACE_MS)
        var depthReached = false
        while (true) {
            if (cancelled.get()) {
                if (!ponder && protocol < 2) {
                    // Older servers cannot read commands during a foreground search.
                    reconnectAfterCancel = true
                    stop()
                } else drainCancelled(stream)
                return null
            }
            if (needsHit && (depthReached || System.nanoTime() - deadline >= 0)) {
                send(JSONObject().put("t", "ponderhit").put("id", ++reqId))
                needsHit = false
                deadline = after(RESPONSE_GRACE_MS)
            }
            val frame = receive(stream, deadline)
            if (frame == null) {
                if (needsHit) continue
                throw IOException("电脑搜索超时")
            }
            val kind = frame.optString("t")
            if (kind.isEmpty()) continue
            if (frame.optInt("id", -1) != id) continue
            when (kind) {
                "error" -> throw IOException(frame.optString("message").take(160))
                "result" -> return if (cancelled.get()) null else result(frame)
                "ponder_info" -> if (update != null && !cancelled.get()) {
                    val preview = result(frame) ?: continue
                    update(preview)
                    if (depth > 0 && preview.depth >= depth) depthReached = true
                }
            }
        }
    }

    /** Acknowledgement orders both queued PVs and a late final result before reuse. */
    private fun drainCancelled(stream: EngineReplies) {
        val id = ++reqId
        send(JSONObject().put("t", "stop").put("id", id))
        val end = after(850)
        while (true) {
            val frame = receive(stream, end) ?: throw IOException("停止远程搜索超时")
            if (frame.optString("t") == "stopped" && frame.optInt("id", -1) == id) return
        }
    }

    override fun stopPonder() {
        activePonder.get()?.set(true)
        wakeReader()
    }

    override fun wakeReader() {
        replies?.wake()
    }

    private fun after(ms: Long) = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)

    private companion object {
        const val RESPONSE_GRACE_MS = 4000L
    }
}

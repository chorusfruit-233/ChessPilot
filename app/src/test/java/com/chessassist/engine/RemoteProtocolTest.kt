package com.chessassist.engine

import com.chessassist.BridgeSettings
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class RemoteProtocolTest {
    private val source = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1"
    private val target = "rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR w KQkq - 0 2"
    private val loopback = InetAddress.getByName("127.0.0.1")

    private fun connected(port: Int, run: (RemoteEngineClient) -> Unit) {
        val oldHost = BridgeSettings.pcHost
        val oldPort = BridgeSettings.pcPort
        val client = RemoteEngineClient()
        try {
            BridgeSettings.pcHost = "127.0.0.1"
            BridgeSettings.pcPort = port
            client.start()
            run(client)
        } finally {
            client.stop()
            BridgeSettings.pcHost = oldHost
            BridgeSettings.pcPort = oldPort
        }
    }

    @Test(timeout = 30000) fun nativePonderCancelAndRestrictedSearchReuseOnePCConnection() {
        val binary = System.getenv("STOCKFISH_BIN")
        assumeTrue("Set STOCKFISH_BIN for native remote tests", !binary.isNullOrBlank())
        val script = listOf(File("../pc/pc_engine.py"), File("pc/pc_engine.py")).first { it.isFile }
        // Serve exactly one connection and wait for the Python owner to reap
        // its native process. Binding port zero avoids an ephemeral-port race.
        val pc = ProcessBuilder("python3", "-c", """
            import socket, sys
            from pc_engine import Engine, handle_conn
            with socket.socket() as listener:
                listener.bind(("127.0.0.1", 0))
                listener.listen(1)
                listener.settimeout(8)
                print(listener.getsockname()[1], flush=True)
                conn, addr = listener.accept()
                engine = Engine(sys.argv[1], 1, 16, 3000, 40)
                handle_conn(conn, addr, engine)
                assert engine.proc is None
        """.trimIndent(), File(requireNotNull(binary)).absolutePath)
            .directory(script.absoluteFile.parentFile).redirectErrorStream(true).start()
        try {
            pc.inputStream.bufferedReader().use { log ->
                val port = log.readLine().toInt()
                connected(port) { client ->
                    assertEquals(1, client.lastThreads)
                    assertEquals(16, client.lastHashMb)
                    var updates = 0
                    val hit = client.ponder(source, "e7e5", 2000, 6, AtomicBoolean()) { updates++ }
                    assertTrue(updates > 0)
                    assertEquals(target, hit?.positionFen)
                    assertEquals(6, hit?.depth)
                    assertNotNull(hit?.scoreCp)
                    assertTrue(requireNotNull(hit?.stats?.nodes) > 0)
                    repeat(6) {
                        val progress = CountDownLatch(1)
                        val interrupted = FutureTask {
                            client.ponder(source, "e7e5", 100, 80, AtomicBoolean()) {
                                if (it.depth >= 3) progress.countDown()
                            }
                        }
                        thread(isDaemon = true) { interrupted.run() }
                        assertTrue(progress.await(3, TimeUnit.SECONDS))
                        client.stopPonder()
                        val move = client.analyse(source, 80, 3, listOf("c7c5"))
                        assertNull(interrupted.get(2, TimeUnit.SECONDS))
                        assertEquals("c7c5", move?.uci)
                        assertEquals(3, move?.depth)
                        assertTrue(client.isRunning())
                    }
                    assertNotNull(client.analyse(target, 120, 0))
                    val sequence = listOf("g1f3", "b8c6", "f3g1", "c6b8")
                    val repeated = target.replace("0 2", "4 4")
                    val history = PlayedLine(target, sequence, repeated)
                    assertEquals(repeated, client.analyse(repeated, 1, 4, history = history)?.positionFen)
                    val reply = client.ponder(repeated, "g1f3", 1, 5, AtomicBoolean(), history) {}
                    assertEquals(5, reply?.depth)
                    assertEquals(CheckedPosition(repeated, PositionRules.load(repeated)!!).after("g1f3"),
                        reply?.positionFen)
                    assertFalse(client.reconnectAfterCancel)
                }
                assertTrue("Server did not reap Stockfish", pc.waitFor(4, TimeUnit.SECONDS))
                assertEquals(log.readText(), 0, pc.exitValue())
            }
        } finally {
            pc.destroy()
            if (!pc.waitFor(2, TimeUnit.SECONDS)) pc.destroyForcibly()
        }
    }

    @Test fun foregroundCancellationDrainsLateResultsAndKeepsPartialFrames() {
        ServerSocket(0, 1, loopback).use { server ->
            server.soTimeout = 5000
            val searching = CountDownLatch(1)
            val peer = FutureTask {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val input = socket.getInputStream().bufferedReader()
                    val output = socket.getOutputStream()
                    fun command() = JSONObject(input.readLine())
                    fun send(message: String) = output.write(message.toByteArray())
                    assertEquals("info", command().getString("t"))
                    send("{\"t\":\"info\",\"protocol\":2,\"name\":\"test\"}\n")
                    assertEquals("ping", command().getString("t"))
                    send("{\"t\":\"pong\"}\n")
                    val old = command().getInt("id")
                    searching.countDown()
                    val stop = command()
                    assertEquals("stop", stop.getString("t"))
                    val stopId = stop.getInt("id")
                    send("{\"t\":\"result\",\"id\":$old,\"uci\":\"a7a5\"}\n")
                    send("{\"t\":\"stopped\",\"id\":$stopId}\n")
                    val next = command().getInt("id")
                    send("{\"t\":\"result\",\"id\":$old,\"uci\":\"d7d5\"}\n")
                    send("{\"t\":\"result\",\"id\":$next,\"uci\":\"c7")
                    // Longer than a poll interval in the legacy client.
                    Thread.sleep(320)
                    send("c5\",\"depth\":8}\n")
                }
            }
            thread(isDaemon = true) { peer.run() }
            connected(server.localPort) { client ->
                val flag = AtomicBoolean()
                val old = FutureTask { client.analyse(source, 10000, 35, cancelled = flag) }
                thread(isDaemon = true) { old.run() }
                assertTrue(searching.await(3, TimeUnit.SECONDS))
                flag.set(true)
                client.wakeReader()
                assertNull(old.get(2, TimeUnit.SECONDS))
                assertEquals("c7c5", client.analyse(source, 500)?.uci)
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }
}

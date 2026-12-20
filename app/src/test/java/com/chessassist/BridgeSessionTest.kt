package com.chessassist

import com.chessassist.engine.EngineLoop
import io.github.a1175815821.chesspilot.BridgeClient
import io.github.a1175815821.chesspilot.BridgeHandshake
import io.github.a1175815821.chesspilot.LineReader
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.net.Socket
import java.util.concurrent.TimeUnit

/** Real loopback sockets, the production hook client and the production app listener. */
class BridgeSessionTest {
    private val board = "7k/P7/6K1/8/8/8/8/8 w - - 0 1"
    private val key = requireNotNull(BridgeHandshake.decode(BridgeHandshake.newKey()))

    @Before fun start() {
        EngineLoop.stop()
        assertTrue(BridgeClient.stopForReload())
        BridgeServer.start()
    }

    @After fun cleanup() {
        BridgeServer.stop()
        assertTrue(BridgeClient.stopForReload())
        EngineLoop.stop()
        // The production key remains in memory across service restarts.
        BridgeServer.javaClass.getDeclaredField("authKey").apply {
            isAccessible = true
            set(BridgeServer, null)
        }
    }

    private fun socket() = Socket("127.0.0.1", BridgeServer.PORT).apply { soTimeout = 3000 }

    private fun awaitState(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(10)
        if (!condition()) fail("Unexpected state: " + EngineLoop.statusText() + EngineLoop.recentEvents())
    }

    @Test fun silentPendingPeersCannotClaimTheSessionAndUnpairedClientsCannotReplaceIt() {
        BridgeServer.configureAuthentication(key)
        socket().use {
            assertFalse(BridgeServer.hookConnected())
            socket().use { peer ->
                val reader = LineReader(peer.getInputStream())
                BridgeHandshake.connect(reader, peer.getOutputStream(), key)
                awaitState { BridgeServer.hookVerified() }
                socket().use { unsigned ->
                    unsigned.getOutputStream().write("{\"t\":\"adapter\",\"status\":\"other\"}\n".toByteArray())
                    assertEquals(-1, unsigned.getInputStream().read())
                }
                socket().use { other ->
                    val otherKey = requireNotNull(BridgeHandshake.decode(BridgeHandshake.newKey()))
                    assertThrows(IllegalStateException::class.java) {
                        BridgeHandshake.connect(LineReader(other.getInputStream()), other.getOutputStream(), otherKey)
                    }
                }
                BridgeServer.pushClear("active")
                assertEquals("active", JSONObject(reader.readLine()!!).getString("game"))
                assertFalse(EngineLoop.snapshot().hookLine.contains("other"))
            }
        }
        awaitState { !BridgeServer.hookConnected() }
    }

    @Test fun bindingAfterLegacyConnectionRenegotiatesAndNewHookReplaysItsPosition() {
        socket().use { peer ->
            BridgeHandshake.connect(LineReader(peer.getInputStream()), peer.getOutputStream(), null)
            awaitState { BridgeServer.hookConnected() }
            assertFalse(BridgeServer.hookVerified())
            BridgeServer.configureAuthentication(key)
            assertEquals(-1, peer.getInputStream().read())
        }
        awaitState { !BridgeServer.hookConnected() }
        BridgeClient.sendAdapterStatus("测试棋盘")
        BridgeClient.sendPosition(board, "w", "w", emptyList(), "session1", null, null, true)
        BridgeClient.ensureStarted { key }
        awaitState { BridgeServer.hookVerified() && EngineLoop.snapshot().fen == board }
        assertTrue(EngineLoop.snapshot().hookLine.contains("测试棋盘"))
        BridgeServer.stop()
        EngineLoop.stop()
        BridgeServer.start()
        awaitState { BridgeServer.hookVerified() && EngineLoop.snapshot().fen == board }
    }

    @Test fun stopAndHotReloadDoNotRetainAnOldReaderOrOldSnapshot() {
        BridgeServer.configureAuthentication(key)
        repeat(4) { index ->
            BridgeClient.ensureStarted { key }
            BridgeClient.sendAdapterStatus("第" + index + "次加载")
            awaitState { BridgeServer.hookVerified() && EngineLoop.snapshot().hookLine.contains("第" + index) }
            assertEquals("-", EngineLoop.snapshot().fen)
            BridgeClient.sendPosition(board, "w", "w", emptyList(), "game$index", null, null, true)
            awaitState { EngineLoop.snapshot().fen == board }
            assertTrue(BridgeClient.stopForReload())
            awaitState { !BridgeServer.hookConnected() }
            BridgeServer.stop()
            EngineLoop.stop()
            BridgeServer.start()
        }
    }
}

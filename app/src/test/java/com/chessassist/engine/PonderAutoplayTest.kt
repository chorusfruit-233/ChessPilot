package com.chessassist.engine

import com.chessassist.BridgeServer
import com.chessassist.BridgeSettings
import com.chessassist.PonderLimits
import io.github.a1175815821.chesspilot.BridgeClient
import io.github.a1175815821.chesspilot.BridgePublisher
import io.github.a1175815821.chesspilot.GameEnd
import io.github.a1175815821.chesspilot.StateBridge
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Execute the real worker and inspect the actual command sent to the hook. */
class PonderAutoplayTest {
    private val source = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1"
    private val target = "rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR w KQkq - 0 2"
    private val history = listOf("e2e4")
    private val main = FakeEngine()
    private val ponder = main
    private var worker: Thread? = null

    private fun field(owner: Any, name: String) = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun set(owner: Any, name: String, value: Any?) = field(owner, name).set(owner, value)
    @Suppress("UNCHECKED_CAST")
    private fun <T> get(owner: Any, name: String): T = field(owner, name).get(owner) as T

    @Before fun setup() {
        EngineLoop.stop()
        BridgeSettings.autoPlayEnabled = true
        BridgeSettings.ponderEnabled = true
        BridgeSettings.ponderLimits = PonderLimits()
        BridgeSettings.backend = BridgeSettings.BACKEND_LOCAL
        set(EngineLoop, "client", main)
        set(EngineLoop, "lastPonderHit", null)
        set(EngineLoop, "lastResultFromPonder", false)
        set(EngineLoop, "lastPonderMove", "e7e5")
        val initialPosition = get<Any>(EngineLoop, "pending").javaClass.getDeclaredConstructor()
            .apply { isAccessible = true }.newInstance()
        set(EngineLoop, "pending", initialPosition)
        val session = PonderSession(source, "e7e5", history, startedAtNanos = System.nanoTime() - 1_000_000_000L)
        session.complete(BestMove("g1f3", "b8c6", 25, 18, positionFen = target))
        set(EngineLoop, "ponderSession", session)
        synchronized(get<Any>(BridgeServer, "sendLock")) {
            get<ArrayDeque<JSONObject>>(BridgeServer, "pendingQueue").clear()
        }
        BridgePublisher.resetPosition()
    }

    @After fun cleanup() {
        EngineLoop.stop()
        worker?.join(2000)
        assertFalse("Engine worker leaked", worker?.isAlive == true)
        BridgeSettings.autoPlayEnabled = false
        BridgeSettings.ponderEnabled = false
        BridgeSettings.ponderLimits = PonderLimits()
    }

    private fun startWorker() {
        get<AtomicBoolean>(EngineLoop, "running").set(true)
        val generation = get<Long>(EngineLoop, "workerGen")
        val loop = EngineLoop.javaClass.getDeclaredMethod("runLoop", java.lang.Long.TYPE).apply { isAccessible = true }
        worker = Thread { loop.invoke(EngineLoop, generation) }
        set(EngineLoop, "worker", worker)
        worker!!.start()
    }

    private fun waitForCommand(): JSONObject {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (System.nanoTime() < deadline) {
            val command = synchronized(get<Any>(BridgeServer, "sendLock")) {
                get<ArrayDeque<JSONObject>>(BridgeServer, "pendingQueue")
                    .firstOrNull { it.optString("t") == "bestmove" }
            }
            if (command != null) return command
            Thread.sleep(10)
        }
        fail("No autoplay command; events=${EngineLoop.recentEvents()}")
        error("unreachable")
    }

    private fun waitForGameEnd(): JSONObject {
        val deadline = System.nanoTime() + 2_000_000_000L
        while (System.nanoTime() < deadline) {
            commands().firstOrNull { it.optString("t") == "game_end" }?.let { return it }
            Thread.sleep(10)
        }
        error("No terminal command; events=${EngineLoop.recentEvents()}")
    }

    private fun commands(): List<JSONObject> = synchronized(get<Any>(BridgeServer, "sendLock")) {
        get<ArrayDeque<JSONObject>>(BridgeServer, "pendingQueue").toList()
    }

    private fun deliver(snapshot: JSONObject) {
        val reader = BridgeServer.javaClass.getDeclaredMethod("handleLine", String::class.java)
            .apply { isAccessible = true }
        reader.invoke(BridgeServer, snapshot.toString())
    }

    @Test(timeout = 5000) fun lossOfBoardClosesTheEngineDuringHandshake() {
        val oldHost = BridgeSettings.pcHost
        val oldPort = BridgeSettings.pcPort
        try {
            java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 2500
                BridgeSettings.backend = BridgeSettings.BACKEND_REMOTE
                BridgeSettings.pcHost = "127.0.0.1"
                BridgeSettings.pcPort = server.localPort
                set(EngineLoop, "client", null)
                EngineLoop.onPosition(target, "w", "w", emptyList(), "connecting")
                startWorker()
                server.accept().use { socket ->
                    socket.soTimeout = 1500
                    val reader = socket.getInputStream().bufferedReader()
                    assertEquals("info", JSONObject(reader.readLine()).getString("t"))
                    // Never answer info. The initial 5.5 s timeout must not be needed.
                    EngineLoop.onHookDisconnected()
                    assertNull(reader.readLine())
                    assertNull(get<Any?>(EngineLoop, "client"))
                    assertNull(EngineLoop.lastError)
                    assertEquals(EngineLoop.STATE_RUNNING, EngineLoop.engineState)
                }
            }
        } finally {
            BridgeSettings.backend = BridgeSettings.BACKEND_LOCAL
            BridgeSettings.pcHost = oldHost
            BridgeSettings.pcPort = oldPort
        }
    }

    @Test fun staleHelpDoesNotCancelAnotherGamesAutoplay() {
        main.analysisResult = BestMove("g1f3", null, 20, 16)
        EngineLoop.onPosition(target, "w", "w", emptyList(), "playing", rendered = true)
        startWorker()
        val uci = waitForCommand().getString("move")
        assertTrue(EngineLoop.snapshot().autoDispatched)
        EngineLoop.onNeedHelp("stuck", uci, "another", target)
        EngineLoop.onNeedHelp("stuck", uci, "playing", source)
        assertTrue(EngineLoop.snapshot().autoDispatched)
        EngineLoop.onNeedHelp("stuck", uci, "playing", target)
        assertFalse(EngineLoop.snapshot().autoDispatched)
    }

    @Test fun assignedBlackWaitsForWhiteDespiteTheOpeningModelsOrientation() {
        val board = StateBridge()
        val controller = Any()
        val setup = NativeSetup(target, emptyList(), true)
        board.onPlayerColor(controller, NativeColor.BLACK)
        board.onBoardSetup(
            controller, model = setup,
            liveState = NativeState(NativeFen(target), setup, NativeColor.WHITE, NativeColor.WHITE, emptyList()),
        )
        assertEquals("b", board.lastUserColor)
        assertNull(board.tapOrientation(board.gameId, target))
        deliver(get(BridgeClient, "lastSnapshot"))
        main.analysisResult = BestMove("e7e5", null, 20, 16)
        startWorker()
        Thread.sleep(550)
        assertEquals("b", EngineLoop.snapshot().userColor)
        assertEquals(0, main.analyses.get())
        assertTrue(commands().none { it.optString("t") == "bestmove" })

        val saved = HashMap<String, Any>()
        board.saveForReload(saved)
        val restored = StateBridge()
        restored.restoreAfterReload(saved, controller)
        restored.onGameState(
            NativeState(NativeFen(source), setup, NativeColor.WHITE, NativeColor.BLACK, listOf(NativeMove("e2e4"))),
        )
        assertEquals("b", restored.lastUserColor)
        assertEquals("w", restored.tapOrientation(restored.gameId, source))
        deliver(get(BridgeClient, "lastSnapshot"))
        val command = waitForCommand()
        assertEquals(source, command.getString("fen"))
        assertEquals("e7e5", command.getString("move"))
        assertEquals("1", command.getString("autoplay"))
        assertEquals("b", EngineLoop.lastScoreUser)
    }

    @Test fun colorCorrectionCancelsAWhiteSearchEvenWhenTheFenDoesNotChange() {
        val board = StateBridge()
        val controller = Any()
        val setup = NativeSetup(target, emptyList(), true)
        board.onBoardSetup(controller, model = setup)
        assertEquals("w", board.tapOrientation(board.gameId, target))
        deliver(get(BridgeClient, "lastSnapshot"))
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val returned = CountDownLatch(1)
        main.onAnalyse = {
            entered.countDown()
            check(cancelled.await(3, TimeUnit.SECONDS))
            returned.countDown()
        }
        main.onStopEngine = { cancelled.countDown() }
        startWorker()
        try {
            assertTrue("White analysis never started", entered.await(3, TimeUnit.SECONDS))
            board.onPlayerColor(controller, NativeColor.BLACK)
            assertNull(board.tapOrientation(board.gameId, target))
            deliver(get(BridgeClient, "lastSnapshot"))
            assertTrue("Correction did not stop the old search", returned.await(2, TimeUnit.SECONDS))
            assertEquals("b", EngineLoop.snapshot().userColor)
            EngineLoop.playPendingBestmove()
            assertTrue(commands().none { it.optString("t") in listOf("bestmove", "play") })
        } finally {
            cancelled.countDown()
        }
    }

    @Test fun aFenWithoutTheAssignedColorCannotTriggerEitherPlayMode() {
        val board = StateBridge()
        board.onBoardSetup(Any())
        board.acceptExternalFen(target)
        assertNull(board.tapOrientation(board.gameId, target))
        deliver(get(BridgeClient, "lastSnapshot"))
        startWorker()
        assertEquals("0", waitForCommand().getString("autoplay"))
        EngineLoop.playPendingBestmove()
        assertNull(EngineLoop.snapshot().userColor)
        assertTrue(commands().none { it.optString("t") == "play" })
    }

    @Test fun openingSurvivesNativeSetupAndReachesTheEngineOverTheSocket() {
        val board = StateBridge()
        val model = NativeSetup(null, listOf(NativeMove("e2e4"), NativeMove("e7e5")), true)
        val controller = Any()
        // Duolingo constructs the live state inside setup, before the after hook.
        board.onGameState(NativeState(NativeFen(target), model, NativeColor.WHITE, NativeColor.WHITE, model.b))
        val provisionalId = board.gameId
        assertEquals(target, board.lastFen)
        board.onBoardSetup(controller, model = model) // The live getter did not return a state.
        assertNotEquals(provisionalId, board.gameId)
        assertTrue(board.canPlay(board.gameId, target))
        val opening = get<JSONObject>(BridgeClient, "lastSnapshot")
        assertEquals(board.gameId, opening.getString("game"))
        assertEquals(target, opening.getString("fen"))
        assertEquals("e2e4 e7e5", opening.getString("moves"))

        BridgeServer.start()
        try {
            BridgeClient.sendAdapterStatus("多邻国 6.106.3 · 棋盘接口已匹配")
            BridgeClient.ensureStarted()
            startWorker()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
            while (main.analyses.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue(BridgeServer.hookConnected())
            assertTrue(EngineLoop.snapshot().hookLine.contains("多邻国 6.106.3"))
            assertEquals(target, EngineLoop.snapshot().fen)
            assertEquals(1, main.analyses.get())
        } finally {
            val disconnected = BridgeClient.stopForReload()
            BridgeServer.stop()
            assertTrue("Hook bridge client did not stop", disconnected)
        }
    }

    @Test fun renamed1063GettersPublishFenAndHistory() {
        val board = StateBridge(fenGetter = "c", moveGetter = "d")
        val model = NativeSetup(null, emptyList(), true)
        val state = NativeState(
            NativeFen1063(target), model, NativeColor.WHITE, NativeColor.WHITE,
            listOf(NativeMove1063("e2e4"), NativeMove1063("e7e5")),
        )
        board.onBoardSetup(Any(), model = model, liveState = state)
        val position = get<JSONObject>(BridgeClient, "lastSnapshot")
        assertEquals(target, position.getString("fen"))
        assertEquals("e2e4 e7e5", position.getString("moves"))
        deliver(position)
        assertEquals(target, EngineLoop.snapshot().fen)
    }

    @Test fun openingWithoutFenDoesNotMarkAPositionAsReceived() {
        EngineLoop.onPosition(source, "w", "b", history, "has-position")
        assertTrue(EngineLoop.lastPositionAt > 0)
        deliver(JSONObject().put("t", "position").put("game", "opening").put("fen", ""))
        assertEquals(0L, EngineLoop.lastPositionAt)
        assertNull(EngineLoop.currentFen)
        assertNull(EngineLoop.snapshot().staleMinOrNull)
    }

    @Test fun setupModelSuppliesAnOpeningWhenNoStateCallbackRuns() {
        val board = StateBridge()
        val controller = Any()
        val model = NativeSetup(source, listOf(NativeMove("e2e4")), false)
        board.onBoardSetup(controller, model = model)
        val opening = get<JSONObject>(BridgeClient, "lastSnapshot")
        assertEquals(source, opening.getString("fen"))
        assertEquals("b", opening.getString("turn"))
        assertEquals("w", opening.getString("user"))
        assertEquals("e2e4", opening.getString("moves"))
        board.onGameState(NativeState(NativeFen(source), model, NativeColor.WHITE, NativeColor.BLACK, model.b))
        board.acceptExternalFen(target)
        board.onBoardSetup(controller, model = model)
        assertEquals(target, board.lastFen)

        val newController = Any()
        board.onBoardSetup(newController, model = NativeSetup(null, emptyList(), true))
        val startpos = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
        assertEquals(startpos, board.lastFen)
        assertEquals("w", board.lastUserColor)
        assertFalse(board.onBoardSetup(controller, model = NativeSetup(source, emptyList(), true)))
        assertEquals(startpos, board.lastFen)
    }

    @Test fun timeoutWithoutFenChangeCancelsAnalysisAndDiscardsItsLateReply() {
        val board = StateBridge()
        val controller = Any()
        board.onBoardSetup(controller)
        board.acceptExternalFen(target)
        assertTrue(board.canPlay(board.gameId, target))
        deliver(get(BridgeClient, "lastSnapshot"))
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val returned = CountDownLatch(1)
        main.onAnalyse = {
            entered.countDown()
            check(cancelled.await(3, TimeUnit.SECONDS))
            returned.countDown()
        }
        main.onStopEngine = { cancelled.countDown() }
        startWorker()
        try {
            assertTrue("Analysis never began", entered.await(3, TimeUnit.SECONDS))
            board.onGameEnd(controller, GameEnd("TIMEOUT", "WIN"))
            assertFalse(board.canPlay(board.gameId, target))
            val ended = get<JSONObject>(BridgeClient, "lastSnapshot")
            assertEquals(target, ended.getString("fen"))
            assertEquals("TIMEOUT", ended.getString("end"))
            deliver(ended)
            assertTrue("Terminal message did not stop the active search", returned.await(2, TimeUnit.SECONDS))

            // An unchanged live frame and an attempted manual replay cannot
            // clear the sticky result or revive the discarded recommendation.
            EngineLoop.onPosition(target, "w", "w", history + "e7e5", board.gameId)
            // A finished game parks the worker until a new board arrives.
            val deadline = System.nanoTime() + 1_000_000_000L
            while (worker?.state != Thread.State.WAITING && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals(Thread.State.WAITING, worker?.state)
            EngineLoop.playPendingBestmove()
            assertEquals("胜利 · 超时", EngineLoop.snapshot().gameResult)
            assertEquals("本局已停止", EngineLoop.snapshot().autoLine)
            assertTrue(commands().none { it.optString("t") in listOf("bestmove", "play", "ponder") })
            assertEquals(1, main.analyses.get())

            // Prove that a parked worker wakes on a new game, even at the same FEN.
            val next = FakeEngine()
            set(EngineLoop, "client", next)
            EngineLoop.onPosition(target, "w", "w", history + "e7e5", "after-timeout")
            assertEquals("after-timeout", waitForCommand().getString("game"))
            assertEquals(1, next.analyses.get())
        } finally {
            cancelled.countDown()
        }
    }

    @Test fun terminalSnapshotClearsQueuedAutoplayAndAnIdenticalFenInTheNextGameCanPlay() {
        EngineLoop.onPosition(target, "w", "w", emptyList(), "first-game")
        startWorker()
        assertEquals("first-game", waitForCommand().getString("game"))
        EngineLoop.onPosition(target, "w", "w", emptyList(), "first-game", GameEnd("RESIGNATION", "WIN"))
        assertTrue(commands().none { it.optString("t") == "bestmove" })
        assertNull(EngineLoop.snapshot().bestMove)
        EngineLoop.onPosition(source, "b", "b", emptyList(), "first-game")
        val finalBoard = EngineLoop.snapshot()
        assertEquals(target, finalBoard.fen)
        assertEquals("w", finalBoard.userColor)
        assertTrue(finalBoard.gameResult.contains("胜利"))

        val next = FakeEngine()
        set(EngineLoop, "client", next)
        EngineLoop.onPosition(target, "w", "w", emptyList(), "second-game")
        EngineLoop.onPosition(target, "w", "w", emptyList(), "first-game", GameEnd("CHECKMATE", "LOSS"))
        val command = waitForCommand()
        assertEquals("second-game", command.getString("game"))
        assertEquals("1", command.getString("autoplay"))
        assertEquals(1, main.analyses.get())
        assertEquals(1, next.analyses.get())
        assertNull(EngineLoop.snapshot().gameStatus)
    }

    @Test fun committedCheckmateStopsBotAutoplayBeforeTheMatchResultArrives() {
        val controller = Any()
        val setup = NativeSetup(target, emptyList(), true)
        val live = NativeState(NativeFen(target), setup, NativeColor.WHITE, NativeColor.WHITE, emptyList())
        val mateFen = "7k/6Q1/6K1/8/8/8/8/8 b - - 1 32"
        val mate = NativeState(NativeFen(mateFen), setup, NativeColor.WHITE, NativeColor.BLACK, listOf(NativeMove("g6g7")))
        val board = StateBridge(checkmatedKing = { if (it === mate) NativeColor.BLACK else null })
        board.onPlayerColor(controller, NativeColor.WHITE)
        board.onBoardSetup(controller, model = setup, liveState = live)
        deliver(get(BridgeClient, "lastSnapshot"))
        startWorker()
        assertEquals(board.gameId, waitForCommand().getString("game"))

        // Creation of a tentative terminal state is not itself a game result.
        board.onGameState(mate)
        assertTrue(board.canPlay(board.gameId, mateFen))
        assertFalse(board.onRenderedState(controller, mate))
        assertNull(board.tapOrientation(board.gameId, target))
        val result = get<JSONObject>(BridgeClient, "lastSnapshot")
        assertEquals("CHECKMATE", result.getString("end"))
        assertEquals("WIN", result.getString("outcome"))
        assertEquals(mateFen, result.getString("fen"))
        deliver(result)

        board.onBoardSetup(controller, model = setup, liveState = live)
        assertFalse(board.canPlay(board.gameId, target))
        assertEquals("胜利 · 将死", EngineLoop.snapshot().gameResult)
        EngineLoop.playPendingBestmove()
        assertTrue(commands().none { it.optString("t") in listOf("bestmove", "play", "ponder") })
    }

    @Test fun checkmatedPlayerCannotTapOnTheirTerminalTurn() {
        val mateFen = "7k/6Q1/6K1/8/8/8/8/8 b - - 1 32"
        val board = StateBridge(checkmatedKing = { NativeColor.BLACK })
        val owner = Any()
        val setup = NativeSetup(mateFen, emptyList(), true)
        board.onPlayerColor(owner, NativeColor.BLACK)
        board.onBoardSetup(owner, liveState = NativeState(
            NativeFen(mateFen), setup, NativeColor.WHITE, NativeColor.BLACK, emptyList(),
        ))
        val result = get<JSONObject>(BridgeClient, "lastSnapshot")
        assertEquals("CHECKMATE", result.getString("end"))
        assertEquals("LOSS", result.getString("outcome"))
        assertNull(board.tapOrientation(board.gameId, mateFen))
    }

    @Test fun endingDuringPonderClearsItsCacheAndFutureGuesses() {
        EngineLoop.onPosition(source, "w", "b", history, "ponder-game")
        ponder.start()
        set(EngineLoop, "lastPonderMove", "e7e5")
        val entered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        ponder.onPonder = { flag, update ->
            update(BestMove("g1f3", null, 20, 18, positionFen = target))
            entered.countDown()
            val limit = System.nanoTime() + 3_000_000_000L
            while (!flag.get() && System.nanoTime() < limit) Thread.sleep(5)
            if (flag.get()) finished.countDown()
        }
        startWorker()
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        EngineLoop.onPosition(source, "w", "b", history, "ponder-game", GameEnd("AGREEMENT", "DRAW"))
        assertTrue("Ponder flag was not cancelled", finished.await(2, TimeUnit.SECONDS))
        assertEquals("和棋 · 协议和棋", EngineLoop.snapshot().gameResult)
        assertEquals("本局已停止", EngineLoop.ponderLine())
        assertNull(get<PonderSession?>(EngineLoop, "ponderSession"))
        assertTrue(commands().none { it.optString("t") == "ponder" })
    }

    @Test fun gameOverSurvivesResyncAndReloadButANewMiniMatchCanPlay() {
        val controller = Any()
        val original = StateBridge()
        original.onBoardSetup(controller, "mini-one")
        original.acceptExternalFen(target)
        val oldGameId = original.gameId
        assertTrue(original.canPlay(oldGameId, target))
        original.onGameEnd(Any(), GameEnd("TIMEOUT"))
        assertTrue(original.canPlay(oldGameId, target))
        original.onGameEnd(controller, GameEnd("REPETITION", "DRAW"))
        original.onGameEnd(controller, GameEnd("LEFT_BOARD"))
        original.onBoardSetup(controller) // Same-controller resync.
        original.acceptExternalFen(source)
        assertFalse(original.canPlay(oldGameId, target))
        val saved = HashMap<String, Any>()
        original.saveForReload(saved)

        val reloaded = StateBridge()
        reloaded.restoreAfterReload(saved, controller)
        val reconnect = get<JSONObject>(BridgeClient, "lastSnapshot")
        assertEquals(oldGameId, reconnect.getString("game"))
        assertEquals("REPETITION", reconnect.getString("end"))
        assertEquals("DRAW", reconnect.getString("outcome"))
        assertFalse(reloaded.canPlay(oldGameId, target))
        val model = NativeSetup(null, listOf(NativeMove("e2e4"), NativeMove("e7e5")), true)
        reloaded.onGameState(NativeState(NativeFen(target), model, NativeColor.WHITE, NativeColor.WHITE, model.b))
        reloaded.onBoardSetup(controller, model = model) // Initial setup is still the ended controller.
        assertFalse(reloaded.canPlay(oldGameId, target))
        reloaded.onBoardSetup(controller, "mini-two")
        reloaded.onEngineGameEnd(oldGameId, target, GameEnd("NO_LEGAL_MOVES"))
        assertNotEquals(oldGameId, reloaded.gameId)
        assertFalse(reloaded.canPlay(oldGameId, target))
        assertTrue(reloaded.canPlay(reloaded.gameId, target))
    }

    @Test fun terminalPositionSendsTheEndToTheHookWithoutStartingSearch() {
        val mate = "7k/6Q1/6K1/8/8/8/8/8 b - - 1 32"
        EngineLoop.onPosition(mate, "w", "b", emptyList(), "engine-terminal")
        startWorker()
        val end = waitForGameEnd()
        assertEquals("CHECKMATE", end.getString("end"))
        assertEquals("engine-terminal", end.getString("game"))
        assertEquals(mate, end.getString("fen"))
        assertEquals("WIN", end.getString("outcome"))
        assertEquals(0, main.analyses.get())
        assertTrue(commands().none { it.optString("t") == "bestmove" })
    }

    private fun assertPreparedAutoplay(command: JSONObject, fen: String = target) {
        assertEquals("g1f3", command.getString("move"))
        assertEquals(fen, command.getString("fen"))
        assertEquals("1", command.getString("autoplay"))
        assertEquals("ponder", command.getString("source"))
        assertEquals("A prepared hit started a fresh main search", 0, main.analyses.get())
        assertTrue(get<Boolean>(EngineLoop, "lastResultFromPonder"))
    }

    private val cycleFen = "rnbqkb1r/pppppppp/5n2/8/8/8/PPPPPPPP/RNBQKBNR b KQkq - 3 2"
    private val cycle = listOf("g1f3", "g8f6", "f3g1")
    private fun deliverCycle(blackMs: Int) {
        deliver(JSONObject().put("t", "position").put("fen", cycleFen).put("user", "b")
            .put("moves", cycle.joinToString(" ")).put("whiteMs", 6000)
            .put("blackMs", blackMs).put("clockAt", 0))
    }

    private class Clock(@JvmField val b: Lazy<Int>)
    private class Timers {
        @JvmField val a = com.duolingo.data.chess.pvp.domain.ChessPvpMatchStartData()
        @JvmField val i = lazy { Clock(lazy { 6000 }) }
        @JvmField val j = lazy { Clock(lazy { 9000 }) }
    }
    private class Session(@JvmField val renamed: Timers)

    @Test fun pvpClockPairFollowsTheControllerAcrossReloadOnly() {
        val owner = Any()
        val board = StateBridge()
        val session = Session(Timers())
        board.onPlayerColor(owner, NativeColor.BLACK, session)
        board.onBoardSetup(owner, model = NativeSetup(cycleFen, emptyList(), true))
        val snapshot = get<JSONObject>(BridgeClient, "lastSnapshot")
        assertEquals(6000, snapshot.getInt("whiteMs"))
        assertEquals(9000, snapshot.getInt("blackMs"))
        assertTrue(snapshot.has("clockAt"))
        val saved = HashMap<String, Any>()
        board.saveForReload(saved)
        val restored = StateBridge()
        restored.restoreAfterReload(saved, owner)
        assertEquals(9000, get<JSONObject>(BridgeClient, "lastSnapshot").getInt("blackMs"))
        val other = Any()
        restored.onBoardSetup(other, model = NativeSetup(cycleFen, emptyList(), true))
        assertFalse(get<JSONObject>(BridgeClient, "lastSnapshot").has("clockAt"))
        restored.onPlayerColor(other, NativeColor.BLACK, Any())
        assertEquals(-1, get<JSONObject>(BridgeClient, "lastSnapshot").getInt("clockAt"))
    }

    @Test fun moveHistoryArrivingDuringSearchChangesTheDecisionWithoutRepeatingTheMainSearch() {
        main.analysisResult = BestMove("f6g8", null, 0)
        main.alternative = BestMove("e7e5", null, 20)
        main.onAnalyse = { if (main.analyses.get() == 1) deliverCycle(9000) }
        EngineLoop.onPosition(cycleFen, "b", "b", emptyList(), rendered = true)
        startWorker()
        assertEquals("e7e5", waitForCommand().getString("move"))
        assertEquals(2, main.analyses.get())
        assertTrue("e7e5" in main.restricted)
    }

    @Test fun aNewClockSampleCanVetoTheAlternativeWhileItIsBeingCalculated() {
        main.analysisResult = BestMove("f6g8", null, 0)
        main.alternative = BestMove("e7e5", null, 20)
        main.onAnalyse = { if (main.analyses.get() == 2) deliverCycle(4000) }
        deliverCycle(9000)
        startWorker()
        assertEquals("f6g8", waitForCommand().getString("move"))
        assertEquals(2, main.analyses.get())
        assertTrue(main.currentFlag?.get() == true)
    }

    @Test fun lateFivefoldEvidencePreventsEvenATransientMoveCommand() {
        val fen = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 16 9"
        val repeated = List(4) { cycle + "f6g8" }.flatten()
        main.analysisResult = BestMove("b1a3", null, 0, 18)
        main.onAnalyse = { EngineLoop.onPosition(fen, "w", "w", repeated, "late") }
        EngineLoop.onPosition(fen, "w", "w", emptyList(), "late", rendered = true)
        startWorker()
        assertEquals("REPETITION", waitForGameEnd().getString("end"))
        assertEquals(1, main.analyses.get())
        // The terminal event also purges queued moves. Check publication before the purge.
        assertFalse(EngineLoop.recentEvents().takeLast(2).any { "推荐 b1a3" in it })
    }

    @Test fun historyCompletedDuringAlternativeSearchCanStillEndTheGame() {
        val repeated = List(4) { cycle + "f6g8" }.flatten()
        val board = com.github.bhlangonijr.chesslib.Board()
        // Only the last circuit is visible initially. It is enough to consider
        // avoiding the next repeat but not enough to prove an automatic draw.
        for ((ply, uci) in repeated.withIndex()) {
            assertTrue(board.doMove(board.legalMoves().first { it.toString() == uci }))
            if (ply >= 11) EngineLoop.onPosition(board.fen, "w", "w", emptyList(), "partial", rendered = true)
        }
        main.analysisResult = BestMove("g1f3", null, 0, 18)
        main.alternative = BestMove("e2e4", null, 5, 16)
        main.onAnalyse = {
            if (main.analyses.get() == 2) EngineLoop.onPosition(board.fen, "w", "w", repeated, "partial")
        }
        startWorker()
        assertEquals("REPETITION", waitForGameEnd().getString("end"))
        assertEquals(2, main.analyses.get())
        assertTrue("e2e4" in main.restricted)
        assertFalse(EngineLoop.recentEvents().takeLast(2).any { "推荐 e2e4" in it })
    }

    @Test fun timedBlackAvoidsRepetitionInNormalAutoplay() {
        main.analysisResult = BestMove("f6g8", null, 0)
        main.alternative = BestMove("d7d5", null, 20)
        deliverCycle(9000)
        startWorker()
        val command = waitForCommand()
        assertEquals("d7d5", command.getString("move"))
        assertEquals("1", command.getString("autoplay"))
        assertEquals(2, main.analyses.get())
        assertFalse("f6g8" in main.restricted)
        assertTrue("d7d5" in main.restricted)
    }

    @Test fun clockDeficitKeepsTheMainResultWithoutAnExtraSearch() {
        main.analysisResult = BestMove("f6g8", null, 0)
        deliverCycle(4000)
        startWorker()
        assertEquals("f6g8", waitForCommand().getString("move"))
        assertEquals(1, main.analyses.get())
    }

    @Test fun clockCorrectionDuringAPonderHitRetainsThePreparedMoveAndSource() {
        blackCycleSession()
        main.onAnalyse = { deliverCycle(4000) }
        deliverCycle(9000)
        startWorker()
        val command = waitForCommand()
        assertEquals("f6g8", command.getString("move"))
        assertEquals("ponder", command.getString("source"))
        assertTrue(main.currentFlag?.get() == true)
        assertEquals(1, main.analyses.get())
    }

    @Test fun preparedReplyGetsTheSameDrawCheckBeforeAutoplay() {
        blackCycleSession()
        deliverCycle(9000)
        startWorker()
        val command = waitForCommand()
        assertEquals("e7e5", command.getString("move"))
        assertEquals("search", command.getString("source"))
        assertEquals(1, main.analyses.get())
        assertTrue("e7e5" in main.restricted)
    }

    private fun blackCycleSession(): PonderSession {
        val before = "rnbqkb1r/pppppppp/5n2/8/8/5N2/PPPPPPPP/RNBQKB1R w KQkq - 2 2"
        val session = PonderSession(before, "f3g1", cycle.dropLast(1),
            startedAtNanos = System.nanoTime() - 1_000_000_000L)
        session.complete(BestMove("f6g8", null, 0, 18, positionFen = cycleFen))
        set(EngineLoop, "ponderSession", session)
        set(EngineLoop, "lastPonderMove", "f3g1")
        main.alternative = BestMove("e7e5", "g1f3", 10, 16, positionFen = cycleFen)
        return session
    }

    private fun startBlackAlternative(): PonderSession {
        val session = blackCycleSession()
        EngineLoop.onPosition(session.fen, "b", "w", cycle.dropLast(1), rendered = true)
        startWorker()
        return session
    }

    private fun prepareBlackAlternative(): PonderSession {
        val session = startBlackAlternative()
        val limit = System.nanoTime() + 2_000_000_000L
        while (session.continuation == null && System.nanoTime() < limit) Thread.sleep(5L)
        assertEquals("No prepared alternative", "e7e5", session.continuation?.uci)
        assertTrue("e7e5" in main.restricted)
        assertEquals(1, main.analyses.get())
        assertTrue(commands().none { it.optString("t") == "bestmove" })
        return session
    }

    @Test fun clockDeficitOnHitCancelsTheOptionalSearchAndDiscardsItsLateAnswer() {
        val entered = CountDownLatch(1)
        val wake = CountDownLatch(1)
        main.onWake = { wake.countDown() }
        main.onAnalyse = {
            entered.countDown()
            check(wake.await(3, TimeUnit.SECONDS))
        }
        startBlackAlternative()
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            deliverCycle(4000)
            assertTrue(wake.await(1, TimeUnit.SECONDS))
            val command = waitForCommand()
            assertTrue(main.currentFlag?.get() == true)
            assertEquals("f6g8", command.getString("move"))
            assertEquals("ponder", command.getString("source"))
            assertEquals(1, main.analyses.get())
        } finally {
            wake.countDown()
        }
    }

    @Test fun preparesAlternativeOnOpponentClockAndAvoidsASecondSearch() {
        prepareBlackAlternative()
        deliverCycle(9000)
        val command = waitForCommand()
        assertEquals("e7e5", command.getString("move"))
        assertEquals("ponder", command.getString("source"))
        assertEquals(1, main.analyses.get())
    }

    @Test fun aPreparedDrawAlternativeAlsoSurvivesBackendLoss() {
        prepareBlackAlternative()
        main.stop()
        deliverCycle(9000)
        val command = waitForCommand()
        assertEquals("e7e5", command.getString("move"))
        assertEquals("ponder", command.getString("source"))
        assertEquals(1, main.analyses.get())
    }

    @Test fun losesTimeLeadAndRevertsToTheOriginalPreparedReply() {
        prepareBlackAlternative()
        deliverCycle(4000)
        val command = waitForCommand()
        assertEquals("f6g8", command.getString("move"))
        assertEquals("ponder", command.getString("source"))
        assertEquals(1, main.analyses.get())
    }

    @Test fun correctedHistoryReachesTheWorkerAndUsesThePreparedAutoplay() {
        // The FEN constructor fires before ChessGameState owns the new history.
        BridgePublisher.publishSnapshot(target, "w", "w", history)
        BridgePublisher.publishSnapshot(target, "w", "w", history + "e7e5")
        val message = get<JSONObject>(BridgeClient, "lastSnapshot")
        assertEquals("e2e4 e7e5", message.getString("moves"))
        EngineLoop.onPosition(message.getString("fen"), "w", "w", message.getString("moves").split(' '))
        startWorker()
        assertPreparedAutoplay(waitForCommand())
    }

    @Test fun completedHitSurvivesBackendLossWithoutStartingAnotherEngine() {
        main.stop()  // The remote server went away after delivering bestmove.
        EngineLoop.onPosition(target, "w", "w", history + "e7e5", rendered = true)
        startWorker()
        assertPreparedAutoplay(waitForCommand())
        assertTrue(EngineLoop.recentEvents().takeLast(2).none { "引擎错误" in it })
    }

    @Test fun exactTargetWithHistoryStillOnePlyBehindUsesPreparedAutoplay() {
        EngineLoop.onPosition(target, "w", "w", history)
        startWorker()
        assertPreparedAutoplay(waitForCommand())
    }

    @Test fun aReconnectionWaitsForTheBoardAndRepaintsWithoutPlayingAgain() {
        EngineLoop.onPosition(target, "w", "w", history + "e7e5", rendered = true)
        startWorker()
        val best = waitForCommand()
        assertPreparedAutoplay(best)
        assertTrue(EngineLoop.snapshot().autoDispatched)
        EngineLoop.onHookDisconnected()
        assertTrue(EngineLoop.snapshot().awaitingBoard)
        EngineLoop.playPendingBestmove()
        EngineLoop.onHookConnected(verified = true)
        assertNull(EngineLoop.snapshot().bestMove)
        assertTrue(commands().none { it.getString("t") in listOf("bestmove", "play") })
        EngineLoop.onPosition(target, "w", "w", history + "e7e5", rendered = true)
        val replay = waitForCommand()
        assertEquals("0", replay.getString("autoplay"))
        assertEquals(best.getString("move"), replay.getString("move"))
        assertFalse(EngineLoop.snapshot().autoDispatched)
        assertFalse(EngineLoop.snapshot().awaitingBoard)
        assertEquals(0, main.analyses.get())
        assertTrue(commands().none { it.optString("autoplay") == "1" || it.getString("t") == "play" })
    }

    @Test fun turningOffAutoDiscardsQueuedMovesAndCancelsTheDelayedTap() {
        EngineLoop.onPosition(target, "w", "w", history + "e7e5", rendered = true)
        startWorker()
        assertPreparedAutoplay(waitForCommand())
        BridgeSettings.autoPlayEnabled = false
        EngineLoop.cancelAutoplay()
        val cancel = commands().single { it.getString("t") == "cancelplay" }
        assertEquals(target, cancel.getString("fen"))
        assertFalse(EngineLoop.snapshot().autoDispatched)
        assertTrue(commands().none { it.optString("autoplay") == "1" })
        assertEquals("0", waitForCommand().getString("autoplay"))
        EngineLoop.playPendingBestmove()
        assertEquals("g1f3", commands().single { it.getString("t") == "play" }.getString("move"))
    }

    @Test fun staleTurnMetadataCannotReplaceThePreparedSession() {
        EngineLoop.onPosition(target, "w", "b", history + "e7e5")
        assertEquals("w", get<String?>(get<Any>(EngineLoop, "pending"), "turn"))
        startWorker()
        Thread.sleep(500) // Correction arrives after the settle interval.
        EngineLoop.onPosition(target, "w", "w", history + "e7e5")
        assertPreparedAutoplay(waitForCommand())
        assertEquals("Ponder was restarted on our own turn", 0, ponder.ponders.get())
    }

    @Test fun aRealPredictionMissUsesMainSearchAndNeverPlaysTheCachedReply() {
        val missed = "rnbqkbnr/pp1ppppp/8/2p5/4P3/8/PPPP1PPP/RNBQKBNR w KQkq - 0 2"
        EngineLoop.onPosition(missed, "w", "w", history + "c7c5")
        startWorker()
        val command = waitForCommand()
        assertEquals("b1c3", command.getString("move"))
        assertEquals(missed, command.getString("fen"))
        assertEquals("search", command.getString("source"))
        assertEquals(1, main.analyses.get())
        assertFalse(get<Boolean>(EngineLoop, "lastResultFromPonder"))
    }

    @Test fun completingTheSourceHistoryKeepsTheExistingPreparedSession() {
        val session = PonderSession(source, "e7e5", emptyList(), startedAtNanos = System.nanoTime() - 1_000_000_000L)
        session.complete(BestMove("g1f3", "b8c6", 25, 18, positionFen = target))
        set(EngineLoop, "ponderSession", session)
        EngineLoop.onPosition(source, "w", "b", emptyList())
        startWorker()
        EngineLoop.onPosition(source, "w", "b", history)
        val deadline = System.nanoTime() + 2_000_000_000L
        while (!session.matches(target, history + "e7e5") && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue("Source history correction was ignored", session.matches(target, history + "e7e5"))
        EngineLoop.onPosition(target, "w", "w", history + "e7e5")
        assertPreparedAutoplay(waitForCommand())
        assertEquals(0, ponder.ponders.get())
    }

    @Test fun ponderUsesIndependentLimitsAndReplacesItsSearchAfterAChange() {
        val timeLimits = PonderLimits(2300, 0)
        BridgeSettings.ponderLimits = timeLimits
        set(EngineLoop, "ponderSession", null)
        val cancelled = CountDownLatch(1)
        ponder.finalPonderReply = BestMove("g1f3", null, 25, 12, positionFen = target)
        ponder.onPonder = { flag, update ->
            update(BestMove("g1f3", null, 25, 6, positionFen = target))
            if (ponder.ponders.get() == 1) {
                val deadline = System.nanoTime() + 3_000_000_000L
                while (!flag.get() && System.nanoTime() < deadline) Thread.sleep(5)
                if (flag.get()) cancelled.countDown()
            }
        }
        EngineLoop.onPosition(source, "w", "b", history)
        startWorker()
        assertEquals(timeLimits, ponder.ponderRequests.poll(3, TimeUnit.SECONDS))
        val depthLimits = PonderLimits(2300, 12)
        BridgeSettings.ponderLimits = depthLimits
        assertTrue(cancelled.await(2, TimeUnit.SECONDS))
        assertEquals(depthLimits, ponder.ponderRequests.poll(2, TimeUnit.SECONDS))
        assertNull("Completed search restarted on the same board", ponder.ponderRequests.poll(600, TimeUnit.MILLISECONDS))
        assertEquals(0, main.analyses.get())
        EngineLoop.onPosition(target, "w", "w", history + "e7e5")
        assertPreparedAutoplay(waitForCommand())
    }

    @Test fun changedLimitsInvalidateAnAlreadyPreparedHit() {
        BridgeSettings.ponderLimits = PonderLimits(1200, 10)
        EngineLoop.onPosition(target, "w", "w", history + "e7e5")
        startWorker()
        assertEquals("search", waitForCommand().getString("source"))
        assertEquals(1, main.analyses.get())
    }

    @Test fun correctedFenDuringFinalizationKeepsThePreparedReplyForTheNextTick() {
        val release = CountDownLatch(1)
        val session = PonderSession(source, "e7e5", history)
        val waiting = session.start(get(EngineLoop, "changes")) {
            check(release.await(3, TimeUnit.SECONDS))
            BestMove("g1f3", "b8c6", 25, 18, positionFen = target)
        }
        set(EngineLoop, "ponderSession", session)
        val corrected = target.replace(" - 0 2", " e6 0 2")
        try {
            EngineLoop.onPosition(target, "w", "w", history + "e7e5")
            startWorker()
            Thread.sleep(450)
            EngineLoop.onPosition(corrected, "w", "w", history + "e7e5")
            release.countDown()
            assertPreparedAutoplay(waitForCommand(), corrected)
        } finally {
            release.countDown()
            waiting.join(2000)
        }
    }

    @Test fun renderStormAndHistoryCorrectionsDoNotDeferTheArrow() {
        val board = StateBridge()
        val owner = Any()
        val model = NativeSetup(source, emptyList(), false)
        val state = NativeState(NativeFen(source), model, NativeColor.WHITE, NativeColor.BLACK, emptyList())
        board.onBoardSetup(owner, model = model, liveState = state)
        set(BridgePublisher, "boardChangedAt", 10L)
        repeat(1000) { board.onGameState(state, "render") }
        board.onGameState(NativeState(NativeFen(source), model, NativeColor.WHITE, NativeColor.BLACK,
            listOf(NativeMove("e2e4"))), "render")
        assertEquals(10L, get<Long>(BridgePublisher, "boardChangedAt"))
        board.onFen(NativeFen(target))
        assertNotEquals(10L, get<Long>(BridgePublisher, "boardChangedAt"))
    }

    @Test fun delayedViewModelSnapshotCannotOverwriteADifferentGame() {
        val board = StateBridge()
        board.onBoardSetup(Any(), model = NativeSetup(source, emptyList(), false))
        val previous = board.gameId
        board.onBoardSetup(Any(), model = NativeSetup(target, emptyList(), true))
        board.acceptExternalFen(source, previous)
        assertEquals(target, board.lastFen)
    }

    @Test fun renderedBoardConfirmsAConstructorSnapshotOnce() {
        val board = StateBridge()
        val owner = Any()
        val model = NativeSetup(source, emptyList(), false)
        val state = NativeState(NativeFen(source), model, NativeColor.WHITE, NativeColor.BLACK, emptyList())
        board.onBoardSetup(owner, model = model)
        board.onGameState(state)
        val raw = get<JSONObject>(BridgeClient, "lastSnapshot")
        assertFalse(raw.optBoolean("rendered"))
        board.onRenderedState(owner, state)
        val live = get<JSONObject>(BridgeClient, "lastSnapshot")
        assertTrue(live.getBoolean("rendered"))
        // A view model may still hold an unrelated stored position.
        board.acceptExternalFen(target)
        assertEquals(source, board.lastFen)
        board.onFen(NativeFen(source))
        assertSame(live, get<JSONObject>(BridgeClient, "lastSnapshot"))
        board.onFen(NativeFen(target))
        assertFalse(get<JSONObject>(BridgeClient, "lastSnapshot").optBoolean("rendered"))
        // Even the same live instance supersedes tentative FENs immediately.
        assertTrue(board.onRenderedState(owner, state))
        assertEquals(source, board.lastFen)
        assertTrue(get<JSONObject>(BridgeClient, "lastSnapshot").getBoolean("rendered"))
    }

    @Test fun unconfirmedFrameReplacedBeforeSettlingDoesNotReachSearch() {
        set(EngineLoop, "ponderSession", null)
        val wrong = target.replace("4p3", "3p4")
        EngineLoop.onPosition(wrong, "w", "w", emptyList(), "flap")
        startWorker()
        Thread.sleep(80)
        EngineLoop.onPosition(target, "w", "w", history + "e7e5", "flap", rendered = true)
        assertEquals(target, waitForCommand().getString("fen"))
        assertEquals(1, main.analyses.get())
    }

    @Test fun duplicateFramesStayDeduplicatedButHistoryMutationPublishesACorrection() {
        val mutableHistory = history.toMutableList()
        BridgePublisher.publishSnapshot(target, "w", "w", mutableHistory)
        val initial = get<JSONObject>(BridgeClient, "lastSnapshot")
        BridgePublisher.publishSnapshot(target, "w", "w", mutableHistory)
        assertSame(initial, get<JSONObject>(BridgeClient, "lastSnapshot"))
        mutableHistory.add("e7e5")
        BridgePublisher.publishSnapshot(target, "w", "w", mutableHistory)
        val corrected = get<JSONObject>(BridgeClient, "lastSnapshot")
        assertNotSame(initial, corrected)
        assertEquals("e2e4 e7e5", corrected.getString("moves"))
    }

    @Test fun anEarlyDepthHitWaitsForTheSameSearchWithoutPlayingAnInterimMove() {
        val limits = PonderLimits(700, 20)
        BridgeSettings.ponderLimits = limits
        val release = CountDownLatch(1)
        val session = PonderSession(source, "e7e5", history, limits)
        session.update(BestMove("b1c3", null, 25, 8, positionFen = target))
        val reader = session.start(get(EngineLoop, "changes")) {
            check(release.await(5, TimeUnit.SECONDS))
            BestMove("g1f3", null, 25, 20, positionFen = target)
        }
        set(EngineLoop, "ponderSession", session)
        try {
            EngineLoop.onPosition(target, "w", "w", history + "e7e5")
            startWorker()
            Thread.sleep(550)
            assertTrue(commands().none { it.optString("t") == "bestmove" })
            assertFalse("Early hit stopped the existing search", session.stopFlag.get())
            assertEquals(0, main.analyses.get())
            release.countDown()
            assertPreparedAutoplay(waitForCommand())
        } finally {
            release.countDown()
            reader.join(2000)
        }
    }

    @Test fun timeModeWaitsForTheConfiguredBudgetWhenTheEngineReturnsEarly() {
        val limits = PonderLimits(950, 0)
        BridgeSettings.ponderLimits = limits
        val started = System.nanoTime()
        val session = PonderSession(source, "e7e5", history, limits, started)
        session.complete(BestMove("g1f3", null, 25, 10, positionFen = target))
        set(EngineLoop, "ponderSession", session)
        EngineLoop.onPosition(target, "w", "w", history + "e7e5")
        startWorker()
        assertPreparedAutoplay(waitForCommand())
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) >= limits.movetimeMs)
    }

    // Layout read from the mapped Duolingo classes by StateBridge.
    private class NativeSetup(val a: String?, val b: List<NativeMove>, val c: Boolean)
    @Test fun newBoardWakesTheOldOwnerAndDiscardsItsLateMove() {
        val entered = CountDownLatch(1)
        val wake = CountDownLatch(1)
        val release = CountDownLatch(1)
        val missed = "rnbqkbnr/pp1ppppp/8/2p5/4P3/8/PPPP1PPP/RNBQKBNR w KQkq - 0 2"
        main.onWake = { wake.countDown() }
        main.onAnalyse = {
            if (main.analyses.get() == 1) {
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
            }
        }
        EngineLoop.onPosition(target, "w", "w", history + "e7e5", "fast-game", rendered = true)
        startWorker()
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            EngineLoop.onPosition(missed, "w", "w", history + "c7c5", "fast-game", rendered = true)
            assertTrue(wake.await(1, TimeUnit.SECONDS))
            assertTrue(main.currentFlag?.get() == true)
            release.countDown()
            assertEquals(missed, waitForCommand().getString("fen"))
            assertEquals(2, main.analyses.get())
            assertFalse(commands().any { it.optString("t") == "bestmove" && it.optString("fen") == target })
        } finally {
            release.countDown()
        }
    }

    @Test fun illegalPreparedMoveFallsBackEvenOnAnExactPredictionHit() {
        get<PonderSession>(EngineLoop, "ponderSession").complete(
            BestMove("e7e5", null, 200, 18, positionFen = target),
        )
        EngineLoop.onPosition(target, "w", "w", history + "e7e5", rendered = true)
        startWorker()
        val command = waitForCommand()
        assertEquals("search", command.getString("source"))
        assertEquals("b1c3", command.getString("move"))
        assertEquals(1, main.analyses.get())
    }

    @Test fun invalidBoardParksWithoutASearchAndAValidFrameResumesIt() {
        EngineLoop.onPosition(target + "\nquit", "w", "w", emptyList(), "invalid")
        startWorker()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (EngineLoop.lastError == null && System.nanoTime() < deadline) Thread.sleep(5)
        assertNotNull(EngineLoop.lastError)
        assertEquals(0, main.analyses.get())
        EngineLoop.onPosition(target, "w", "w", emptyList(), "invalid", rendered = true)
        assertEquals(target, waitForCommand().getString("fen"))
        assertNull(EngineLoop.lastError)
    }

    @Test fun serviceStopDoesNotJoinASlowEngineAndClearsTheBoard() {
        val closeStarted = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        main.onStopEngine = {
            closeStarted.countDown()
            releaseClose.await(4, TimeUnit.SECONDS)
        }
        EngineLoop.onPosition(target, "w", "w", emptyList(), "stopping", rendered = true)
        startWorker()
        waitForCommand()
        val caller = Thread {
            EngineLoop.stop()
            stopped.countDown()
        }.apply { start() }
        try {
            assertTrue(closeStarted.await(2, TimeUnit.SECONDS))
            assertTrue("UI blocked by slow shutdown", stopped.await(1, TimeUnit.SECONDS))
            assertNull(EngineLoop.currentFen)
            assertEquals("-", EngineLoop.snapshot().fen)
            assertNull(EngineLoop.snapshot().bestMove)
            assertTrue(commands().none { it.optString("t") == "bestmove" })
        } finally {
            releaseClose.countDown()
            caller.join(2000)
        }
    }

    @Test fun stalemateEndsWithoutAnEngineReplyOrWaitingForOurTurn() {
        val stale = "7k/5Q2/6K1/8/8/8/8/8 b - - 0 1"
        EngineLoop.onPosition(stale, "w", "b", emptyList(), "stalemate", rendered = true)
        startWorker()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (EngineLoop.snapshot().gameResult.isEmpty() && System.nanoTime() < deadline) Thread.sleep(5)
        assertEquals("和棋 · 逼和", EngineLoop.snapshot().gameResult)
        assertEquals(0, main.analyses.get())
        assertEquals(0, main.ponders.get())
        assertTrue(commands().none { it.optString("t") in listOf("bestmove", "play", "ponder") })
    }

    private class NativeFen(private val fen: String) { fun b() = fen }
    private class NativeMove(private val uci: String) { fun b() = uci }
    private class NativeFen1063(private val fen: String) { fun c() = fen }
    private class NativeMove1063(private val uci: String) { fun d() = uci }
    private enum class NativeColor(private val symbol: String) {
        WHITE("W"), BLACK("B");
        fun getSymbol() = symbol
    }
    private class NativeState(
        val a: Any, val c: NativeSetup, val d: NativeColor, val e: NativeColor, val f: List<Any>,
    )

    private class FakeEngine : EngineClient {
        val analyses = AtomicInteger()
        val ponders = AtomicInteger()
        val ponderRequests = LinkedBlockingQueue<PonderLimits>()
        var finalPonderReply: BestMove? = null
        var onStop: (() -> Unit)? = null
        var onAnalyse: (() -> Unit)? = null
        var onWake: (() -> Unit)? = null
        @Volatile var currentFlag: AtomicBoolean? = null
        override fun wakeReader() { onWake?.invoke() }
        var onStopEngine: (() -> Unit)? = null
        var onPonder: ((AtomicBoolean, (BestMove) -> Unit) -> Unit)? = null
        var alternative: BestMove? = null
        var restricted = emptyList<String>()
        var analysisResult = BestMove("b1c3", null, 10, 16) // Differs from cached g1f3.
        private var live = true
        override fun isRunning() = live
        override fun start() { live = true }
        override fun stop() { live = false; onStopEngine?.invoke() }
        override fun analyse(
            fen: String, movetimeMs: Long, depth: Int, searchMoves: List<String>, cancelled: AtomicBoolean,
            history: PlayedLine?,
        ): BestMove {
            currentFlag = cancelled
            analyses.incrementAndGet()
            onAnalyse?.invoke()
            if (searchMoves.isNotEmpty()) {
                restricted = searchMoves
                return requireNotNull(alternative)
            }
            return analysisResult
        }
        override fun ponder(fen: String, ponderMove: String, movetimeMs: Long, depth: Int,
                            stopFlag: AtomicBoolean, history: PlayedLine?, onUpdate: (BestMove) -> Unit): BestMove? {
            ponders.incrementAndGet()
            ponderRequests.add(PonderLimits(movetimeMs, depth))
            onPonder?.invoke(stopFlag, onUpdate)
            return finalPonderReply.takeUnless { stopFlag.get() }
        }
        override fun stopPonder() { onStop?.invoke() }
        override val loadedNnue = "fake"
        override val lastThreads = 1
        override val lastHashMb = 16
        override val lastBerserk = false
    }
}

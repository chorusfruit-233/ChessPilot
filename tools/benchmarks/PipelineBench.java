import com.chessassist.BridgeServer;
import com.chessassist.engine.EngineLoop;
import com.chessassist.engine.PonderAutoplayTest;
import io.github.a1175815821.chesspilot.StateBridge;
import org.json.JSONObject;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.locks.LockSupport;

/**
 * Same real EngineLoop worker and BridgeServer queue as PonderAutoplayTest.
 * Stockfish is stubbed with an already completed g1f3. Excludes sockets and taps.
 * Reflection here lets one unchanged harness run against v0.6.10 as well.
 */
public final class PipelineBench {
    private static final EngineLoop ENGINE = EngineLoop.INSTANCE;
    private static final java.lang.management.ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();

    private static final java.lang.reflect.Method ON_POSITION = Arrays.stream(EngineLoop.class.getMethods())
        .filter(m -> m.getName().equals("onPosition")).findFirst().orElseThrow();

    private static void position(String fen, String turn, List<String> moves) throws ReflectiveOperationException {
        if (ON_POSITION.getParameterCount() == 7) {
            ON_POSITION.invoke(ENGINE, fen, "w", turn, moves, null, null, null);
        } else {
            ON_POSITION.invoke(ENGINE, fen, "w", turn, moves, null, null, null, false);
        }
    }

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        var f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(owner);
    }

    private static Thread start(PonderAutoplayTest fixture) throws ReflectiveOperationException {
        fixture.setup();
        var method = fixture.getClass().getDeclaredMethod("startWorker");
        method.setAccessible(true);
        method.invoke(fixture);
        return (Thread) field(fixture, "worker");
    }

    private static void idle(Thread worker, String name) throws InterruptedException {
        Thread.sleep(150);
        long id = worker.getId();
        long waits = THREADS.getThreadInfo(id).getWaitedCount();
        long cpu = THREADS.getThreadCpuTime(id);
        Thread.sleep(3000);
        System.out.printf("%s | waits=%d, CPU=%.2f ms / 3000 ms%n", name,
            THREADS.getThreadInfo(id).getWaitedCount() - waits,
            (THREADS.getThreadCpuTime(id) - cpu) / 1e6);
    }

    private static double awaitReply(long begin, Object lock, Iterable<?> queue) {
        while (System.nanoTime() - begin < 3_000_000_000L) {
            synchronized (lock) {
                for (Object entry : queue) {
                    JSONObject message = (JSONObject) entry;
                    if (!message.optString("t").equals("bestmove")) continue;
                    double ms = (System.nanoTime() - begin) / 1e6;
                    if (!message.optString("source").equals("ponder")
                            || !message.optString("move").equals("g1f3")
                            || !message.optString("autoplay").equals("1")) {
                        throw new AssertionError("Invalid handoff: " + message);
                    }
                    return ms;
                }
            }
            LockSupport.parkNanos(100_000L);
        }
        throw new AssertionError("Timed out waiting for a prepared move");
    }

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.ROOT);
        int count = Integer.parseInt(args[0]);
        if (count < 1 || count > 500) throw new IllegalArgumentException("Use 1..500 samples");
        var fixture = new PonderAutoplayTest();
        String source = (String) field(fixture, "source");
        String target = (String) field(fixture, "target");
        Object lock = field(BridgeServer.INSTANCE, "sendLock");
        var queue = (Iterable<?>) field(BridgeServer.INSTANCE, "pendingQueue");
        double[] times = new double[count];

        try {
            Thread worker = start(fixture);
            idle(worker, "no game");
            position(source, "b", List.of("e2e4"));
            Thread.sleep(550);
            idle(worker, "prepared, waiting");
        } finally {
            fixture.cleanup();
        }
        for (int trial = 0; trial < count; trial++) {
            fixture = new PonderAutoplayTest();
            try {
                Thread worker = start(fixture);
                position(source, "b", List.of("e2e4"));
                // Vary the arrival phase relative to the old polling loop.
                Thread.sleep(410 + (trial * 37) % 200);
                long begin = System.nanoTime();
                position(target, "w", List.of("e2e4", "e7e5"));
                times[trial] = awaitReply(begin, lock, queue);
                System.out.printf("hit %d: %.3f ms%n", trial, times[trial]);
                if (trial == 0) idle(worker, "recommendation ready");
            } finally {
                fixture.cleanup();
            }
        }
        Arrays.sort(times);
        double median = (times[count / 2] + times[(count - 1) / 2]) / 2;
        System.out.printf("hits=%d median=%.3f ms p95=%.3f ms min=%.3f ms max=%.3f ms%n",
            count, median, times[(int) Math.ceil(count * .95) - 1], times[0], times[count - 1]);
        render();
    }

    // Minimal immutable model matching the legacy board field layout in both versions.
    enum Color { WHITE, BLACK }
    static final class Fen {
        public String b() { return "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 80 41"; }
    }
    static final class Move {
        static int calls;
        final String uci;
        Move(String value) { uci = value; }
        public String b() { calls++; return uci; }
    }
    static final class Model {
        final Fen a = new Fen();
        final Object c = new Object();
        final Color d = Color.WHITE, e = Color.WHITE;
        final List<Move> f = new ArrayList<>();
    }

    private static void render() {
        var model = new Model();
        for (int i = 0; i < 20; i++) {
            for (String move : List.of("g1f3", "g8f6", "f3g1", "f6g8")) model.f.add(new Move(move));
        }
        var bridge = new StateBridge();
        var bean = (com.sun.management.ThreadMXBean) THREADS;
        long tid = Thread.currentThread().getId();
        for (int round = 0; round < 6; round++) {
            Move.calls = 0;
            long before = bean.getThreadAllocatedBytes(tid);
            long cpu = bean.getCurrentThreadCpuTime();
            for (int i = 0; i < 1000; i++) bridge.onGameState(model, "render");
            long elapsed = bean.getCurrentThreadCpuTime() - cpu;
            long bytes = bean.getThreadAllocatedBytes(tid) - before;
            System.out.printf("render %d | conversions=%d, bytes/frame=%d, CPU=%.3f us/frame%n",
                round, Move.calls, bytes / 1000, elapsed / 1e6);
        }
        if (bridge.getLastMoves().size() != 80) throw new AssertionError("Incomplete history");
        model.f.set(79, new Move("a7a5"));
        bridge.onGameState(model, "render");
        if (!bridge.getLastMoves().get(79).equals("a7a5")) throw new AssertionError("Stale history");
    }
}

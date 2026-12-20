import dalvik.system.PathClassLoader;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.function.Consumer;

/** Run the shipped picker against the reference board without installing either app. */
public final class PromotionProbe {
    private final Object picker;
    private final Object menu;
    private final Map<?, ?> pieces;

    private PromotionProbe(String apk, ClassLoader target) throws Exception {
        Class<?> remap = Class.forName("io.github.a1175815821.chesspilot.Remap");
        Object companion = remap.getField("Companion").get(null);
        Object profile = companion.getClass()
                .getMethod("forApk", String.class, String.class, ClassLoader.class, File.class)
                .invoke(companion, apk, null, target, null);
        picker = remap.getMethod("promotionPicker$module", ClassLoader.class).invoke(profile, target);
        menu = picker.getClass().getMethod("getMenu").invoke(picker);
        Field values = picker.getClass().getDeclaredField("pieceValues");
        values.setAccessible(true);
        pieces = (Map<?, ?>) values.get(picker);
    }

    private void select(Object view, String pawn, String move, boolean flipped, int expected) throws Exception {
        char suffix = move.charAt(4);
        int column = (Integer) picker.getClass().getMethod("displayColumn", String.class, boolean.class)
                .invoke(picker, move, flipped);
        if (!Integer.valueOf(expected).equals(pieces.get(suffix))) {
            throw new AssertionError("Unexpected Rive piece value for " + move);
        }
        Object choice = menu.getClass().getMethod("choice", Object.class, String.class, char.class, int.class)
                .invoke(menu, view, pawn, suffix, column);
        if (choice == null) throw new AssertionError("Menu unavailable for " + pawn + " " + move);
        Method finish = choice.getClass().getMethod("getFinish");
        finish.getReturnType().getMethod("invoke", Object.class).invoke(finish.invoke(choice), expected);
    }

    public static void main(String[] args) {
        try {
            String dir = args[0];
            String apk = dir + "/reference.apk";
            // Keep the two Kotlin runtimes in distinct class loaders. Only bootstrap
            // types cross the boundary, just as they do with the real board view.
            ClassLoader target = new PathClassLoader(dir + "/board.dex:" + apk, dir,
                    PromotionProbe.class.getClassLoader().getParent());
            PromotionProbe probe = new PromotionProbe(apk, target);
            Consumer<Object[]> select = data -> {
                try {
                    probe.select(data[0], (String) data[1], (String) data[2], (Boolean) data[3], (Integer) data[4]);
                } catch (Exception e) {
                    throw new IllegalStateException("Promotion failed for " + data[2], e);
                }
            };
            target.loadClass("RiveBoard").getMethod("run", String.class, Consumer.class)
                    .invoke(null, dir, select);
            System.out.println("Verified all 64 promotions and next taps");
        } catch (Throwable error) {
            error.printStackTrace(System.out);
            System.exit(1);
        }
    }
}

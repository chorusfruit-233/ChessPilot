import dalvik.system.PathClassLoader;
import java.io.File;
import java.lang.reflect.Field;
import org.json.JSONObject;

/** Exercise the actual packaged loader in ART. No installation or Xposed runtime required. */
public final class RemapProbe {
    private static final String PACKAGE = "io.github.a1175815821.chesspilot.";

    public static void main(String[] args) throws Exception {
        Class<?> type = Class.forName(PACKAGE + "Remap");
        Object companion = type.getField("Companion").get(null);
        ClassLoader loader = new PathClassLoader(args[0], RemapProbe.class.getClassLoader().getParent());
        long start = System.nanoTime();
        // Both known and cached profiles must resolve in the current target
        // class loader without a native library directory, even in a new VM.
        Object table = companion.getClass().getMethod("forApk", String.class, String.class, ClassLoader.class, File.class)
                .invoke(companion, args[0], args.length == 3 ? args[2] : null, loader, new File(args[1]));
        System.out.println("Origin " + type.getMethod("getOrigin").invoke(table));
        JSONObject profile = new JSONObject();
        for (String key : new String[]{"classes", "methods", "fields", "promotion"}) {
            Field field = type.getDeclaredField(key);
            field.setAccessible(true);
            profile.put(key, field.get(table));
        }
        System.out.println("Elapsed ms " + (System.nanoTime() - start) / 1_000_000);
        System.out.println("Profile " + profile);
    }
}

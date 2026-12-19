import java.lang.reflect.Field;
import org.json.JSONObject;

/** Exercise the actual packaged loader in ART. No installation or Xposed runtime required. */
public final class RemapProbe {
    private static final String PACKAGE = "io.github.a1175815821.chesspilot.";

    public static void main(String[] args) throws Exception {
        Class<?> type = Class.forName(PACKAGE + "Remap");
        Object companion = type.getField("Companion").get(null);
        long start = System.nanoTime();
        // No library directory is supplied for the known fingerprint. That
        // path must succeed without initializing DexKit.
        Object table = companion.getClass().getMethod("forApk", String.class, String.class)
                .invoke(companion, args[0], args.length == 2 ? args[1] : null);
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

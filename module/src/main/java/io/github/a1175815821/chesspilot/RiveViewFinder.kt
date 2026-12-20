package io.github.a1175815821.chesspilot

import android.view.View
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import kotlin.math.abs
import kotlin.math.max

/**
 * Finds the live board View inside the (obfuscated) Rive board controller.
 *
 * Why runtime scanning and not a field-name/type lookup: R8 renames the wrapper types
 * (e.g. the docs' `nh3` callback wrapper), so matching declared types by suffix
 * ("RiveAnimationView") finds nothing and autoplay silently no-ops with
 * "no board view yet". Instead we enumerate the controller's fields at construction
 * time, keep every View found (unwrapping one level for wrapper holders), and pick
 * the best board candidate lazily at tap time when layout bounds are known.
 *
 * Constructor hooks also see unrelated Rive animations. Cache only weak
 * references, prefer the live controller and inspect layout at point of use.
 */
object RiveViewFinder {
    private class Candidate(val path: String, view: View) : WeakReference<View>(view)
    private class BoardViews(controller: Any, val items: List<Candidate>) : WeakReference<Any>(controller)

    private const val MAX_CTOR_INSTANCES = 16
    private val constructors = mutableListOf<Candidate>()
    @Volatile private var board: BoardViews? = null

    fun clear() {
        synchronized(constructors) { constructors.clear() }
        board = null
    }

    /** Multiple constructors can run for the same View. */
    fun noteCtorInstance(tag: String, view: View) = synchronized(constructors) {
        constructors.removeAll { it.get() == null }
        if (constructors.none { it.get() === view }) {
            if (constructors.size == MAX_CTOR_INSTANCES) constructors.removeAt(0)
            constructors.add(Candidate(tag, view))
        }
    }

    fun onControllerCreated(controller: Any) {
        val items = try {
            scan(controller).map { (path, view) -> Candidate(path, view) }
        } catch (t: Throwable) {
            MainHook.log("riveView scan failed: $t")
            emptyList()
        }
        if (controller === BridgeAccess.boardController) board = BoardViews(controller, items)
    }

    fun ensure(): View? {
        bestRiveView()?.let { return it }
        val controller = BridgeAccess.boardController ?: return null
        onControllerCreated(controller)
        return bestRiveView()
    }

    /** All discovered Views with their field paths. */
    private fun scan(controller: Any): List<Pair<String, View>> {
        val out = mutableListOf<Pair<String, View>>()
        val clz = controller.javaClass
        for (f in clz.declaredFields) {
            if (Modifier.isStatic(f.modifiers)) continue
            if (f.type.isPrimitive) continue
            val v = try {
                f.isAccessible = true
                f.get(controller)
            } catch (_: Throwable) {
                continue
            } ?: continue
            collect(out, f.name, v)
        }
        return out
    }

    private fun collect(
        out: MutableList<Pair<String, View>>,
        path: String,
        v: Any,
    ) {
        if (v is View) {
            out.add(path to v)
            return
        }
        val c = v.javaClass
        if (c.name.startsWith("java.") || c.name.startsWith("kotlin.") ||
            c.name.startsWith("android.") || c.isEnum || c.isInterface
        ) return
        // Unwrap one level: callback wrappers hold the real view in a field.
        // Walk superclasses too — R8/obfuscated holders often inherit the field.
        var cur: Class<*>? = c
        while (cur != null && cur != Any::class.java && cur != Object::class.java) {
            for (f in cur.declaredFields) {
                if (Modifier.isStatic(f.modifiers) || f.type.isPrimitive) continue
                if (!View::class.java.isAssignableFrom(f.type)) continue
                try {
                    f.isAccessible = true
                    val inner = f.get(v) as? View ?: continue
                    out.add("$path.${f.name}" to inner)
                } catch (_: Throwable) {
                }
            }
            cur = cur.superclass
        }
    }

    fun bestRiveView(): View? {
        val controller = BridgeAccess.boardController ?: return null
        val bound = board?.takeIf { it.get() === controller }
        var best: View? = null
        var bestScore = Double.POSITIVE_INFINITY

        fun consider(item: Candidate, bonus: Double) {
            val v = item.get() ?: return
            if (!v.isAttachedToWindow || !v.isShown || v.width <= 0 || v.height <= 0) return
            val score = score(item.path, v) - bonus
            if (score < bestScore) {
                bestScore = score
                best = v
            }
        }

        // Prefer a board-owned Rive view even if a larger animation is visible.
        bound?.items?.forEach { consider(it, 65.0) }
        val others = synchronized(constructors) { constructors.toList() }
        for (item in others) consider(item, 0.0)
        return best
    }

    private fun score(path: String, v: View): Double {
        var s = 0.0
        val cls = v.javaClass.name
        val n = (path + " " + cls).lowercase()
        if ("rive" in n) s -= 100.0
        // The exact board view class (confirmed in 6.85.7 dex), not the wrapper.
        if (cls == "app.rive.runtime.kotlin.RiveAnimationView") s -= 50.0
        if ("board" in n || "chess" in n) s -= 50.0
        if ("callback" in n || "wrapper" in n) s -= 10.0
        if ("overlay" in n || "banner" in n || "toolbar" in n || "button" in n ||
            "avatar" in n || "mascot" in n || "reward" in n || "celebrat" in n
        ) s += 500.0
        val size = max(v.width, v.height).toDouble()
        s += abs(v.width - v.height) / size * 20.0
        s += max(0.0, (200.0 - size) / 200.0 * 30.0)
        s -= size.coerceAtMost(2000.0) / 2000.0 * 40.0
        return s
    }
}

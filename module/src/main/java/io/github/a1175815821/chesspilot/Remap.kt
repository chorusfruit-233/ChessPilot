package io.github.a1175815821.chesspilot

import android.content.Context
import org.json.JSONObject
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.wrap.DexField
import org.luckypray.dexkit.wrap.DexMethod
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.security.MessageDigest
import java.util.zip.ZipFile

/** The class and method descriptors for the selected target APK. */
class Remap private constructor(map: JSONObject, val origin: String) {
    private val classes = map.getJSONObject("classes")
    private val methods = map.getJSONObject("methods")
    private val fields = map.getJSONObject("fields")
    private val promotion = map.optJSONObject("promotion")
    private val classCache = HashMap<String, Class<*>?>()
    private val methodCache = HashMap<String, Method>()
    private val fieldCache = HashMap<String, Field>()

    fun resolveClass(loader: ClassLoader, key: String): Class<*>? = synchronized(classCache) {
        classCache.getOrPut(key) {
            val name = classes.optString(key).takeIf { it.isNotEmpty() } ?: return@getOrPut null
            Reflect.findClass(name, loader)
        }
    }

    fun methodName(key: String): String = descriptor(key).name

    fun method(loader: ClassLoader, key: String): Method = synchronized(methodCache) {
        methodCache.getOrPut(key) { descriptor(key).resolve(loader) }
    }

    fun field(loader: ClassLoader, key: String): Field = synchronized(fieldCache) {
        fieldCache.getOrPut(key) { DexField(fields.getString(key)).resolve(loader) }
    }

    internal fun miniSessionClock(loader: ClassLoader): Field {
        if (fields.has("miniSessionClock")) return field(loader, "miniSessionClock")
        // Older bundled profiles validated this field before it had a descriptor of its own.
        return method(loader, "miniSessionEnd").declaringClass.getDeclaredField("z").apply { isAccessible = true }
    }

    private fun DexMethod.resolve(loader: ClassLoader): Method {
        val actual = getMethodInstance(loader)
        check(DexMethod(actual) == this) { "$this signature changed" }
        return actual.apply { isAccessible = true }
    }

    private fun DexField.resolve(loader: ClassLoader): Field {
        val actual = getFieldInstance(loader)
        check(DexField(actual) == this) { "$this type changed" }
        return actual.apply { isAccessible = true }
    }

    internal fun promotionPicker(loader: ClassLoader): PromotionPicker? {
        val profile = promotion ?: return null
        fun method(key: String) = DexMethod(profile.getString(key)).resolve(loader)
        fun field(key: String) = DexField(profile.getString(key)).resolve(loader)
        val indices = if (profile.has("dbPieceIndices")) field("dbPieceIndices").get(null) as? Map<*, *> else null
        return PromotionPicker(
            preview = method("preview"),
            choose = method("choose"),
            reset = method("reset"),
            parseMove = method("parseMove"),
            selectedMoves = field("selectedMoves"),
            moveUci = method(loader, "moveUci"),
            liveState = method(loader, "liveState"),
            moveFrom = field("moveFrom"),
            pieceAt = method("pieceAt"),
            pieceId = field("pieceId"),
            menu = RivePromotionMenu(indices),
            pieceType = Reflect.findClass(DexRemapper.PIECE_TYPE, loader),
        )
    }

    private fun verify(loader: ClassLoader) {
        for (key in classes.keys()) requireNotNull(resolveClass(loader, key))
        for (key in methods.keys()) method(loader, key)
        for (key in fields.keys()) field(loader, key)
    }

    private fun descriptor(key: String) = DexMethod(methods.getString(key))

    companion object {
        /** One instance per loader. Known profiles never load DexKit or use disk cache. */
        fun forApk(apkPath: String, moduleLibraryDir: String?, loader: ClassLoader, cacheDir: File?): Remap {
            val fingerprint = dexFingerprint(apkPath)
            fun verified(json: String, origin: String) = Remap(JSONObject(json), origin).also { it.verify(loader) }
            RemapTable.profile(fingerprint)?.let { return verified(it, "内置") }
            return RemapCache.load(cacheDir, fingerprint, { discover(apkPath, moduleLibraryDir) }) { json, cached ->
                verified(json, if (cached) "DexKit 缓存" else "DexKit 扫描")
            }
        }

        private fun discover(apkPath: String, moduleLibraryDir: String?): String {
            try {
                System.loadLibrary("dexkit")
            } catch (e: UnsatisfiedLinkError) {
                val dir = moduleLibraryDir ?: throw e
                System.load(File(dir, System.mapLibraryName("dexkit")).absolutePath)
            }
            return DexKitBridge.create(apkPath).use { dex ->
                dex.setThreadNum(2)
                DexRemapper(dex).discover().toString()
            }
        }

        /** Use the DEX entries so split selection or resource packaging does not affect the match. */
        internal fun dexFingerprint(apkPath: String): String = ZipFile(apkPath).use { apk ->
            val files = apk.entries().asSequence().filter { DEX_FILE.matches(it.name) }.sortedBy { it.name }.toList()
            check(files.isNotEmpty()) { "no DEX in installed APK" }
            val index = files.joinToString("\n") { "${it.name}:${it.size}:${it.crc}" }
            MessageDigest.getInstance("SHA-256").digest(index.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }

        private val DEX_FILE = Regex("classes\\d*\\.dex")
    }
}

/** Shared runtime accessors for the various hook components. */
object BridgeAccess {
    fun clear() {
        context = null
        boardController = null
        boardColor = null
        lastState = null
    }
    @Volatile var context: Context? = null
    // The host owns the controller and its view tree.
    @Volatile private var owner: WeakReference<Any>? = null
    var boardController: Any?
        get() = owner?.get()
        set(value) { owner = value?.let { WeakReference(it) } }
    /** Native board orientation for converting squares to positions in the view. */
    @Volatile var boardColor: String? = null

    /** Latest rendered ChessGameState instance (type `Object` — resolved dynamically). */
    @Volatile var lastState: Any? = null

}

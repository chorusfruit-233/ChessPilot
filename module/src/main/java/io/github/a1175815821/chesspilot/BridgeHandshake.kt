package io.github.a1175815821.chesspilot

import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

/**
 * If API 102 remote preferences are available, prove possession of the
 * per-install secret before exchanging a board or command over loopback.
 * Neither endpoint sends the secret. Bind both roles to fresh nonces.
 */
object BridgeHandshake {
    const val PREFS = "chesspilot_bridge"
    const val KEY = "connection_key"
    private const val SIZE = 32
    private val random by lazy { SecureRandom() }

    fun newKey(): String = Base64.getEncoder().encodeToString(ByteArray(SIZE).also(random::nextBytes))

    fun decode(value: String?): ByteArray? {
        if (value?.length != 44) return null
        return try { Base64.getDecoder().decode(value).takeIf { it.size == SIZE } }
        catch (_: IllegalArgumentException) { null }
    }

    private fun proof(key: ByteArray, role: String, hook: String, app: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal("ChessPilot/1/$role/$hook/$app".toByteArray(Charsets.US_ASCII))
    }

    private fun send(out: OutputStream, obj: JSONObject) {
        out.write((obj.toString() + "\n").toByteArray(Charsets.UTF_8))
        out.flush()
    }

    private fun read(input: LineReader) = JSONObject(input.readLine() ?: throw IOException("Bridge closed"))

    fun connect(input: LineReader, out: OutputStream, key: ByteArray?) {
        val hook = if (key == null) null else newKey()
        send(out, JSONObject().put("t", "hello").put("nonce", hook))
        val reply = read(input)
        check(reply.optString("t") == "welcome")
        if (key == null || hook == null) {
            check(!reply.has("nonce"))
            return
        }
        val app = reply.optString("nonce")
        check(decode(app) != null)
        val received = decode(reply.optString("proof")) ?: throw IOException("Unverified companion")
        check(MessageDigest.isEqual(received, proof(key, "app", hook, app)))
        send(out, JSONObject().put("t", "confirm")
            .put("proof", Base64.getEncoder().encodeToString(proof(key, "hook", hook, app))))
    }

    /** Legacy adapters start with their status or position. Permit this only
     * when the framework has not provisioned a key, including the first login. */
    fun accept(
        input: LineReader, out: OutputStream, first: JSONObject, key: ByteArray?,
    ): Boolean {
        if (first.optString("t") != "hello") {
            check(key == null && first.optString("t") in listOf("adapter", "position"))
            return false
        }
        val welcome = JSONObject().put("t", "welcome")
        if (!first.has("nonce")) {
            check(key == null)
            send(out, welcome)
            return false
        }
        val hook = first.getString("nonce")
        check(decode(hook) != null && key != null)
        val app = newKey()
        send(out, welcome.put("nonce", app)
            .put("proof", Base64.getEncoder().encodeToString(proof(key, "app", hook, app))))
        val reply = read(input)
        check(reply.optString("t") == "confirm")
        val received = decode(reply.optString("proof")) ?: throw IOException("Unverified module")
        check(MessageDigest.isEqual(received, proof(key, "hook", hook, app)))
        return true
    }
}

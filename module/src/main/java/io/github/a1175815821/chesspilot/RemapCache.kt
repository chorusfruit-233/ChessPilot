package io.github.a1175815821.chesspilot

import java.io.File
import java.security.MessageDigest

/** One disposable record in the target's private code cache. Only descriptors
 * from a successful scan are stored, never board data, DEX or executable code.
 * Always resolve the descriptors in the current ClassLoader before use. */
internal object RemapCache {
    private const val MAX_BYTES = 16 * 1024
    private const val DIGEST_BYTES = 32
    private const val NAME = "chesspilot-mapping-v1"

    fun <T : Any> load(
        directory: File?,
        fingerprint: String,
        discover: () -> String,
        verify: (String, Boolean) -> T,
    ): T {
        val file = directory?.resolve(NAME)
        if (file != null) {
            try {
                val size = file.length()
                if (size in (DIGEST_BYTES + 1L)..MAX_BYTES.toLong()) {
                    val bytes = ByteArray(size.toInt())
                    file.inputStream().use { stream ->
                        java.io.DataInputStream(stream).readFully(bytes)
                        check(stream.read() == -1)
                    }
                    val payload = bytes.copyOfRange(DIGEST_BYTES, bytes.size)
                    if (bytes.copyOf(DIGEST_BYTES).contentEquals(digest(fingerprint, payload))) {
                        return verify(payload.toString(Charsets.UTF_8), true)
                    }
                }
            } catch (_: Exception) {
                // Eviction, partial writes or a descriptor that no longer resolves.
            } catch (_: LinkageError) {
                // The target process may have a different set of installed splits.
            }
        }

        val json = discover()
        val result = verify(json, false)
        if (file != null) {
            try {
                val payload = json.toByteArray(Charsets.UTF_8)
                if (payload.size <= MAX_BYTES - DIGEST_BYTES) {
                    val temporary = File.createTempFile(NAME, ".tmp", directory)
                    try {
                        temporary.writeBytes(digest(fingerprint, payload) + payload)
                        temporary.renameTo(file)
                    } finally {
                        temporary.delete()
                    }
                }
            } catch (_: Exception) {
                // Disk pressure must not disable an otherwise working adapter.
            }
        }
        return result
    }

    // A consistency check, not a trust boundary. Both inputs have fixed length.
    private fun digest(fingerprint: String, payload: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").apply {
            update(RemapTable.SCHEMA.toByteArray(Charsets.UTF_8))
            update(fingerprint.toByteArray(Charsets.UTF_8))
        }.digest(payload)
}

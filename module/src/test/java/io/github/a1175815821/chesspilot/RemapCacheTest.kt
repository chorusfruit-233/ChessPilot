package io.github.a1175815821.chesspilot

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RemapCacheTest {
    @get:Rule val folder = TemporaryFolder()
    private val root get() = folder.root
    private var scans = 0

    private fun load(dex: String = "a", dir: File? = root) =
        RemapCache.load(dir, dex, { "profile-" + (++scans) }) { json, cached -> json to cached }

    @Test fun exactFingerprintReusesVerifiedMappingAndUpgradeReplacesIt() {
        assertEquals("profile-1" to false, load())
        assertEquals("profile-1" to true, load())
        assertEquals("profile-2" to false, load("b"))
        assertEquals("profile-2" to true, load("b"))
        assertEquals(2, scans)
        assertEquals(1, root.listFiles()!!.size)
    }

    @Test fun rejectedCacheRetriesDiscoveryInTheSameCall() {
        load()
        val result = RemapCache.load(root, "a", { "fresh" }) { json, cached ->
            if (cached) throw NoClassDefFoundError()
            json
        }
        assertEquals("fresh", result)
        assertEquals("fresh" to true, load())
        val retry = RemapCache.load(root, "a", { "next" }) { json, cached ->
            if (cached) throw NoSuchMethodException()
            json
        }
        assertEquals("next", retry)
        assertEquals("next" to true, load())
    }

    @Test fun cacheOnlyAfterSuccessfulVerification() {
        assertThrows(NoSuchMethodException::class.java) {
            RemapCache.load(root, "a", { "broken" }) { _, _ -> throw NoSuchMethodException() }
        }
        assertEquals(0, root.listFiles()!!.size)
        assertEquals("profile-1" to false, load())
    }

    @Test fun damagedOrOversizeFilesAreMisses() {
        load()
        val cache = root.listFiles()!!.single()
        cache.writeBytes(cache.readBytes().apply { this[lastIndex]++ })
        assertEquals("profile-2" to false, load())
        cache.writeBytes(byteArrayOf(1))
        assertEquals("profile-3" to false, load())
        cache.writeBytes(ByteArray(65_536))
        assertEquals("profile-4" to false, load())
        assertEquals("profile-4" to true, load())
    }

    @Test fun absentOrUnwritableDirectoryStillAllowsDiscovery() {
        assertEquals("profile-1" to false, load(dir = null))
        assertEquals("profile-2" to false, load(dir = folder.newFile()))
        assertEquals("profile-3" to false, load(dir = File(root, "absent")))
    }
}

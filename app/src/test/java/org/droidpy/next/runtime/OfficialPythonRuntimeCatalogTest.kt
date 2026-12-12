package org.droidpy.next.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficialPythonRuntimeCatalogTest {
    @Test
    fun listsOfficial314AsPrimaryAnd315AsSecondary() {
        val releases = OfficialPythonRuntimeCatalog.available()

        assertEquals(listOf("3.14.11", "3.15.3"), releases.map { it.version })
        assertEquals(OfficialPythonRuntimeCatalog.Channel.PRIMARY, releases[0].channel)
        assertEquals(OfficialPythonRuntimeCatalog.Channel.SECONDARY, releases[1].channel)
        assertEquals("3.14.11", OfficialPythonRuntimeCatalog.primary().version)
    }

    @Test
    fun pinsOfficialArchiveUrlsAndSha256Digests() {
        val expected = mapOf(
            "3.14.11" to (
                "https://www.python.org/ftp/python/3.14.11/python-3.14.11-aarch64-linux-android.tar.gz" to
                    "7d4ee7897a964d7045a4f0938d19491583a5e747165d69ad25dfa038189e8ab4"
                ),
            "3.15.3" to (
                "https://www.python.org/ftp/python/3.15.3/python-3.15.3-aarch64-linux-android.tar.gz" to
                    "d15c5fd798d5e159754a75ac7a20af3915a6204f2afa49fbc82b49eb367dbdeb"
                )
        )

        OfficialPythonRuntimeCatalog.available().forEach { release ->
            val (url, sha256) = expected.getValue(release.version)
            assertEquals(url, release.downloadUrl)
            assertEquals(sha256, release.sha256)
            assertTrue(release.sha256.matches(Regex("^[0-9a-f]{64}$")))
            assertTrue(release.downloadUrl.startsWith("https://www.python.org/"))
            assertEquals(
                "python-${release.version}-aarch64-linux-android.tar.gz",
                release.archiveFileName
            )
            assertEquals(
                "libpython${release.version.substringBeforeLast('.')}.so",
                release.libpython
            )
        }
    }


    @Test
    fun retainsOlderPythonVersionsFromFrostworkSourceBuildMatrix() {
        val targets = OfficialPythonRuntimeCatalog.sourceBuildTargets()

        assertEquals(listOf("3.10.22", "3.11.18", "3.12.16", "3.13.18"), targets.map { it.version })
        assertEquals("end-of-life", targets.first().lifecycle)
        assertEquals("cpython-official-android-build-script", targets.last().builder)
        targets.forEach { target ->
            assertEquals("Python-${target.version}.tgz", target.sourceArchive)
            assertEquals(
                "https://www.python.org/ftp/python/${target.version}/${target.sourceArchive}",
                target.sourceUrl
            )
            assertTrue(target.sourceSha256.matches(Regex("^[0-9a-f]{64}$")))
        }
        // Source-pinned versions must not be mistaken for downloadable binary releases.
        targets.forEach { assertNull(OfficialPythonRuntimeCatalog.find(it.version)) }
    }

    @Test
    fun exposesFrostworkWheelAndRustBuildTargetSeparatelyFromRuntimeApi() {
        val target = OfficialPythonRuntimeCatalog.buildTarget()

        assertEquals(24, PythonRuntimeSlotRegistry.MIN_RUNTIME_ANDROID_API)
        assertEquals(29, target.minimumWheelApi)
        assertEquals("android_29_arm64_v8a", target.wheelPlatformTag)
        assertEquals("aarch64-linux-android", target.rustTarget)
        assertEquals("30.0.16248370", target.ndkRevision)
    }

    @Test
    fun findsOnlyPinnedOfficialRuntimeVersions() {
        assertNotNull(OfficialPythonRuntimeCatalog.find("3.14.11"))
        assertNotNull(OfficialPythonRuntimeCatalog.find("3.15.3"))
        assertNull(OfficialPythonRuntimeCatalog.find("3.14.10"))
        assertNull(OfficialPythonRuntimeCatalog.find("3.16.0"))
    }
}

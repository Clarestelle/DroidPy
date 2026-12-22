package org.droidpy.next

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class PythonPackageLayoutTest {
    @Test
    fun frostworkFallbackResidesInsideTheSingleRuntimeSitePackagesDirectory() {
        val prefix = File("/data/user/0/org.droidpy.next.beta/files/usr")
        val pythonLib = File(prefix, "lib/python3.14")
        val sitePackages = PythonPackageLayout.sitePackages(pythonLib)

        assertEquals(File(prefix, "lib/python3.14/site-packages"), sitePackages)
        assertEquals(File(sitePackages, "frostwork"), PythonPackageLayout.frostworkPackage(sitePackages))
        assertEquals(
            File(sitePackages, "frostwork-0.3.1+android.dist-info"),
            PythonPackageLayout.frostworkMetadata(sitePackages)
        )
    }

    @Test
    fun fallbackSeedOnlyCreatesOrUpdatesDroidPyOwnedPackageAndMetadata() {
        assertEquals(
            true,
            PythonPackageLayout.shouldSeedFrostworkFallback(false, false, false, false)
        )
        assertEquals(
            true,
            PythonPackageLayout.shouldSeedFrostworkFallback(true, true, true, true)
        )
        assertEquals(
            false,
            PythonPackageLayout.shouldSeedFrostworkFallback(true, false, false, false)
        )
        assertEquals(
            false,
            PythonPackageLayout.shouldSeedFrostworkFallback(false, false, true, false)
        )
    }

    @Test
    fun onlyRemovesDroidPyFallbackMetadataAfterNativeFrostworkAppears() {
        assertEquals(true, PythonPackageLayout.shouldRemoveFallbackMetadata(true, true))
        assertEquals(false, PythonPackageLayout.shouldRemoveFallbackMetadata(true, false))
        assertEquals(false, PythonPackageLayout.shouldRemoveFallbackMetadata(false, true))
    }
}

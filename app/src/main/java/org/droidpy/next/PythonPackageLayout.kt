package org.droidpy.next

import java.io.File

/**
 * Canonical locations for importable Python distributions in DroidPy.
 * Runtime support scripts live outside this tree; all packages live here.
 */
internal object PythonPackageLayout {
    fun sitePackages(pythonLibDirectory: File): File =
        File(pythonLibDirectory, "site-packages")

    fun frostworkPackage(sitePackagesDirectory: File): File =
        File(sitePackagesDirectory, "frostwork")

    fun frostworkMetadata(sitePackagesDirectory: File): File =
        File(sitePackagesDirectory, "frostwork-0.3.1+android.dist-info")
}

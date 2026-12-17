package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyOfficialPythonDataCleanupTest {
    @Test
    fun removesOnlyOfficialRuntimeOwnedDirectoriesAndPreservesTermuxAndUserData() {
        withRoot { root ->
            write(root, "python-runtimes/slots/slot-a/bin/python", "runtime")
            write(root, "py_user/lib/python/runtimes/official-jni/site-packages/native.so", "native")
            write(root, "py_user/lib/python/site-packages/shared.py", "shared")
            write(root, "py_user/lib/python/runtimes/termux/site-packages/termux.so", "termux")
            write(root, "usr/bin/python", "termux-prefix")
            write(root, "droidpy_workspace/project/main.py", "user-work")

            val result = LegacyOfficialPythonDataCleanup.cleanup(root)

            assertTrue(result.removedEntries >= 6)
            assertTrue(result.freedBytes > 0L)
            assertTrue(result.failures.isEmpty())
            assertFalse(File(root, "python-runtimes").exists())
            assertFalse(File(root, "py_user/lib/python/runtimes/official-jni").exists())
            assertTrue(File(root, "py_user/lib/python/site-packages/shared.py").isFile)
            assertTrue(File(root, "py_user/lib/python/runtimes/termux/site-packages/termux.so").isFile)
            assertTrue(File(root, "usr/bin/python").isFile)
            assertTrue(File(root, "droidpy_workspace/project/main.py").isFile)
        }
    }

    @Test
    fun cleanupIsIdempotent() {
        withRoot { root ->
            write(root, "python-runtimes/cache/archive.zip", "archive")
            val first = LegacyOfficialPythonDataCleanup.cleanup(root)
            val second = LegacyOfficialPythonDataCleanup.cleanup(root)

            assertTrue(first.removedEntries > 0)
            assertEquals(0, second.removedEntries)
            assertEquals(0L, second.freedBytes)
            assertTrue(second.failures.isEmpty())
        }
    }

    @Test
    fun deletesTargetSymlinkWithoutTouchingItsExternalDestination() {
        withRoot { root ->
            val outside = Files.createTempDirectory("droidpy-official-cleanup-outside").toFile()
            try {
                write(outside, "keep.txt", "outside-data")
                Files.createSymbolicLink(File(root, "python-runtimes").toPath(), outside.toPath())

                val result = LegacyOfficialPythonDataCleanup.cleanup(root)

                assertFalse(Files.exists(File(root, "python-runtimes").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                assertTrue(File(outside, "keep.txt").isFile)
                assertTrue(result.failures.isEmpty())
            } finally {
                outside.deleteRecursively()
            }
        }
    }

    @Test
    fun skipsTargetWhenAnAncestorIsSymlinkAndPreservesExternalTree() {
        withRoot { root ->
            val outside = Files.createTempDirectory("droidpy-official-cleanup-ancestor").toFile()
            try {
                write(outside, "official-jni/keep.txt", "outside-data")
                val runtimesParent = File(root, "py_user/lib/python/runtimes")
                runtimesParent.parentFile.mkdirs()
                Files.createSymbolicLink(runtimesParent.toPath(), outside.toPath())

                val result = LegacyOfficialPythonDataCleanup.cleanup(root)

                assertTrue(File(outside, "official-jni/keep.txt").isFile)
                assertTrue(Files.isSymbolicLink(runtimesParent.toPath()))
                assertTrue(result.skippedTargets.contains("py_user/lib/python/runtimes/official-jni"))
                assertTrue(result.failures.isEmpty())
            } finally {
                outside.deleteRecursively()
            }
        }
    }

    private fun write(root: File, relative: String, content: String) {
        val file = File(root, relative)
        file.parentFile?.mkdirs()
        file.writeText(content)
    }

    private fun withRoot(block: (File) -> Unit) {
        val root = Files.createTempDirectory("droidpy-official-cleanup-root").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }
}

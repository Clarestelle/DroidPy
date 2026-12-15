package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TermuxBootstrapPathGuardTest {
    @Test
    fun acceptsNestedArchiveEntriesAndNormalizedPathsInsideRoot() {
        withRoot { root ->
            val nested = TermuxBootstrapPathGuard.resolveArchiveEntry(root, "share/python/../python/site.py")
            assertEquals(File(root, "share/python/site.py").absolutePath, nested.absolutePath)
        }
    }

    @Test
    fun rejectsParentTraversalOutsideExtractionRoot() {
        withRoot { root ->
            assertThrows(IllegalArgumentException::class.java) {
                TermuxBootstrapPathGuard.resolveArchiveEntry(root, "../outside/payload")
            }
            assertThrows(IllegalArgumentException::class.java) {
                TermuxBootstrapPathGuard.resolveArchiveEntry(root, "nested/../../outside/payload")
            }
        }
    }

    @Test
    fun rejectsAbsoluteArchiveEntryPaths() {
        withRoot { root ->
            assertThrows(IllegalArgumentException::class.java) {
                TermuxBootstrapPathGuard.resolveArchiveEntry(root, "/data/local/tmp/payload")
            }
        }
    }

    @Test
    fun rejectsSiblingDirectoryThatOnlySharesRootStringPrefix() {
        withRoot { root ->
            val sibling = File(root.parentFile, root.name + "_outside/payload")
            assertThrows(IllegalArgumentException::class.java) {
                TermuxBootstrapPathGuard.resolveArchiveEntry(root, "../" + sibling.name + "/payload")
            }
        }
    }

    @Test
    fun rejectsSymlinkParentThatResolvesOutsideExtractionRoot() {
        withRoot { root ->
            val outside = Files.createTempDirectory(root.parentFile.toPath(), "droidpy-bootstrap-outside").toFile()
            val redirect = File(root, "redirect")
            try {
                Files.createSymbolicLink(redirect.toPath(), outside.toPath())
                assertThrows(IllegalArgumentException::class.java) {
                    TermuxBootstrapPathGuard.resolveSymlinkPath(root, "redirect/escape-link")
                }
            } finally {
                redirect.delete()
                outside.deleteRecursively()
            }
        }
    }

    private fun withRoot(block: (File) -> Unit) {
        val root = Files.createTempDirectory("droidpy-bootstrap-root").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }
}

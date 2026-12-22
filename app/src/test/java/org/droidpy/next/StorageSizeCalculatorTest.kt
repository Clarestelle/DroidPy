package org.droidpy.next

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Test

class StorageSizeCalculatorTest {
    @Test
    fun countsRegularFilesButDoesNotFollowOrDoubleCountSymlinks() {
        val root = Files.createTempDirectory("droidpy-storage-size").toFile()
        try {
            val payload = root.resolve("payload.bin")
            payload.writeBytes(ByteArray(257) { it.toByte() })
            val alias = root.resolve("alias.bin")
            Files.createSymbolicLink(alias.toPath(), payload.toPath())

            assertEquals(257L, StorageSizeCalculator.directorySize(root))
            assertEquals(0L, StorageSizeCalculator.directorySize(alias))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun ignoresBrokenSymlinksAndCountsNestedRegularFiles() {
        val root = Files.createTempDirectory("droidpy-storage-nested").toFile()
        try {
            val nested = root.resolve("a/b")
            assertEquals(true, nested.mkdirs())
            nested.resolve("data.bin").writeBytes(ByteArray(513))
            Files.createSymbolicLink(root.resolve("broken").toPath(), root.resolve("missing").toPath())

            assertEquals(513L, StorageSizeCalculator.directorySize(root))
        } finally {
            root.deleteRecursively()
        }
    }
}

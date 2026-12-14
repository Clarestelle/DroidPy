package org.droidpy.next.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File
import java.nio.file.Files

class NativeDiagnosticsScriptLocatorTest {
    @Test
    fun resolvesTheHelperFromHomeRatherThanPrefix() {
        val root = Files.createTempDirectory("droidpy-native-diagnostics").toFile()
        try {
            val home = File(root, "files/home")
            val prefix = File(root, "files/usr")

            val script = NativeDiagnosticsScriptLocator.resolve(home)

            assertEquals(
                File(home, ".droidpy_lib/droidpy_native.py").canonicalPath,
                script.canonicalPath
            )
            assertFalse(script.canonicalPath.startsWith(prefix.canonicalPath + File.separator))
        } finally {
            root.deleteRecursively()
        }
    }
}

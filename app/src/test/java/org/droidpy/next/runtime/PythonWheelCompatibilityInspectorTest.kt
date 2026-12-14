package org.droidpy.next.runtime

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PythonWheelCompatibilityInspectorTest {
    @Test
    fun acceptsUniversalPurePythonWheelWhenRuntimeRequirementMatches() = withWheel(
        "sample_pkg-1.2.0-py3-none-any.whl",
        wheelMetadata = "Wheel-Version: 1.0\nRoot-Is-Purelib: true\nTag: py3-none-any\n",
        packageMetadata = "Metadata-Version: 2.1\nName: sample-pkg\nVersion: 1.2.0\nRequires-Python: >=3.9\n"
    ) { wheel ->
        val result = PythonWheelCompatibilityInspector.inspect(wheel, "3.14") { specifier, version ->
            specifier == ">=3.9" && version == "3.14"
        }

        assertEquals(PythonWheelCompatibilityInspector.Placement.SHARED_PURE_PYTHON_CANDIDATE, result.placement)
        assertEquals("sample_pkg", result.distribution)
        assertEquals("1.2.0", result.version)
        assertEquals(">=3.9", result.requiresPython)
        assertNull(result.reason)
    }

    @Test
    fun keepsAbiSpecificWheelInRuntimeOverlay() = withWheel(
        "sample_pkg-1.2.0-cp314-cp314-android_29_arm64.whl",
        wheelMetadata = "Wheel-Version: 1.0\nRoot-Is-Purelib: true\nTag: cp314-cp314-android_29_arm64\n",
        packageMetadata = "Name: sample-pkg\nVersion: 1.2.0\n"
    ) { wheel ->
        val result = PythonWheelCompatibilityInspector.inspect(wheel, "3.14") { _, _ -> true }

        assertEquals(PythonWheelCompatibilityInspector.Placement.RUNTIME_OVERLAY, result.placement)
        assertNotNull(result.reason)
    }

    @Test
    fun keepsWheelWithNativeExtensionOrPthFileInRuntimeOverlay() = withWheel(
        "sample_pkg-1.2.0-py3-none-any.whl",
        wheelMetadata = "Root-Is-Purelib: true\nTag: py3-none-any\n",
        packageMetadata = "Name: sample-pkg\nVersion: 1.2.0\n",
        extraEntries = mapOf("sample_pkg/native.so" to "binary", "sample_pkg/startup.pth" to "import startup")
    ) { wheel ->
        val result = PythonWheelCompatibilityInspector.inspect(wheel, "3.14") { _, _ -> true }

        assertEquals(PythonWheelCompatibilityInspector.Placement.RUNTIME_OVERLAY, result.placement)
        assertTrue(result.reason.orEmpty().contains("native"))
    }

    @Test
    fun keepsWheelWhenRequiresPythonDoesNotMatchRuntime() = withWheel(
        "sample_pkg-1.2.0-py3-none-any.whl",
        wheelMetadata = "Root-Is-Purelib: true\nTag: py3-none-any\n",
        packageMetadata = "Name: sample-pkg\nVersion: 1.2.0\nRequires-Python: >=3.15\n"
    ) { wheel ->
        val result = PythonWheelCompatibilityInspector.inspect(wheel, "3.14") { specifier, version ->
            specifier == ">=3.15" && version >= "3.15"
        }

        assertEquals(PythonWheelCompatibilityInspector.Placement.RUNTIME_OVERLAY, result.placement)
        assertEquals(">=3.15", result.requiresPython)
    }

    @Test
    fun rejectsMismatchedWheelMetadataTagsAndNonPurelibWheel() = withWheel(
        "sample_pkg-1.2.0-py3-none-any.whl",
        wheelMetadata = "Root-Is-Purelib: false\nTag: py3-none-any\n",
        packageMetadata = "Name: sample-pkg\nVersion: 1.2.0\n"
    ) { wheel ->
        val result = PythonWheelCompatibilityInspector.inspect(wheel, "3.14") { _, _ -> true }

        assertEquals(PythonWheelCompatibilityInspector.Placement.RUNTIME_OVERLAY, result.placement)
        assertTrue(result.reason.orEmpty().contains("Root-Is-Purelib"))
    }

    private fun withWheel(
        filename: String,
        wheelMetadata: String,
        packageMetadata: String,
        extraEntries: Map<String, String> = emptyMap(),
        block: (File) -> Unit
    ) {
        val root = Files.createTempDirectory("droidpy-wheel-inspector").toFile()
        try {
            val wheel = File(root, filename)
            ZipOutputStream(FileOutputStream(wheel)).use { zip ->
                zip.putEntry("sample_pkg/__init__.py", "VALUE = 1")
                zip.putEntry("sample_pkg-1.2.0.dist-info/WHEEL", wheelMetadata)
                zip.putEntry("sample_pkg-1.2.0.dist-info/METADATA", packageMetadata)
                extraEntries.forEach { (path, content) -> zip.putEntry(path, content) }
            }
            block(wheel)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun ZipOutputStream.putEntry(path: String, content: String) {
        putNextEntry(ZipEntry(path))
        write(content.toByteArray(Charsets.UTF_8))
        closeEntry()
    }
}

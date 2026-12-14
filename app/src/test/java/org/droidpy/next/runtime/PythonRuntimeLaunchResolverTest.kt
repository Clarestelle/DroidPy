package org.droidpy.next.runtime

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PythonRuntimeLaunchResolverTest {
    @Test
    fun usesLegacyTermuxPythonWhenNoOfficialRuntimeIsActivated() {
        val root = createTempDir(prefix = "python-launch-")
        try {
            val termux = File(root, "usr").apply { mkdirs() }
            val executable = File(termux, "bin/python3").apply {
                parentFile?.mkdirs()
                writeText("#!/system/bin/sh\n")
                setExecutable(true)
            }
            val resolver = PythonRuntimeLaunchResolver(root, termux)
            assertNull(resolver.resolveOfficialRuntime())
            val launch = resolver.resolve()
            assertEquals(executable.canonicalFile, launch.executable)
            assertEquals(PythonRuntimeLaunchResolver.Launch.Source.TERMUX, launch.source)
            val environment = mutableMapOf("PYTHONPATH" to "legacy-path")
            launch.applyEnvironment(environment)
            assertEquals("legacy-path", environment["PYTHONPATH"])
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun resolvesVersionedTermuxPythonExecutableWhenGenericNamesAreAbsent() {
        val root = createTempDir(prefix = "python-launch-")
        try {
            val termux = File(root, "usr").apply { mkdirs() }
            val executable = File(termux, "bin/python3.14").apply {
                parentFile?.mkdirs()
                writeText("#!/system/bin/sh\\n")
                setExecutable(true)
            }
            val resolver = PythonRuntimeLaunchResolver(root, termux)
            assertNull(resolver.resolveOfficialRuntime())
            val launch = resolver.resolve()
            assertEquals(executable.canonicalFile, launch.executable)
            assertEquals(PythonRuntimeLaunchResolver.Launch.Source.TERMUX, launch.source)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun resolvesActivatedOfficialEmbeddedRuntimeWithoutRequiringBinPython() {
        val root = createTempDir(prefix = "python-launch-")
        try {
            val registry = PythonRuntimeSlotRegistry(root)
            val slot = registry.slotDirectory(PythonRuntimeSlotRegistry.Slot.A).apply { mkdirs() }
            val prefix = File(slot, "prefix")
            File(prefix, "lib/libpython3.14.so").apply {
                parentFile?.mkdirs()
                writeBytes(byteArrayOf(1))
            }
            registry.recordVerifiedInstall(
                slot = PythonRuntimeSlotRegistry.Slot.A,
                version = PythonRuntimeSlotRegistry.Version.parse("3.14.11"),
                distribution = PythonRuntimeSlotRegistry.OFFICIAL_ANDROID_DISTRIBUTION,
                abi = PythonRuntimeSlotRegistry.ANDROID_ABI,
                androidApi = PythonRuntimeSlotRegistry.MIN_RUNTIME_ANDROID_API,
                soabi = "cpython-314-aarch64-linux-android",
                archiveSha256 = "a".repeat(64)
            )
            registry.activate(PythonRuntimeSlotRegistry.Slot.A)
            val resolver = PythonRuntimeLaunchResolver(root, File(root, "usr"))
            assertEquals("3.14.11", resolver.resolveOfficialRuntime()!!.version.toString())
            val error = assertThrows(IllegalStateException::class.java) { resolver.resolve() }
            assertTrue(error.message!!.contains("must be launched through JNI"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun doesNotSilentlyFallbackWhenActivatedOfficialRuntimeIsBroken() {
        val root = createTempDir(prefix = "python-launch-")
        try {
            val registry = PythonRuntimeSlotRegistry(root)
            val slot = registry.slotDirectory(PythonRuntimeSlotRegistry.Slot.A).apply { mkdirs() }
            File(slot, "prefix/lib").mkdirs()
            registry.recordVerifiedInstall(
                slot = PythonRuntimeSlotRegistry.Slot.A,
                version = PythonRuntimeSlotRegistry.Version.parse("3.14.11"),
                distribution = PythonRuntimeSlotRegistry.OFFICIAL_ANDROID_DISTRIBUTION,
                abi = PythonRuntimeSlotRegistry.ANDROID_ABI,
                androidApi = PythonRuntimeSlotRegistry.MIN_RUNTIME_ANDROID_API,
                soabi = "cpython-314-aarch64-linux-android",
                archiveSha256 = "b".repeat(64)
            )
            registry.activate(PythonRuntimeSlotRegistry.Slot.A)
            val termux = File(root, "usr").apply {
                File(this, "bin/python3").apply {
                    parentFile?.mkdirs()
                    writeText("#!/system/bin/sh\n")
                    setExecutable(true)
                }
            }
            assertThrows(IllegalArgumentException::class.java) {
                PythonRuntimeLaunchResolver(root, termux).resolve()
            }
        } finally {
            root.deleteRecursively()
        }
    }
}

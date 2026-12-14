package org.droidpy.next.runtime

import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OfficialPythonRuntimeInstallerTest {
    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("droidpy-python-installer").toFile()
    }

    @Test
    fun installsOnlyAfterArchiveExtractionAndRuntimeProbeSucceed() {
        val fixture = Fixture(root)

        val installed = fixture.installer.install("3.14.11", PythonRuntimeSlotRegistry.Slot.A)

        assertEquals("3.14.11", installed.version)
        assertEquals("cpython-314-aarch64-linux-android", installed.soabi)
        assertEquals(PythonRuntimeSlotRegistry.Slot.A, installed.slot)
        assertTrue(File(installed.runtimePrefix, "lib/libpython3.14.so").isFile)
        assertTrue(File(installed.runtimePrefix, "lib/python3.14/os.py").isFile)
        assertFalse(File(installed.runtimePrefix, "bin/python3").exists())
        assertEquals("3.14.11", fixture.registry.snapshot().runtimeIn(PythonRuntimeSlotRegistry.Slot.A)?.version.toString())
        assertFalse(fixture.staging!!.exists())
        assertFalse(fixture.archive.exists())
    }

    @Test
    fun probeFailureDeletesArchiveAndStagingWithoutRegisteringRuntime() {
        val fixture = Fixture(root, probe = { _, _ -> throw java.io.IOException("probe failed") })

        assertThrows(java.io.IOException::class.java) {
            fixture.installer.install("3.14.11", PythonRuntimeSlotRegistry.Slot.A)
        }

        assertTrue(fixture.staging!!.exists().not())
        assertFalse(fixture.archive.exists())
        assertFalse(fixture.registry.slotDirectory(PythonRuntimeSlotRegistry.Slot.A).exists())
        assertTrue(fixture.registry.snapshot().installed.isEmpty())
    }

    @Test
    fun cancellationAfterProbeRemovesStagedRuntimeAndArchive() {
        val fixture = Fixture(root)
        var cancellationChecks = 0

        assertThrows(CancellationException::class.java) {
            fixture.installer.install(
                "3.14.11",
                PythonRuntimeSlotRegistry.Slot.A,
                isCancelled = { ++cancellationChecks >= 4 }
            )
        }

        assertTrue(fixture.staging!!.exists().not())
        assertFalse(fixture.archive.exists())
        assertTrue(fixture.registry.snapshot().installed.isEmpty())
    }

    @Test
    fun registryCommitFailureRollsPromotedDirectoryBackAndCleansIt() {
        val fixture = Fixture(root, soabi = "")

        assertThrows(IllegalArgumentException::class.java) {
            fixture.installer.install("3.14.11", PythonRuntimeSlotRegistry.Slot.A)
        }

        assertFalse(fixture.staging!!.exists())
        assertFalse(fixture.archive.exists())
        assertFalse(fixture.registry.slotDirectory(PythonRuntimeSlotRegistry.Slot.A).exists())
        assertTrue(fixture.registry.snapshot().installed.isEmpty())
    }

    @Test
    fun refusesToInstallIntoAnOccupiedSlotBeforeDownloading() {
        val fixture = Fixture(root)
        fixture.installRegistryRecord(PythonRuntimeSlotRegistry.Slot.A, "3.14.11")

        assertThrows(IllegalArgumentException::class.java) {
            fixture.installer.install("3.15.3", PythonRuntimeSlotRegistry.Slot.A)
        }

        assertEquals(0, fixture.downloadCalls)
        assertEquals("3.14.11", fixture.registry.snapshot().runtimeIn(PythonRuntimeSlotRegistry.Slot.A)?.version.toString())
    }

    @Test
    fun refusesToReplaceTheActiveSlotBeforeDownloading() {
        val fixture = Fixture(root)
        fixture.installRegistryRecord(PythonRuntimeSlotRegistry.Slot.A, "3.14.11")
        fixture.registry.activate(PythonRuntimeSlotRegistry.Slot.A)

        assertThrows(IllegalArgumentException::class.java) {
            fixture.installer.install("3.15.3", PythonRuntimeSlotRegistry.Slot.A)
        }

        assertEquals(0, fixture.downloadCalls)
        assertEquals(PythonRuntimeSlotRegistry.Slot.A, fixture.registry.snapshot().activeSlot)
    }

    private class Fixture(
        private val root: File,
        private val soabi: String = "cpython-314-aarch64-linux-android",
        probe: ((File, String) -> OfficialPythonRuntimeProbe.Result)? = null
    ) {
        val registry = PythonRuntimeSlotRegistry(root)
        var staging: File? = null
        var downloadCalls = 0
        val archive: File
            get() = File(
                File(File(root, "python-runtimes"), "downloads"),
                OfficialPythonRuntimeCatalog.primary().archiveFileName
            )

        val installer = OfficialPythonRuntimeInstaller(
            filesRoot = root,
            registry = registry,
            downloadArchive = { _, _, destination, _, progress ->
                downloadCalls += 1
                destination.parentFile.mkdirs()
                destination.writeText("fixture archive")
                progress(OfficialPythonRuntimeArchiveDownloader.Progress(15L, 15L))
                OfficialPythonRuntimeArchiveDownloader.DownloadedArchive(
                    destination,
                    "a".repeat(64),
                    destination.length()
                )
            },
            extractArchive = { release, _, filesRoot, progress ->
                val stage = File(
                    File(File(filesRoot, "python-runtimes"), "staging"),
                    "fixture-${UUID.randomUUID()}"
                )
                val prefix = File(stage, "prefix")
                File(prefix, "lib/python3.14/encodings").mkdirs()
                File(prefix, "lib/python3.14/sysconfig").mkdirs()
                File(prefix, "lib/libpython3.14.so").writeBytes(arm64ElfHeader())
                File(prefix, "lib/python3.14/os.py").writeText("import posix")
                File(prefix, "lib/python3.14/encodings/__init__.py").writeText("# encodings")
                File(prefix, "lib/python3.14/sysconfig/__init__.py").writeText("# sysconfig")
                staging = stage
                progress(OfficialPythonRuntimeArchiveExtractor.Progress(1, 1, 0L))
                OfficialPythonRuntimeArchiveExtractor.ExtractedRuntime(
                    stage,
                    prefix,
                    release.version,
                    "a".repeat(64)
                )
            },
            probeRuntime = probe ?: { prefix, version ->
                OfficialPythonRuntimeProbe.Result(
                    File(prefix, "lib/libpython3.14.so"),
                    version,
                    "aarch64",
                    soabi
                )
            }
        )

        private fun arm64ElfHeader(): ByteArray = ByteArray(20).apply {
            this[0] = 0x7f
            this[1] = 'E'.code.toByte()
            this[2] = 'L'.code.toByte()
            this[3] = 'F'.code.toByte()
            this[4] = 2
            this[5] = 1
            this[18] = 183.toByte()
            this[19] = 0
        }

        fun installRegistryRecord(slot: PythonRuntimeSlotRegistry.Slot, version: String) {
            registry.slotDirectory(slot).mkdirs()
            registry.recordVerifiedInstall(
                slot = slot,
                version = PythonRuntimeSlotRegistry.Version.parse(version),
                distribution = PythonRuntimeSlotRegistry.OFFICIAL_ANDROID_DISTRIBUTION,
                abi = PythonRuntimeSlotRegistry.ANDROID_ABI,
                androidApi = PythonRuntimeSlotRegistry.MIN_RUNTIME_ANDROID_API,
                soabi = "cpython-314-aarch64-linux-android",
                archiveSha256 = "b".repeat(64),
                installedAtEpochMs = 1L
            )
        }
    }
}

package org.droidpy.next.runtime

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CancellationException

/**
 * Coordinates the verified install transaction for an official Android ARM64 CPython release.
 *
 * The installer never replaces an occupied or active slot. It downloads and verifies the pinned
 * archive, extracts to disposable staging, validates the embedded libpython and standard-library payload, then atomically
 * promotes the complete staging directory into an empty slot before recording it.
 *
 * JNI initialization and activation are deliberately separate operations: a runtime must be
 * installed and probed before the app attempts to load its process-wide CPython library.
 */
class OfficialPythonRuntimeInstaller(
    private val filesRoot: File,
    private val registry: PythonRuntimeSlotRegistry = PythonRuntimeSlotRegistry(filesRoot),
    private val downloadArchive: (
        OfficialPythonRuntimeCatalog.Release,
        File,
        File,
        () -> Boolean,
        (OfficialPythonRuntimeArchiveDownloader.Progress) -> Unit
    ) -> OfficialPythonRuntimeArchiveDownloader.DownloadedArchive = { release, root, destination, cancelled, progress ->
        OfficialPythonRuntimeArchiveDownloader().download(release, root, destination, cancelled, progress)
    },
    private val extractArchive: (
        OfficialPythonRuntimeCatalog.Release,
        File,
        File,
        (OfficialPythonRuntimeArchiveExtractor.Progress) -> Unit
    ) -> OfficialPythonRuntimeArchiveExtractor.ExtractedRuntime = { release, archive, root, progress ->
        OfficialPythonRuntimeArchiveExtractor().extract(release, archive, root, progress)
    },
    private val probeRuntime: (File, String) -> OfficialPythonRuntimeProbe.Result = { prefix, version ->
        OfficialPythonRuntimeProbe().probe(prefix, version)
    }
) {
    enum class Stage {
        DOWNLOADING,
        EXTRACTING,
        PROBING,
        PROMOTING
    }

    data class Progress(
        val stage: Stage,
        val downloadedBytes: Long = 0L,
        val totalDownloadBytes: Long? = null,
        val extractedEntries: Int = 0,
        val extractedBytes: Long = 0L
    )

    data class InstalledRuntime(
        val slot: PythonRuntimeSlotRegistry.Slot,
        val version: String,
        val soabi: String,
        val archiveSha256: String,
        val runtimeDirectory: File,
        val runtimePrefix: File
    )

    fun install(
        version: String,
        slot: PythonRuntimeSlotRegistry.Slot,
        isCancelled: () -> Boolean = { false },
        onProgress: (Progress) -> Unit = {}
    ): InstalledRuntime {
        val release = OfficialPythonRuntimeCatalog.find(version)
            ?: throw IllegalArgumentException("Python $version is not in the pinned official Android catalog")
        val root = filesRoot.canonicalFile
        require(root.isDirectory) { "DroidPy app-private files directory is unavailable" }

        val before = registry.snapshot()
        require(before.activeSlot != slot) {
            "Cannot replace the active Python runtime slot; switch to the other slot first"
        }
        require(before.runtimeIn(slot) == null) {
            "Python runtime slot ${slot.key.uppercase()} is already occupied; choose an empty slot"
        }

        val runtimeRoot = safeDirectory(root, File(root, "python-runtimes"))
        val downloads = safeDirectory(runtimeRoot, File(runtimeRoot, "downloads"))
        val slotsRoot = safeDirectory(runtimeRoot, File(runtimeRoot, "slots"))
        val target = registry.slotDirectory(slot)
        require(!Files.isSymbolicLink(target.toPath()) && !target.exists()) {
            "Python runtime slot ${slot.key.uppercase()} already exists or is unsafe"
        }
        require(target.parentFile.canonicalFile == slotsRoot.canonicalFile) {
            "Python runtime slot resolves outside the official runtime directory"
        }

        val archive = File(downloads, release.archiveFileName)
        var stagingDirectory: File? = null
        var promoted = false
        try {
            checkCancelled(isCancelled)
            val downloaded = downloadArchive(
                release,
                root,
                archive,
                isCancelled
            ) { value ->
                onProgress(
                    Progress(
                        stage = Stage.DOWNLOADING,
                        downloadedBytes = value.downloadedBytes,
                        totalDownloadBytes = value.totalBytes
                    )
                )
            }

            checkCancelled(isCancelled)
            val extracted = extractArchive(release, downloaded.file, root) { value ->
                onProgress(
                    Progress(
                        stage = Stage.EXTRACTING,
                        extractedEntries = value.entriesExtracted,
                        extractedBytes = value.bytesExtracted
                    )
                )
            }
            stagingDirectory = extracted.stagingDirectory

            checkCancelled(isCancelled)
            onProgress(Progress(Stage.PROBING))
            val probed = probeRuntime(extracted.runtimePrefix, release.version)
            require(probed.machine == "aarch64") {
                "Official CPython runtime is not Android ARM64"
            }
            require(probed.version == release.version) {
                "Official CPython version differs from the pinned release"
            }

            checkCancelled(isCancelled)
            onProgress(Progress(Stage.PROMOTING))
            require(!Files.exists(target.toPath())) {
                "Python runtime slot became occupied during installation"
            }
            moveDirectory(extracted.stagingDirectory, target)
            promoted = true

            val installed = try {
                registry.recordVerifiedInstall(
                    slot = slot,
                    version = PythonRuntimeSlotRegistry.Version.parse(release.version),
                    distribution = PythonRuntimeSlotRegistry.OFFICIAL_ANDROID_DISTRIBUTION,
                    abi = PythonRuntimeSlotRegistry.ANDROID_ABI,
                    androidApi = PythonRuntimeSlotRegistry.MIN_RUNTIME_ANDROID_API,
                    soabi = probed.soabi,
                    archiveSha256 = downloaded.sha256
                )
            } catch (error: Exception) {
                // Restore the staging location if the registry transaction cannot be committed.
                moveDirectory(target, extracted.stagingDirectory)
                promoted = false
                throw error
            }

            val record = installed.runtimeIn(slot)
                ?: throw IllegalStateException("Python runtime registry did not retain the installed slot")
            archive.delete()
            return InstalledRuntime(
                slot = slot,
                version = record.version.toString(),
                soabi = record.soabi,
                archiveSha256 = record.archiveSha256,
                runtimeDirectory = record.runtimeDirectory,
                runtimePrefix = File(record.runtimeDirectory, "prefix")
            )
        } catch (error: Exception) {
            if (!promoted) stagingDirectory?.deleteRecursively()
            if (!promoted) archive.delete()
            throw error
        }
    }

    private fun safeDirectory(parent: File, directory: File): File {
        require(!Files.isSymbolicLink(directory.toPath())) {
            "Official Python runtime directory cannot be a symbolic link"
        }
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Cannot create official Python runtime directory: ${directory.name}")
        }
        val canonicalParent = parent.canonicalFile.toPath()
        val canonicalDirectory = directory.canonicalFile
        require(canonicalDirectory.toPath().startsWith(canonicalParent) && canonicalDirectory.isDirectory) {
            "Official Python runtime directory escapes its parent"
        }
        return canonicalDirectory
    }

    private fun moveDirectory(source: File, destination: File) {
        require(source.isDirectory && !Files.isSymbolicLink(source.toPath())) {
            "Official Python staging directory is missing or unsafe"
        }
        require(!Files.exists(destination.toPath())) {
            "Official Python destination already exists"
        }
        try {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), destination.toPath())
        }
    }

    private fun checkCancelled(isCancelled: () -> Boolean) {
        if (isCancelled()) throw CancellationException("Official Python installation was cancelled")
    }
}

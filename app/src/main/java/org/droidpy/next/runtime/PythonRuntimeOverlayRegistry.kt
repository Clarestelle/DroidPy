package org.droidpy.next.runtime

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * Durable inventory for distributions installed in one runtime-specific overlay.
 *
 * Registration happens only after the overlay promoter has published and verified every file.
 * Existing distributions and overlapping file claims are rejected until an ownership-aware
 * replacement transaction is used; this prevents upgrades from silently orphaning old files.
 */
internal class PythonRuntimeOverlayRegistry(runtimeSitePackages: File) {
    data class InstalledDistribution(
        val name: String,
        val version: String,
        val files: List<String>
    )

    private val root: File
    private val stateFile: File

    init {
        require(!Files.isSymbolicLink(runtimeSitePackages.toPath())) {
            "Runtime package directory cannot be a symbolic link"
        }
        require(runtimeSitePackages.isDirectory || runtimeSitePackages.mkdirs()) {
            "Runtime package directory is unavailable"
        }
        root = runtimeSitePackages.canonicalFile
        val parent = root.parentFile
            ?: throw IllegalArgumentException("Runtime package directory has no parent")
        stateFile = File(parent, REGISTRY_FILE_NAME)
        require(!Files.isSymbolicLink(stateFile.toPath())) {
            "Runtime overlay registry cannot be a symbolic link"
        }
        withRegistryLock {
            recoverInterruptedUpgradeTransactions()
            recoverInterruptedUninstallTransactions()
        }
    }

    fun installedDistributions(): List<InstalledDistribution> = withRegistryLock {
        loadRecords().sortedBy { it.name }
    }

    /**
     * Records a freshly promoted distribution. The supplied files must exactly match its
     * validated RECORD plan and already exist as regular files under this runtime overlay.
     */
    fun registerInstalled(
        plan: PythonStagedDistributionPlanner.DistributionPlan,
        promotedFiles: List<File>
    ): InstalledDistribution = withRegistryLock {
        require(plan.placement == PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY) {
            "Only runtime-overlay distributions can be registered here"
        }
        val name = normalizeName(plan.distribution)
        validateVersion(plan.version)
        require(plan.files.isNotEmpty()) { "Runtime-overlay distribution has no RECORD files" }

        val plannedPaths = plan.files.map { normalizeRelativePath(it.relativePath) }.sorted()
        val promotedPaths = promotedFiles.map(::relativePathForExistingFile).sorted()
        require(plannedPaths == promotedPaths) {
            "Promoted runtime-overlay files do not match the validated distribution RECORD"
        }

        val records = loadRecords().toMutableList()
        require(records.none { it.name == name }) {
            "Runtime-overlay distribution is already registered; replacement requires an ownership transaction"
        }
        val claimed = records.flatMap { it.files }.toSet()
        require(plannedPaths.none { it in claimed }) {
            "Runtime-overlay distribution overlaps files owned by another installed package"
        }

        val installed = InstalledDistribution(name, plan.version, plannedPaths)
        records += installed
        writeRecords(records)
        installed
    }


    /**
     * Replaces one registered distribution as a single ownership transaction.
     *
     * New files are validated and staged by the existing promoter. The previous distribution's
     * files are moved into a private backup before publication; the new inventory is committed
     * only after publication succeeds. Any failure removes the new files and restores the old
     * files. If rollback is incomplete, the transaction directory is deliberately retained.
     */
    fun replaceInstalled(
        stagingDirectory: File,
        plan: PythonStagedDistributionPlanner.DistributionPlan,
        publish: (
            File,
            PythonStagedDistributionPlanner.DistributionPlan,
            File
        ) -> List<File> = { source, distribution, destination ->
            PythonRuntimeOverlayPromoter.promote(source, distribution, destination)
        }
    ): InstalledDistribution = withRegistryLock {
        require(plan.placement == PythonStagedDistributionPlanner.Placement.RUNTIME_OVERLAY) {
            "Only runtime-overlay distributions can be replaced here"
        }
        val name = normalizeName(plan.distribution)
        validateVersion(plan.version)
        require(plan.files.isNotEmpty()) { "Runtime-overlay distribution has no RECORD files" }

        val records = loadRecords()
        val previous = records.firstOrNull { it.name == name }
            ?: throw IllegalArgumentException("Runtime-overlay distribution is not registered")
        val previousPaths = previous.files.toSet()
        val nextPaths = plan.files.map { normalizeRelativePath(it.relativePath) }.sorted()
        require(nextPaths.distinct().size == nextPaths.size) {
            "Replacement distribution contains duplicate file paths"
        }
        val otherClaims = records.filterNot { it.name == name }.flatMap { it.files }.toSet()
        require(nextPaths.none { it in otherClaims }) {
            "Replacement distribution overlaps files owned by another installed package"
        }
        nextPaths.forEach { validateReplacementDestination(it, previousPaths) }

        val previousFiles = previous.files.map(::resolveOwnedFile)
        val replacement = InstalledDistribution(name, plan.version, nextPaths)
        val transaction = Files.createTempDirectory(
            root.toPath(), UPGRADE_TRANSACTION_PREFIX
        ).toFile()
        val backupRoot = File(transaction, "backup")
        val movedBackups = mutableListOf<Pair<File, File>>()
        var promotedFiles = emptyList<File>()

        try {
            // Persist intent before moving any live package file. A new registry instance
            // can then distinguish an interrupted upgrade from a committed one.
            writeUpgradeJournal(transaction, previous, replacement, stagingDirectory, plan)
            require(backupRoot.mkdir()) {
                "Unable to prepare runtime overlay upgrade backup"
            }
            previousFiles.forEach { original ->
                val relative = root.toPath().relativize(original.toPath()).toString()
                    .replace(File.separatorChar, '/')
                val backup = File(backupRoot, relative)
                require(backup.parentFile?.let { it.isDirectory || it.mkdirs() } == true) {
                    "Unable to prepare runtime overlay upgrade backup path"
                }
                Files.move(original.toPath(), backup.toPath())
                movedBackups += original to backup
            }

            promotedFiles = publish(stagingDirectory, plan, root)
            val promotedPaths = promotedFiles.map(::relativePathForExistingFile).sorted()
            require(promotedPaths == nextPaths) {
                "Promoted replacement files do not match the validated distribution RECORD"
            }

            writeRecords(records.map { if (it.name == name) replacement else it })
            runCatching { transaction.deleteRecursively() }
            replacement
        } catch (error: Exception) {
            val rollbackFailures = mutableListOf<Exception>()

            val failedPublicationFiles = (
                promotedFiles +
                    (error as? PythonRuntimeOverlayPromotionException)?.residualFiles.orEmpty()
                ).distinct()
            failedPublicationFiles.asReversed().forEach { file ->
                try {
                    if (Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        val relative = relativePathForExistingFile(file)
                        require(relative in nextPaths) {
                            "Failed publisher reported a file outside the replacement RECORD"
                        }
                        Files.deleteIfExists(file.toPath())
                    }
                } catch (rollbackError: Exception) {
                    rollbackFailures += rollbackError
                }
            }
            movedBackups.asReversed().forEach { (original, backup) ->
                try {
                    require(Files.exists(backup.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        "Runtime overlay upgrade backup is missing"
                    }
                    require(!Files.exists(original.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        "Cannot restore previous runtime package over a newly-created file"
                    }
                    require(original.parentFile?.let { it.isDirectory || it.mkdirs() } == true) {
                        "Cannot recreate runtime package directory during upgrade rollback"
                    }
                    Files.move(backup.toPath(), original.toPath())
                } catch (rollbackError: Exception) {
                    rollbackFailures += rollbackError
                }
            }

            if (rollbackFailures.isEmpty()) {
                transaction.deleteRecursively()
                throw error
            }

            val rollbackError = IllegalStateException(
                "Runtime overlay upgrade rollback was incomplete; recovery files remain at " +
                    transaction.absolutePath,
                error
            )
            rollbackFailures.forEach(rollbackError::addSuppressed)
            throw rollbackError
        }
    }

    /**
     * Removes one distribution using its recorded file ownership. Files are first moved into
     * a private quarantine directory; the inventory is committed only after every move succeeds.
     * If the inventory update fails, the original files are restored before the error is returned.
     */
    fun uninstall(name: String): InstalledDistribution? = withRegistryLock {
        val normalizedName = normalizeName(name)
        val records = loadRecords()
        val installed = records.firstOrNull { it.name == normalizedName }
            ?: return@withRegistryLock null
        val ownedFiles = installed.files.map(::resolveOwnedFile)
        val transaction = Files.createTempDirectory(
            root.toPath(), UNINSTALL_TRANSACTION_PREFIX
        ).toFile()
        val backupRoot = File(transaction, "backup")
        val moved = mutableListOf<Pair<File, File>>()

        try {
            // Persist intent before moving owned files so startup can finish rollback or cleanup.
            writeUninstallJournal(transaction, installed)
            require(backupRoot.mkdir()) {
                "Unable to prepare runtime overlay uninstall transaction"
            }
            ownedFiles.forEach { original ->
                val relative = root.toPath().relativize(original.toPath()).toString()
                    .replace(File.separatorChar, '/')
                val backup = File(backupRoot, relative)
                require(backup.parentFile?.let { it.isDirectory || it.mkdirs() } == true) {
                    "Unable to prepare runtime overlay uninstall transaction"
                }
                Files.move(original.toPath(), backup.toPath())
                moved += original to backup
            }
            writeRecords(records.filterNot { it.name == normalizedName })
        } catch (error: Exception) {
            val rollbackFailures = mutableListOf<Exception>()
            moved.asReversed().forEach { (original, backup) ->
                try {
                    require(Files.exists(backup.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        "Runtime overlay uninstall backup is missing"
                    }
                    require(!Files.exists(original.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        "Cannot restore runtime package over a newly-created file"
                    }
                    require(original.parentFile?.let { it.isDirectory || it.mkdirs() } == true) {
                        "Cannot recreate runtime package directory during rollback"
                    }
                    Files.move(backup.toPath(), original.toPath())
                } catch (rollbackError: Exception) {
                    rollbackFailures += rollbackError
                }
            }
            if (rollbackFailures.isEmpty()) {
                transaction.deleteRecursively()
                throw error
            }

            // Never delete the only remaining copy of package files when rollback is incomplete.
            val rollbackError = IllegalStateException(
                "Runtime overlay uninstall rollback was incomplete; recovery files remain at " +
                    transaction.absolutePath,
                error
            )
            rollbackFailures.forEach(rollbackError::addSuppressed)
            throw rollbackError
        }

        // Inventory ownership is committed. A failed cleanup leaves only quarantined files.
        runCatching { transaction.deleteRecursively() }
        installed
    }

    private fun writeUninstallJournal(
        transaction: File,
        previous: InstalledDistribution
    ) {
        val payload = JSONObject()
            .put("schema_version", UNINSTALL_JOURNAL_SCHEMA)
            .put("operation", "uninstall")
            .put("previous", distributionToJson(previous))
        val temporary = File(transaction, "journal.json.tmp")
        val journal = File(transaction, "journal.json")
        require(!Files.isSymbolicLink(temporary.toPath()) && !Files.isSymbolicLink(journal.toPath())) {
            "Runtime overlay uninstall journal cannot be a symbolic link"
        }
        temporary.writeText(payload.toString(2), Charsets.UTF_8)
        try {
            Files.move(temporary.toPath(), journal.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary.toPath(), journal.toPath())
        }
    }


    private fun writeUpgradeJournal(
        transaction: File,
        previous: InstalledDistribution,
        replacement: InstalledDistribution,
        stagingDirectory: File,
        plan: PythonStagedDistributionPlanner.DistributionPlan
    ) {
        val fingerprints = replacementFileFingerprints(stagingDirectory, plan)
        val fingerprintRows = JSONArray()
        fingerprints.forEach { fingerprint ->
            fingerprintRows.put(
                JSONObject()
                    .put("path", fingerprint.relativePath)
                    .put("size", fingerprint.size)
                    .put("sha256", fingerprint.sha256)
            )
        }
        val payload = JSONObject()
            .put("schema_version", UPGRADE_JOURNAL_SCHEMA)
            .put("operation", "replace")
            .put("previous", distributionToJson(previous))
            .put("replacement", distributionToJson(replacement))
            .put("replacement_files", fingerprintRows)
        val temporary = File(transaction, "journal.json.tmp")
        val journal = File(transaction, "journal.json")
        require(!Files.isSymbolicLink(temporary.toPath()) && !Files.isSymbolicLink(journal.toPath())) {
            "Runtime overlay upgrade journal cannot be a symbolic link"
        }
        temporary.writeText(payload.toString(2), Charsets.UTF_8)
        try {
            Files.move(temporary.toPath(), journal.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary.toPath(), journal.toPath())
        }
    }

    private data class FileFingerprint(
        val relativePath: String,
        val size: Long,
        val sha256: String
    )

    /**
     * Captures the exact staged bytes expected to be published. Recovery uses these fingerprints
     * before deleting any replacement file, so a path occupied by unrelated data is preserved.
     */
    private fun replacementFileFingerprints(
        stagingDirectory: File,
        plan: PythonStagedDistributionPlanner.DistributionPlan
    ): List<FileFingerprint> {
        require(!Files.isSymbolicLink(stagingDirectory.toPath()) && stagingDirectory.isDirectory) {
            "Runtime overlay replacement staging directory is unsafe"
        }
        val stagingRoot = stagingDirectory.canonicalFile.toPath()
        return plan.files.map { planned ->
            val relative = normalizeRelativePath(planned.relativePath)
            val lexical = planned.source.absoluteFile.toPath().normalize()
            require(lexical.startsWith(stagingRoot) && lexical != stagingRoot) {
                "Replacement staging file escapes its isolated directory"
            }
            var current = stagingRoot.toFile()
            stagingRoot.relativize(lexical).forEach { segment ->
                current = File(current, segment.toString())
                require(!Files.isSymbolicLink(current.toPath())) {
                    "Replacement staging files cannot traverse symbolic links"
                }
            }
            val canonical = lexical.toFile().canonicalFile
            require(canonical.toPath() == lexical &&
                Files.isRegularFile(canonical.toPath(), LinkOption.NOFOLLOW_LINKS)
            ) { "Replacement staging entry is not a regular file" }
            val bytes = canonical.readBytes()
            FileFingerprint(
                relativePath = relative,
                size = bytes.size.toLong(),
                sha256 = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(bytes)
                )
            )
        }.also { fingerprints ->
            require(fingerprints.map { it.relativePath }.distinct().size == fingerprints.size &&
                fingerprints.map { it.relativePath }.sorted() ==
                    plan.files.map { normalizeRelativePath(it.relativePath) }.sorted()
            ) { "Replacement journal file fingerprints are incomplete or duplicated" }
        }
    }

    private fun readReplacementFileFingerprints(
        payload: JSONObject,
        replacement: InstalledDistribution
    ): Map<String, FileFingerprint> {
        val rows = payload.getJSONArray("replacement_files")
        val fingerprints = (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            val path = normalizeRelativePath(row.getString("path"))
            val size = row.getLong("size")
            val digest = row.getString("sha256")
            require(size >= 0L && runCatching {
                val decoded = Base64.getUrlDecoder().decode(digest)
                decoded.size == 32
            }.getOrDefault(false)) {
                "Runtime overlay upgrade journal contains an invalid file fingerprint"
            }
            FileFingerprint(path, size, digest)
        }
        require(fingerprints.map { it.relativePath }.distinct().size == fingerprints.size &&
            fingerprints.map { it.relativePath }.sorted() == replacement.files.sorted()
        ) { "Runtime overlay upgrade journal has incomplete file fingerprints" }
        return fingerprints.associateBy { it.relativePath }
    }

    private fun distributionToJson(record: InstalledDistribution): JSONObject {
        val files = JSONArray()
        record.files.sorted().forEach(files::put)
        return JSONObject()
            .put("name", record.name)
            .put("version", record.version)
            .put("files", files)
    }

    private fun distributionFromJson(payload: JSONObject): InstalledDistribution {
        val name = normalizeName(payload.getString("name"))
        val version = payload.getString("version").also(::validateVersion)
        val filesArray = payload.getJSONArray("files")
        val files = (0 until filesArray.length())
            .map { normalizeRelativePath(filesArray.getString(it)) }
            .sorted()
        require(files.isNotEmpty() && files.distinct().size == files.size) {
            "Runtime overlay upgrade journal contains invalid file ownership"
        }
        return InstalledDistribution(name, version, files)
    }

    /**
     * Reconciles interrupted upgrade directories before any registry operation is allowed.
     * If the replacement inventory was committed, backups are obsolete. Otherwise, only
     * replacement-only files are removed and the previous owned files are restored.
     */
    private fun recoverInterruptedUpgradeTransactions() {
        val transactions = root.listFiles()
            ?.filter { it.name.startsWith(UPGRADE_TRANSACTION_PREFIX) }
            .orEmpty()
        transactions.forEach { transaction ->
            require(!Files.isSymbolicLink(transaction.toPath()) && transaction.isDirectory) {
                "Runtime overlay upgrade transaction path is unsafe"
            }
            val journal = File(transaction, "journal.json")
            if (!journal.exists()) {
                val backup = File(transaction, "backup")
                require(!backup.exists() || (backup.isDirectory && backup.list().isNullOrEmpty())) {
                    "Runtime overlay upgrade has an incomplete journal; recovery data was preserved"
                }
                transaction.deleteRecursively()
                return@forEach
            }
            require(!Files.isSymbolicLink(journal.toPath()) && journal.isFile) {
                "Runtime overlay upgrade journal is unsafe"
            }
            val payload = JSONObject(journal.readText(Charsets.UTF_8))
            val journalSchema = payload.optInt("schema_version")
            require(journalSchema in 1..UPGRADE_JOURNAL_SCHEMA &&
                payload.optString("operation") == "replace"
            ) { "Unsupported runtime overlay upgrade journal" }
            val previous = distributionFromJson(payload.getJSONObject("previous"))
            val replacement = distributionFromJson(payload.getJSONObject("replacement"))
            val replacementFingerprints = if (journalSchema >= 2) {
                readReplacementFileFingerprints(payload, replacement)
            } else {
                emptyMap()
            }
            require(previous.name == replacement.name) {
                "Runtime overlay upgrade journal changes distribution identity"
            }

            val current = loadRecords().firstOrNull { it.name == replacement.name }
            if (current == replacement) {
                transaction.deleteRecursively()
                return@forEach
            }
            require(current == previous) {
                "Runtime overlay inventory does not match either side of an interrupted upgrade"
            }

            val previousPaths = previous.files.toSet()
            replacement.files.filterNot(previousPaths::contains).forEach { relative ->
                deleteInterruptedUpgradeFile(relative, replacementFingerprints[relative])
            }

            previous.files.forEach { relative ->
                val backup = resolveTransactionPath(File(transaction, "backup"), relative)
                val target = resolveTransactionPath(root, relative)
                if (Files.exists(backup.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    require(Files.isRegularFile(backup.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        "Runtime overlay upgrade backup is not a regular file"
                    }
                    if (Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        require(relative in replacement.files) {
                            "Cannot recover previous package over an unrelated file"
                        }
                        deleteInterruptedUpgradeFile(relative, replacementFingerprints[relative])
                    }
                    ensureRecoveryParentDirectories(relative)
                    Files.move(backup.toPath(), target.toPath())
                } else {
                    require(Files.isRegularFile(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        "Interrupted runtime overlay upgrade is missing both an original file and its backup"
                    }
                }
            }
            transaction.deleteRecursively()
        }
    }

    /**
     * Reconciles interrupted uninstalls. If inventory still owns the package, restore any
     * quarantined files; if ownership was removed, the uninstall committed and quarantine
     * contents can be discarded.
     */
    private fun recoverInterruptedUninstallTransactions() {
        val transactions = root.listFiles()
            ?.filter { it.name.startsWith(UNINSTALL_TRANSACTION_PREFIX) }
            .orEmpty()
        transactions.forEach { transaction ->
            require(!Files.isSymbolicLink(transaction.toPath()) && transaction.isDirectory) {
                "Runtime overlay uninstall transaction path is unsafe"
            }
            val journal = File(transaction, "journal.json")
            if (!journal.exists()) {
                val backup = File(transaction, "backup")
                require(!backup.exists() || (backup.isDirectory && backup.list().isNullOrEmpty())) {
                    "Runtime overlay uninstall has an incomplete journal; recovery data was preserved"
                }
                transaction.deleteRecursively()
                return@forEach
            }
            require(!Files.isSymbolicLink(journal.toPath()) && journal.isFile) {
                "Runtime overlay uninstall journal is unsafe"
            }
            val payload = JSONObject(journal.readText(Charsets.UTF_8))
            require(payload.optInt("schema_version") == UNINSTALL_JOURNAL_SCHEMA &&
                payload.optString("operation") == "uninstall"
            ) { "Unsupported runtime overlay uninstall journal" }
            val previous = distributionFromJson(payload.getJSONObject("previous"))
            val current = loadRecords().firstOrNull { it.name == previous.name }
            if (current == null) {
                // The inventory commit is the uninstall commit point.
                transaction.deleteRecursively()
                return@forEach
            }
            require(current == previous) {
                "Runtime overlay inventory does not match an interrupted uninstall"
            }

            previous.files.forEach { relative ->
                val backup = resolveTransactionPath(File(transaction, "backup"), relative)
                val target = resolveTransactionPath(root, relative)
                if (Files.exists(backup.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    require(Files.isRegularFile(backup.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        "Runtime overlay uninstall backup is not a regular file"
                    }
                    require(!Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        "Cannot restore an uninstalled package over an existing file"
                    }
                    ensureRecoveryParentDirectories(relative)
                    Files.move(backup.toPath(), target.toPath())
                } else {
                    require(Files.isRegularFile(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        "Interrupted runtime overlay uninstall is missing both an original file and its backup"
                    }
                }
            }
            transaction.deleteRecursively()
        }
    }

    private fun deleteInterruptedUpgradeFile(
        relativePath: String,
        fingerprint: FileFingerprint?
    ) {
        val target = resolveTransactionPath(root, relativePath)
        if (!Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        require(Files.isRegularFile(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "Interrupted runtime overlay upgrade encountered a non-file destination"
        }
        require(fingerprint != null) {
            "Cannot safely remove a replacement file from a legacy upgrade journal without a fingerprint"
        }
        val bytes = target.readBytes()
        val actualHash = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(bytes)
        )
        require(bytes.size.toLong() == fingerprint.size && actualHash == fingerprint.sha256) {
            "Interrupted runtime overlay upgrade found an unrelated or modified file; recovery data was preserved"
        }
        Files.delete(target.toPath())
    }

    private fun resolveTransactionPath(base: File, relativePath: String): File {
        val normalized = normalizeRelativePath(relativePath)
        require(!Files.isSymbolicLink(base.toPath())) {
            "Runtime overlay transaction path cannot traverse symbolic links"
        }
        val basePath = base.canonicalFile.toPath()
        val candidate = basePath.resolve(normalized).normalize()
        require(candidate.startsWith(basePath) && candidate != basePath) {
            "Runtime overlay transaction path escapes its directory"
        }
        var current = base
        basePath.relativize(candidate).forEach { segment ->
            current = File(current, segment.toString())
            require(!Files.isSymbolicLink(current.toPath())) {
                "Runtime overlay transaction path cannot traverse symbolic links"
            }
        }
        return candidate.toFile()
    }

    private fun ensureRecoveryParentDirectories(relativePath: String) {
        var current = root
        relativePath.split('/').dropLast(1).forEach { segment ->
            val next = File(current, segment)
            require(!Files.isSymbolicLink(next.toPath())) {
                "Runtime overlay recovery path cannot traverse symbolic links"
            }
            if (!next.exists()) Files.createDirectory(next.toPath())
            require(next.isDirectory && next.canonicalFile.toPath().startsWith(root.toPath())) {
                "Runtime overlay recovery parent is unsafe"
            }
            current = next
        }
    }

    private fun validateReplacementDestination(relativePath: String, previouslyOwned: Set<String>) {
        val normalized = normalizeRelativePath(relativePath)
        val candidate = root.toPath().resolve(normalized).normalize()
        require(candidate.startsWith(root.toPath()) && candidate != root.toPath()) {
            "Replacement package file escapes its runtime overlay"
        }
        var current = root
        root.toPath().relativize(candidate).forEach { segment ->
            current = File(current, segment.toString())
            require(!Files.isSymbolicLink(current.toPath())) {
                "Replacement package paths cannot traverse symbolic links"
            }
        }
        val canonical = candidate.toFile().canonicalFile
        require(canonical.toPath() == candidate && canonical.toPath().startsWith(root.toPath())) {
            "Replacement package file resolves outside its runtime overlay"
        }
        if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            require(normalized in previouslyOwned) {
                "Replacement package cannot overwrite a file not owned by the previous distribution"
            }
        }
    }

    private fun resolveOwnedFile(relativePath: String): File {
        val normalized = normalizeRelativePath(relativePath)
        val candidate = root.toPath().resolve(normalized).normalize()
        require(candidate.startsWith(root.toPath()) && candidate != root.toPath()) {
            "Owned runtime package file escapes its overlay"
        }
        var current = root
        root.toPath().relativize(candidate).forEach { segment ->
            current = File(current, segment.toString())
            require(!Files.isSymbolicLink(current.toPath())) {
                "Owned runtime package files cannot traverse symbolic links"
            }
        }
        val canonical = candidate.toFile().canonicalFile
        require(canonical.toPath() == candidate && canonical.toPath().startsWith(root.toPath())) {
            "Owned runtime package file resolves outside its overlay"
        }
        require(Files.isRegularFile(canonical.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "Owned runtime package file is missing or is not a regular file"
        }
        return canonical
    }

    private fun relativePathForExistingFile(file: File): String {
        val candidate = file.absoluteFile.toPath().normalize()
        require(candidate.startsWith(root.toPath()) && candidate != root.toPath()) {
            "Promoted package file escapes its runtime overlay"
        }
        var current = root
        root.toPath().relativize(candidate).forEach { segment ->
            current = File(current, segment.toString())
            require(!Files.isSymbolicLink(current.toPath())) {
                "Promoted package files cannot traverse symbolic links"
            }
        }
        val canonical = candidate.toFile().canonicalFile
        require(canonical.toPath() == candidate && canonical.toPath().startsWith(root.toPath())) {
            "Promoted package file resolves outside its runtime overlay"
        }
        require(Files.isRegularFile(canonical.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "Promoted package entry is not a regular file"
        }
        return root.toPath().relativize(canonical.toPath()).toString()
            .replace(File.separatorChar, '/')
    }

    private fun loadRecords(): List<InstalledDistribution> {
        if (!stateFile.exists()) return emptyList()
        require(!Files.isSymbolicLink(stateFile.toPath())) {
            "Runtime overlay registry cannot be a symbolic link"
        }
        val payload = JSONObject(stateFile.readText(Charsets.UTF_8))
        require(payload.optInt("schema_version") == SCHEMA_VERSION) {
            "Unsupported runtime overlay registry schema"
        }
        val rows = payload.optJSONArray("packages") ?: JSONArray()
        val records = mutableListOf<InstalledDistribution>()
        val names = mutableSetOf<String>()
        val claimedPaths = mutableSetOf<String>()
        for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            val name = normalizeName(row.getString("name"))
            val version = row.getString("version").also(::validateVersion)
            require(names.add(name)) {
                "Runtime overlay registry contains duplicate distribution names"
            }
            val filesArray = row.getJSONArray("files")
            val files = (0 until filesArray.length()).map { fileIndex ->
                normalizeRelativePath(filesArray.getString(fileIndex))
            }.distinct().sorted()
            require(files.isNotEmpty()) {
                "Runtime overlay registry contains an empty distribution manifest"
            }
            require(files.all(claimedPaths::add)) {
                "Runtime overlay registry contains overlapping file ownership"
            }
            records += InstalledDistribution(name, version, files)
        }
        return records
    }

    private fun writeRecords(records: List<InstalledDistribution>) {
        val parent = stateFile.parentFile
            ?: throw IllegalStateException("Runtime overlay registry has no parent")
        require(parent.isDirectory && !Files.isSymbolicLink(parent.toPath())) {
            "Runtime overlay registry directory is unavailable or unsafe"
        }
        val rows = JSONArray()
        records.sortedBy { it.name }.forEach { record ->
            val files = JSONArray()
            record.files.sorted().forEach(files::put)
            rows.put(
                JSONObject()
                    .put("name", record.name)
                    .put("version", record.version)
                    .put("files", files)
            )
        }
        val payload = JSONObject()
            .put("schema_version", SCHEMA_VERSION)
            .put("packages", rows)
        val temporary = File(parent, "$REGISTRY_FILE_NAME.tmp")
        require(!Files.isSymbolicLink(temporary.toPath())) {
            "Runtime overlay registry temporary file cannot be a symbolic link"
        }
        temporary.writeText(payload.toString(2), Charsets.UTF_8)
        try {
            Files.move(
                temporary.toPath(),
                stateFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                temporary.toPath(),
                stateFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (error: Exception) {
            temporary.delete()
            throw IllegalStateException("Cannot commit runtime overlay package inventory", error)
        }
    }

    private fun normalizeName(value: String): String {
        require(PACKAGE_NAME.matches(value)) { "Invalid Python distribution name" }
        return value.lowercase().replace(Regex("[-_.]+"), "-")
    }

    private fun validateVersion(value: String) {
        require(VERSION.matches(value)) { "Invalid Python distribution version" }
    }

    private fun normalizeRelativePath(raw: String): String {
        require(raw.isNotBlank() && '\\' !in raw && raw.none { it.code == 0 }) {
            "Runtime overlay registry contains an unsafe path"
        }
        val path = java.nio.file.Paths.get(raw)
        require(!path.isAbsolute && path.nameCount > 0 && path.normalize() == path) {
            "Runtime overlay registry contains an unsafe path"
        }
        require(path.none { it.toString().isEmpty() || it.toString() == "." || it.toString() == ".." }) {
            "Runtime overlay registry contains an unsafe path"
        }
        return path.toString().replace(File.separatorChar, '/')
    }

    private inline fun <T> withRegistryLock(block: () -> T): T = synchronized(LOCK) {
        val lockFile = File(stateFile.parentFile, "$REGISTRY_FILE_NAME.lock")
        require(!Files.isSymbolicLink(lockFile.toPath())) {
            "Runtime overlay registry lock cannot be a symbolic link"
        }
        FileChannel.open(
            lockFile.toPath(),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE
        ).use { channel ->
            channel.lock().use { block() }
        }
    }

    private companion object {
        const val SCHEMA_VERSION = 1
        const val UPGRADE_JOURNAL_SCHEMA = 2
        const val UNINSTALL_JOURNAL_SCHEMA = 1
        const val UPGRADE_TRANSACTION_PREFIX = ".droidpy-overlay-upgrade-"
        const val UNINSTALL_TRANSACTION_PREFIX = ".droidpy-overlay-uninstall-"
        const val REGISTRY_FILE_NAME = ".droidpy-runtime-overlay-packages.json"
        val PACKAGE_NAME = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
        val VERSION = Regex("[A-Za-z0-9][A-Za-z0-9.+!_-]{0,127}")
        val LOCK = Any()
    }
}
package org.droidpy.next.runtime

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.StandardCopyOption
import org.json.JSONArray
import org.json.JSONObject

/**
 * Durable ownership metadata for verified shared Python package copies.
 *
 * This registry does not install packages, decide wheel compatibility, alter sys.path, or delete
 * package files. Callers may register a copy only after compatibility has been proven and the
 * package has been installed into its own directory under the shared site-packages root.
 * Empty-owner records are retained until the caller confirms that the package directory was
 * successfully deleted.
 */
internal class SharedPythonPackageRegistry(sharedSitePackages: File) {
    data class SharedPackage(
        val name: String,
        val version: String,
        val directory: File,
        val compatibilityKey: String,
        val owners: Set<String>
    )

    data class ReleaseResult(
        val removedOwner: Boolean,
        val remainingOwners: Set<String>,
        val packageDirectory: File?,
        val safeToDelete: Boolean
    )

    private data class Record(
        val name: String,
        val version: String,
        val relativeDirectory: String,
        val compatibilityKey: String,
        val owners: Set<String>
    )

    private val root: File
    private val stateFile: File

    init {
        require(!Files.isSymbolicLink(sharedSitePackages.toPath())) {
            "Shared Python package directory cannot be a symbolic link"
        }
        require(sharedSitePackages.isDirectory || sharedSitePackages.mkdirs()) {
            "Shared Python package directory is unavailable"
        }
        root = sharedSitePackages.canonicalFile
        val parent = root.parentFile
            ?: throw IllegalArgumentException("Shared Python package directory has no parent")
        stateFile = File(parent, REGISTRY_FILE_NAME)
        require(!Files.isSymbolicLink(stateFile.toPath())) {
            "Shared Python package registry cannot be a symbolic link"
        }
    }

    fun find(
        packageName: String,
        version: String,
        compatibilityKey: String
    ): SharedPackage? = withRegistryLock {
        val name = normalizePackageName(packageName)
        validateVersion(version)
        validateCompatibilityKey(compatibilityKey)
        loadRecords().singleOrNull {
            it.name == name && it.version == version &&
                it.compatibilityKey == compatibilityKey && it.owners.isNotEmpty()
        }?.toPublicPackage()
    }

    /** Returns every environment that currently owns at least one shared package. */
    fun ownerEnvironmentIds(): Set<String> = withRegistryLock {
        loadRecords()
            .flatMapTo(sortedSetOf()) { it.owners }
    }

    /**
     * Lists file paths claimed by other shared distributions, including unowned directories
     * awaiting cleanup. Every previous version of a package being replaced is excluded because
     * the replacement will update the requesting compatible runtime owners atomically.
     */
    fun existingInstalledPaths(
        excludingEnvironmentId: String,
        replacingPackageNames: Set<String>
    ): Set<String> = withRegistryLock {
        validateEnvironmentId(excludingEnvironmentId)
        val replacingNames = replacingPackageNames.map(::normalizePackageName).toSet()
        loadRecords()
            .filterNot { record -> record.name in replacingNames }
            .flatMap { record ->
                val directory = record.toPublicPackage().directory
                require(!Files.isSymbolicLink(directory.toPath()) && directory.isDirectory) {
                    "Registered shared package directory is missing or unsafe"
                }
                val rootPath = directory.canonicalFile.toPath()
                directory.walkTopDown()
                    .onEnter { child ->
                        require(!Files.isSymbolicLink(child.toPath())) {
                            "Shared package inventory cannot traverse symbolic links"
                        }
                        val canonical = child.canonicalFile.toPath()
                        require(canonical.startsWith(rootPath)) {
                            "Shared package inventory escaped its registered directory"
                        }
                        true
                    }
                    .filter { it.isFile }
                    .map { file ->
                        require(!Files.isSymbolicLink(file.toPath())) {
                            "Shared package inventory cannot include symbolic links"
                        }
                        rootPath.relativize(file.canonicalFile.toPath()).toString()
                            .replace(File.separatorChar, '/')
                    }
                    .toList()
            }
            .toSet()
    }

    fun packagesFor(environmentId: String): List<SharedPackage> = withRegistryLock {
        validateEnvironmentId(environmentId)
        loadRecords()
            .filter { environmentId in it.owners }
            .map { it.toPublicPackage() }
            .sortedWith(compareBy<SharedPackage> { it.name }.thenBy { it.version })
    }

    /** Returns only verified shared package directories owned by the selected environment. */
    fun runtimeImportPathsFor(environmentId: String): List<File> =
        packagesFor(environmentId)
            .map { it.directory }
            .distinctBy { it.canonicalPath }

    /**
     * Adds an environment as an owner of an already-installed, compatibility-verified copy.
     * The same package/version may have multiple copies when compatibility keys differ.
     */
    fun register(
        packageName: String,
        version: String,
        packageDirectory: File,
        environmentId: String,
        compatibilityKey: String
    ): SharedPackage = withRegistryLock {
        val name = normalizePackageName(packageName)
        validateVersion(version)
        validateEnvironmentId(environmentId)
        validateCompatibilityKey(compatibilityKey)
        val directory = validatePackageDirectory(packageDirectory, mustExist = true)
        val relative = root.toPath().relativize(directory.toPath()).toString()
        require(relative.isNotBlank()) {
            "A shared package must use its own directory below shared site-packages"
        }

        val records = loadRecords().toMutableList()
        val index = records.indexOfFirst {
            it.name == name && it.version == version &&
                it.compatibilityKey == compatibilityKey
        }
        val next = if (index >= 0) {
            val existing = records[index]
            require(existing.relativeDirectory == relative) {
                "A shared package identity cannot point to multiple directories"
            }
            existing.copy(owners = existing.owners + environmentId).also {
                records[index] = it
            }
        } else {
            Record(name, version, relative, compatibilityKey, setOf(environmentId))
                .also(records::add)
        }
        writeRecords(records)
        next.toPublicPackage()
    }

    data class OwnerReplacementResult(
        val installedPackage: SharedPackage,
        val releasedPackages: List<ReleaseResult>
    )

    /**
     * Atomically changes one environment's selected version of a distribution.
     * The new copy must already be installed before calling this method. Old versions are
     * released in the same registry write, so import-path discovery cannot expose both versions.
     * The caller may delete released directories only when their ReleaseResult.safeToDelete is true.
     */
    fun replaceOwnerPackage(
        packageName: String,
        version: String,
        packageDirectory: File,
        environmentId: String,
        compatibilityKey: String
    ): OwnerReplacementResult = replaceOwnerPackages(
        packageName = packageName,
        version = version,
        packageDirectory = packageDirectory,
        environmentIds = setOf(environmentId),
        compatibilityKey = compatibilityKey
    )

    /**
     * Atomically selects one compatible package version for every supplied runtime owner.
     * Previous versions lose all selected owners in the same registry write; owners outside the
     * supplied set keep their existing version and directory.
     */
    fun replaceOwnerPackages(
        packageName: String,
        version: String,
        packageDirectory: File,
        environmentIds: Set<String>,
        compatibilityKey: String
    ): OwnerReplacementResult = withRegistryLock {
        val name = normalizePackageName(packageName)
        validateVersion(version)
        val targetOwners = environmentIds.map(::validateEnvironmentId).toSortedSet()
        require(targetOwners.isNotEmpty()) { "At least one Python runtime owner is required" }
        validateCompatibilityKey(compatibilityKey)
        val directory = validatePackageDirectory(packageDirectory, mustExist = true)
        val relative = root.toPath().relativize(directory.toPath()).toString()

        val records = loadRecords().toMutableList()
        val targetIndex = records.indexOfFirst {
            it.name == name && it.version == version && it.compatibilityKey == compatibilityKey
        }
        val installed = if (targetIndex >= 0) {
            val existing = records[targetIndex]
            require(existing.relativeDirectory == relative) {
                "A shared package identity cannot point to multiple directories"
            }
            existing.copy(owners = existing.owners + targetOwners).also {
                records[targetIndex] = it
            }
        } else {
            Record(name, version, relative, compatibilityKey, targetOwners).also(records::add)
        }
        val installedIndex = if (targetIndex >= 0) targetIndex else records.lastIndex

        val released = mutableListOf<ReleaseResult>()
        records.indices.forEach { index ->
            val record = records[index]
            if (index != installedIndex && record.name == name) {
                val removedOwners = record.owners intersect targetOwners
                if (removedOwners.isNotEmpty()) {
                    val updatedOwners = record.owners - targetOwners
                    records[index] = record.copy(owners = updatedOwners)
                    released += ReleaseResult(
                        removedOwner = true,
                        remainingOwners = updatedOwners,
                        packageDirectory = record.toPublicPackage().directory,
                        safeToDelete = updatedOwners.isEmpty()
                    )
                }
            }
        }
        writeRecords(records)
        OwnerReplacementResult(installed.toPublicPackage(), released)
    }

    /**
     * Releases one environment's reference. The caller may delete the directory only when
     * safeToDelete is true; the registry deliberately does not perform filesystem deletion.
     */
    fun release(
        packageName: String,
        version: String,
        environmentId: String,
        compatibilityKey: String
    ): ReleaseResult = withRegistryLock {
        val name = normalizePackageName(packageName)
        validateVersion(version)
        validateEnvironmentId(environmentId)
        validateCompatibilityKey(compatibilityKey)
        val records = loadRecords().toMutableList()
        val index = records.indexOfFirst {
            it.name == name && it.version == version &&
                it.compatibilityKey == compatibilityKey
        }
        if (index < 0 || environmentId !in records[index].owners) {
            return@withRegistryLock ReleaseResult(
                removedOwner = false,
                remainingOwners = records.getOrNull(index)?.owners.orEmpty(),
                packageDirectory = records.getOrNull(index)?.toPublicPackage()?.directory,
                safeToDelete = false
            )
        }

        val updated = records[index].copy(owners = records[index].owners - environmentId)
        records[index] = updated
        writeRecords(records)
        ReleaseResult(
            removedOwner = true,
            remainingOwners = updated.owners,
            packageDirectory = updated.toPublicPackage().directory,
            safeToDelete = updated.owners.isEmpty()
        )
    }

    /**
     * Removes metadata only after the last-owner directory has actually been deleted.
     * This makes a failed filesystem deletion recoverable instead of losing its ownership row.
     */
    fun forgetDeletedPackage(
        packageName: String,
        version: String,
        compatibilityKey: String
    ): Boolean = withRegistryLock {
        val name = normalizePackageName(packageName)
        validateVersion(version)
        validateCompatibilityKey(compatibilityKey)
        val records = loadRecords().toMutableList()
        val index = records.indexOfFirst {
            it.name == name && it.version == version &&
                it.compatibilityKey == compatibilityKey
        }
        if (index < 0) return@withRegistryLock false

        val record = records[index]
        require(record.owners.isEmpty()) {
            "A shared package still has owners and cannot be forgotten"
        }
        val directory = resolveRecordedDirectory(record.relativeDirectory)
        require(!Files.exists(directory.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            "Shared package directory must be deleted before its registry record is removed"
        }
        records.removeAt(index)
        writeRecords(records)
        true
    }

    /** Serializes registry reads and writes in this process and across app processes. */
    private inline fun <T> withRegistryLock(block: () -> T): T = synchronized(LOCK) {
        val lockFile = File(stateFile.parentFile, "$REGISTRY_FILE_NAME.lock")
        require(!Files.isSymbolicLink(lockFile.toPath())) {
            "Shared Python package registry lock cannot be a symbolic link"
        }
        FileChannel.open(
            lockFile.toPath(),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE
        ).use { channel ->
            channel.lock().use { block() }
        }
    }

    private fun validatePackageDirectory(directory: File, mustExist: Boolean): File {
        val candidate = directory.absoluteFile
        require(!Files.isSymbolicLink(candidate.toPath())) {
            "Shared package directory cannot be a symbolic link"
        }
        if (mustExist) {
            require(candidate.isDirectory) { "Shared package installation directory is missing" }
        }
        val canonical = candidate.canonicalFile
        require(canonical != root && canonical.toPath().startsWith(root.toPath())) {
            "Shared package directory must remain below shared site-packages"
        }
        var current = root
        val relative = root.toPath().relativize(canonical.toPath())
        for (segment in relative) {
            current = File(current, segment.toString())
            require(!Files.isSymbolicLink(current.toPath())) {
                "Shared package directory cannot traverse symbolic links"
            }
        }
        return canonical
    }

    private fun resolveRecordedDirectory(relativePath: String): File {
        val relative = java.nio.file.Paths.get(relativePath)
        require(!relative.isAbsolute && relative.none { it.toString() == ".." }) {
            "Shared package registry contains an unsafe relative path"
        }
        val candidate = File(root, relativePath)
        val canonical = candidate.canonicalFile
        require(canonical != root && canonical.toPath().startsWith(root.toPath())) {
            "Shared package registry path escapes shared site-packages"
        }
        var current = root
        for (segment in relative) {
            current = File(current, segment.toString())
            require(!Files.isSymbolicLink(current.toPath())) {
                "Shared package registry path traverses a symbolic link"
            }
        }
        return canonical
    }

    private fun loadRecords(): List<Record> {
        if (!stateFile.exists()) return emptyList()
        require(!Files.isSymbolicLink(stateFile.toPath())) {
            "Shared Python package registry cannot be a symbolic link"
        }
        val rootObject = JSONObject(stateFile.readText(Charsets.UTF_8))
        require(rootObject.optInt("schema_version") == SCHEMA_VERSION) {
            "Unsupported shared Python package registry schema"
        }
        val rows = rootObject.optJSONArray("packages") ?: JSONArray()
        val records = mutableListOf<Record>()
        val identities = mutableSetOf<String>()
        for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            val name = normalizePackageName(row.getString("name"))
            val version = row.getString("version").also(::validateVersion)
            val relative = row.getString("directory")
            val compatibilityKey = row.getString("compatibility_key")
                .also(::validateCompatibilityKey)
            resolveRecordedDirectory(relative)
            val ownersArray = row.optJSONArray("owners") ?: JSONArray()
            val owners = buildSet {
                for (ownerIndex in 0 until ownersArray.length()) {
                    add(validateEnvironmentId(ownersArray.getString(ownerIndex)))
                }
            }
            val identity = listOf(name, version, compatibilityKey).joinToString("|")
            require(identities.add(identity)) {
                "Shared Python package registry contains a duplicate package identity"
            }
            records += Record(name, version, relative, compatibilityKey, owners)
        }
        return records
    }

    private fun writeRecords(records: List<Record>) {
        val parent = stateFile.parentFile
            ?: throw IllegalStateException("Shared Python package registry has no parent")
        require(!Files.isSymbolicLink(parent.toPath()) && parent.isDirectory) {
            "Shared Python package registry directory is unavailable or unsafe"
        }
        require(!Files.isSymbolicLink(stateFile.toPath())) {
            "Shared Python package registry cannot be a symbolic link"
        }
        val rows = JSONArray()
        records.sortedWith(
            compareBy<Record> { it.name }
                .thenBy { it.version }
                .thenBy { it.compatibilityKey }
        ).forEach { record ->
            val owners = JSONArray()
            record.owners.sorted().forEach(owners::put)
            rows.put(
                JSONObject()
                    .put("name", record.name)
                    .put("version", record.version)
                    .put("directory", record.relativeDirectory)
                    .put("compatibility_key", record.compatibilityKey)
                    .put("owners", owners)
            )
        }
        val payload = JSONObject()
            .put("schema_version", SCHEMA_VERSION)
            .put("packages", rows)
        val temporary = File(parent, "$REGISTRY_FILE_NAME.tmp")
        require(!Files.isSymbolicLink(temporary.toPath())) {
            "Shared Python package registry temporary file cannot be a symbolic link"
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
            throw IllegalStateException("Cannot commit shared Python package ownership registry", error)
        }
    }

    private fun Record.toPublicPackage(): SharedPackage = SharedPackage(
        name = name,
        version = version,
        directory = resolveRecordedDirectory(relativeDirectory),
        compatibilityKey = compatibilityKey,
        owners = owners
    )

    private fun normalizePackageName(value: String): String {
        require(PACKAGE_NAME.matches(value)) { "Invalid Python package name" }
        return value.lowercase().replace(Regex("[-_.]+"), "-")
    }

    private fun validateVersion(value: String) {
        require(VERSION.matches(value)) { "Invalid Python package version" }
    }

    private fun validateEnvironmentId(value: String): String {
        require(ENVIRONMENT_ID.matches(value)) { "Invalid Python environment identifier" }
        return value
    }

    private fun validateCompatibilityKey(value: String) {
        require(SHA256.matches(value)) {
            "Shared package compatibility key must be a SHA-256 digest"
        }
    }

    private companion object {
        const val SCHEMA_VERSION = 1
        const val REGISTRY_FILE_NAME = ".droidpy-shared-packages.json"
        val PACKAGE_NAME = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
        val VERSION = Regex("[A-Za-z0-9][A-Za-z0-9.+!_-]{0,127}")
        val ENVIRONMENT_ID = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,191}")
        val SHA256 = Regex("[a-fA-F0-9]{64}")
        val LOCK = Any()
    }
}

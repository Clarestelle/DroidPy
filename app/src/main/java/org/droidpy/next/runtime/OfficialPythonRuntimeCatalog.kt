package org.droidpy.next.runtime

/**
 * Pinned official Android CPython releases mirrored from Frostwork's toolchain locks.
 *
 * This catalog is metadata only: it does not download, extract, launch, or certify a
 * runtime. SOABI must still be probed from the exact interpreter after installation.
 */
object OfficialPythonRuntimeCatalog {
    enum class Channel {
        PRIMARY,
        SECONDARY
    }

    /**
     * Frostwork's native-wheel build target is intentionally distinct from the
     * official CPython runtime's Android minimum API (24).
     */
    data class BuildTarget(
        val minimumWheelApi: Int,
        val wheelPlatformTag: String,
        val rustTarget: String,
        val ndkRevision: String
    )

    data class Release(
        val version: String,
        val archiveFileName: String,
        val downloadUrl: String,
        val sha256: String,
        val libpython: String,
        val channel: Channel
    )

    private val buildTarget = BuildTarget(
        minimumWheelApi = 29,
        wheelPlatformTag = "android_29_arm64_v8a",
        rustTarget = "aarch64-linux-android",
        ndkRevision = "30.0.16248370"
    )

    private val releases = listOf(
        Release(
            version = "3.14.11",
            archiveFileName = "python-3.14.11-aarch64-linux-android.tar.gz",
            downloadUrl = "https://www.python.org/ftp/python/3.14.11/python-3.14.11-aarch64-linux-android.tar.gz",
            sha256 = "7d4ee7897a964d7045a4f0938d19491583a5e747165d69ad25dfa038189e8ab4",
            libpython = "libpython3.14.so",
            channel = Channel.PRIMARY
        ),
        Release(
            version = "3.15.3",
            archiveFileName = "python-3.15.3-aarch64-linux-android.tar.gz",
            downloadUrl = "https://www.python.org/ftp/python/3.15.3/python-3.15.3-aarch64-linux-android.tar.gz",
            sha256 = "d15c5fd798d5e159754a75ac7a20af3915a6204f2afa49fbc82b49eb367dbdeb",
            libpython = "libpython3.15.so",
            channel = Channel.SECONDARY
        )
    )


    /**
     * Older Android ARM64 runtimes retained from Frostwork's pinned source-build matrix.
     * These are source inputs, not downloadable Android runtime archives; they become
     * installable only after Frostwork builds and verifies their runtime packages.
     */
    data class SourceBuildTarget(
        val version: String,
        val sourceArchive: String,
        val sourceUrl: String,
        val sourceSha256: String,
        val builder: String,
        val upstreamBuildReference: String,
        val lifecycle: String
    )

    private val sourceBuildTargets = listOf(
        SourceBuildTarget(
            version = "3.10.22",
            sourceArchive = "Python-3.10.22.tgz",
            sourceUrl = "https://www.python.org/ftp/python/3.10.22/Python-3.10.22.tgz",
            sourceSha256 = "9448b34d16f8e3db0964ac3ed9fb283197747543c2c021f283ffd2c8b7287357",
            builder = "frostwork-legacy-ndk-cross-build",
            upstreamBuildReference = "Chaquopy target/python/build.sh legacy path (reference only)",
            lifecycle = "end-of-life"
        ),
        SourceBuildTarget(
            version = "3.11.18",
            sourceArchive = "Python-3.11.18.tgz",
            sourceUrl = "https://www.python.org/ftp/python/3.11.18/Python-3.11.18.tgz",
            sourceSha256 = "5f62711b12470fd435f83f1451c1b1ef4a179aebc715c716874b0967567d814e",
            builder = "frostwork-legacy-ndk-cross-build",
            upstreamBuildReference = "Chaquopy target/python/build.sh legacy path (reference only)",
            lifecycle = "security-only"
        ),
        SourceBuildTarget(
            version = "3.12.16",
            sourceArchive = "Python-3.12.16.tgz",
            sourceUrl = "https://www.python.org/ftp/python/3.12.16/Python-3.12.16.tgz",
            sourceSha256 = "710c3e75dac8b2f258d9cd0f76e5c4c2e9175fac9e249c98901552f7cf33b7dd",
            builder = "frostwork-legacy-ndk-cross-build",
            upstreamBuildReference = "Chaquopy target/python/build.sh legacy path (reference only)",
            lifecycle = "security-only"
        ),
        SourceBuildTarget(
            version = "3.13.18",
            sourceArchive = "Python-3.13.18.tgz",
            sourceUrl = "https://www.python.org/ftp/python/3.13.18/Python-3.13.18.tgz",
            sourceSha256 = "99dbc847fb6a3fb26358370fb4c591215864116ebb584f2b89ab0b74c51dfa2a",
            builder = "cpython-official-android-build-script",
            upstreamBuildReference = "CPython Android/android.py",
            lifecycle = "security-only"
        )
    )

    /** Older source-pinned versions; not yet installable Android runtime archives. */
    fun sourceBuildTargets(): List<SourceBuildTarget> = sourceBuildTargets.toList()

    /** Ordered with the default runtime first. */
    fun available(): List<Release> = releases.toList()

    fun primary(): Release = releases.single { it.channel == Channel.PRIMARY }

    fun find(version: String): Release? = releases.singleOrNull { it.version == version }

    fun buildTarget(): BuildTarget = buildTarget.copy()
}

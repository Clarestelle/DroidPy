package org.droidpy.next

import java.io.File

/**
 * Keeps Rust/cc-rs native builds on DroidPy's supported Android ABI.
 *
 * The Rust target stays generic (aarch64-linux-android), while compiler
 * wrappers force the minimum supported Android API on every Clang invocation.
 * Keep API 29 aligned with app/build.gradle.kts minSdk.
 */
internal object AndroidRustToolchain {
    const val TARGET = "aarch64-linux-android"
    const val ANDROID_MIN_API = 29

    private const val CARGO_TARGET = "AARCH64_LINUX_ANDROID"
    private const val CFLAGS_VALUE = "-O2 -fPIC"
    private const val RUSTFLAGS_VALUE = "-C link-arg=-Wl,-z,max-page-size=16384"

    fun configure(
        env: MutableMap<String, String>,
        wrapperDir: File,
        clang: File,
        clangxx: File?,
        ar: File?,
        ranlib: File?,
        api: Int = ANDROID_MIN_API
    ): File {
        require(api >= 21) { "Android API must be >= 21" }
        require(clang.isFile) { "Android Clang compiler is missing: ${clang.absolutePath}" }
        if (clangxx != null) {
            require(clangxx.isFile) { "Android Clang++ compiler is missing: ${clangxx.absolutePath}" }
        }
        if (!wrapperDir.isDirectory && !wrapperDir.mkdirs()) {
            throw IllegalStateException("Cannot create DroidPy compiler wrapper directory")
        }

        val cc = writeCompilerWrapper(wrapperDir, "droidpy-android-clang", clang, api)
        val cxx = clangxx?.let {
            writeCompilerWrapper(wrapperDir, "droidpy-android-clang++", it, api)
        }

        env["CC"] = cc.absolutePath
        env["LDSHARED"] = "${cc.absolutePath} -shared"
        env["CFLAGS"] = CFLAGS_VALUE
        env["CARGO_TARGET_${CARGO_TARGET}_LINKER"] = cc.absolutePath
        env["CARGO_TARGET_${CARGO_TARGET}_RUSTFLAGS"] = RUSTFLAGS_VALUE
        env["FROSTWORK_ANDROID_API"] = api.toString()
        env["FROSTWORK_ANDROID_RUST_TARGET"] = TARGET

        if (cxx != null) {
            env["CXX"] = cxx.absolutePath
            env["CXXFLAGS"] = CFLAGS_VALUE
        }
        if (ar != null) env["AR"] = ar.absolutePath
        if (ranlib != null) env["RANLIB"] = ranlib.absolutePath

        // cc-rs recognizes both the literal target and underscore-normalized
        // target keys. Populate both to prevent fallback to a host compiler.
        for (suffix in listOf(TARGET, TARGET.replace("-", "_"))) {
            env["CC_$suffix"] = cc.absolutePath
            env["CFLAGS_$suffix"] = CFLAGS_VALUE
            if (cxx != null) {
                env["CXX_$suffix"] = cxx.absolutePath
                env["CXXFLAGS_$suffix"] = CFLAGS_VALUE
            }
            if (ar != null) env["AR_$suffix"] = ar.absolutePath
            if (ranlib != null) env["RANLIB_$suffix"] = ranlib.absolutePath
        }

        // Host include/library search paths must not leak into Android builds.
        listOf("CPATH", "C_INCLUDE_PATH", "CPLUS_INCLUDE_PATH", "LIBRARY_PATH")
            .forEach(env::remove)
        return cc
    }

    private fun writeCompilerWrapper(
        wrapperDir: File,
        name: String,
        compiler: File,
        api: Int
    ): File {
        val wrapper = File(wrapperDir, name)
        val quotedCompiler = compiler.absolutePath.replace("'", "'\\''")
        val script = "#!/system/bin/sh\n" +
            "exec '$quotedCompiler' --target=${TARGET}$api \"\$@\"\n"
        if (!wrapper.isFile || wrapper.readText(Charsets.UTF_8) != script) {
            wrapper.writeText(script, Charsets.UTF_8)
        }
        if (!wrapper.setExecutable(true, false)) {
            throw IllegalStateException("Cannot make Android compiler wrapper executable: ${wrapper.name}")
        }
        wrapper.setReadable(true, false)
        return wrapper
    }
}

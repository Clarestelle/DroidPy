package org.droidpy.next

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidRustToolchainTest {
    @Test
    fun configuresApiQualifiedCompilerForCargoAndBothCcRsTargetSpellings() {
        val root = Files.createTempDirectory("droidpy-rust-toolchain").toFile()
        try {
            val clang = File(root, "usr/bin/clang").apply { parentFile.mkdirs(); writeText("#!/system/bin/sh\n") }
            val clangxx = File(root, "usr/bin/clang++").apply { writeText("#!/system/bin/sh\n") }
            val ar = File(root, "usr/bin/llvm-ar").apply { writeText("#!/system/bin/sh\n") }
            val ranlib = File(root, "usr/bin/llvm-ranlib").apply { writeText("#!/system/bin/sh\n") }
            val wrappers = File(root, "home/.droidpy_bin")
            val env = mutableMapOf(
                "CPATH" to "/host/include",
                "C_INCLUDE_PATH" to "/host/c",
                "CPLUS_INCLUDE_PATH" to "/host/cxx",
                "LIBRARY_PATH" to "/host/lib",
                "KEEP" to "preserved"
            )

            val cc = AndroidRustToolchain.configure(env, wrappers, clang, clangxx, ar, ranlib)

            val cxx = File(wrappers, "droidpy-android-clang++")
            val expectedTarget = "--target=aarch64-linux-android29"
            assertTrue(cc.readText().contains(expectedTarget))
            assertTrue(cxx.readText().contains(expectedTarget))
            assertTrue(cc.canExecute())
            assertTrue(cxx.canExecute())
            assertEquals(cc.absolutePath, env["CC"])
            assertEquals(cc.absolutePath, env["CC_aarch64-linux-android"])
            assertEquals(cc.absolutePath, env["CC_aarch64_linux_android"])
            assertEquals(cxx.absolutePath, env["CXX_aarch64-linux-android"])
            assertEquals(cxx.absolutePath, env["CXX_aarch64_linux_android"])
            assertEquals(ar.absolutePath, env["AR_aarch64_linux_android"])
            assertEquals(ranlib.absolutePath, env["RANLIB_aarch64-linux-android"])
            assertEquals(cc.absolutePath, env["CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER"])
            assertEquals("29", env["FROSTWORK_ANDROID_API"])
            assertEquals("aarch64-linux-android", env["FROSTWORK_ANDROID_RUST_TARGET"])
            assertEquals("-O2 -fPIC", env["CFLAGS_aarch64-linux-android"])
            assertFalse(env.containsKey("CPATH"))
            assertFalse(env.containsKey("C_INCLUDE_PATH"))
            assertFalse(env.containsKey("CPLUS_INCLUDE_PATH"))
            assertFalse(env.containsKey("LIBRARY_PATH"))
            assertEquals("preserved", env["KEEP"])
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun quotesCompilerPathsWithSpacesAndRejectsInvalidApi() {
        val root = Files.createTempDirectory("droidpy-rust-toolchain-space").toFile()
        try {
            val clang = File(root, "prefix with spaces/bin/clang").apply {
                parentFile.mkdirs()
                writeText("#!/system/bin/sh\n")
            }
            val cc = AndroidRustToolchain.configure(
                mutableMapOf(), File(root, "wrappers"), clang, null, null, null
            )
            assertTrue(cc.readText().contains("' ${clang.absolutePath}'".replace("' ", "'")))
            assertTrue(cc.readText().contains("--target=aarch64-linux-android29"))
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                AndroidRustToolchain.configure(
                    mutableMapOf(), File(root, "bad"), clang, null, null, null, api = 20
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }
}

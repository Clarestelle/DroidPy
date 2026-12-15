package org.droidpy.next.runtime

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OfficialPythonRuntimeInstrumentedTest {
    @Test
    fun initializesOfficialPythonImportsStdlibAndExecutesAcrossThreads() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        val stagedPrefixPath = requireNotNull(arguments.getString("droidpy.cpython.source")) {
            "CI must provide the staged official CPython prefix"
        }
        val stagedPrefix = File(stagedPrefixPath)
        require(stagedPrefix.isDirectory) { "Staged CPython prefix is missing: $stagedPrefixPath" }

        val targetContext = instrumentation.targetContext
        val privatePrefix = File(targetContext.filesDir, "cpython-runtimes/3.14.11/prefix")
        privatePrefix.deleteRecursively()
        stagedPrefix.copyRecursively(privatePrefix, overwrite = true)
        check(privatePrefix.isDirectory) { "Could not stage CPython into app-private storage" }

        val runtime = OfficialPythonRuntimeJni(targetContext.filesDir)
        val initialized = runtime.initializeVerifiedRuntime(privatePrefix, "3.14")
        assertTrue(initialized.pythonVersion.startsWith("3.14.11"))

        val resultFile = File(targetContext.filesDir, "cpython-smoke-result.txt")
        val bootstrap = """
            import asyncio
            import json
            import pathlib
            import ssl
            import sqlite3
            import sys
            assert sys.version_info[:3] == (3, 14, 11), sys.version
            payload = {"version": sys.version, "ssl": ssl.OPENSSL_VERSION, "sqlite": sqlite3.sqlite_version}
            pathlib.Path(${pythonString(resultFile.absolutePath)}).write_text(json.dumps(payload), encoding="utf-8")
        """.trimIndent()
        assertEquals("Python stdlib smoke execution failed", 0, runtime.executeSimpleString(bootstrap))
        assertTrue("Python did not write its execution result", resultFile.isFile)
        val result = resultFile.readText()
        assertTrue(result.contains("\"version\": \"3.14.11"))
        assertTrue(
            "Android CPython must load its OpenSSL-backed ssl module",
            result.contains("\"ssl\": \"OpenSSL ")
        )

        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (0 until 4).map { index ->
                pool.submit<Int> {
                    val marker = File(targetContext.filesDir, "cpython-thread-$index.txt")
                    val source = "from pathlib import Path; Path(${pythonString(marker.absolutePath)}).write_text('thread-$index', encoding='utf-8')"
                    runtime.executeSimpleString(source)
                }
            }
            futures.forEach { assertEquals("Concurrent Python execution failed", 0, it.get(30, TimeUnit.SECONDS)) }
            (0 until 4).forEach { index ->
                val marker = File(targetContext.filesDir, "cpython-thread-$index.txt")
                assertEquals("thread-$index", marker.readText())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun embeddedSessionStreamsTerminalOutputAndAcceptsInput() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val stagedPrefixPath = requireNotNull(InstrumentationRegistry.getArguments().getString("droidpy.cpython.source"))
        val targetContext = instrumentation.targetContext
        val privatePrefix = File(targetContext.filesDir, "cpython-runtimes/3.14.11/prefix")
        privatePrefix.deleteRecursively()
        File(stagedPrefixPath).copyRecursively(privatePrefix, overwrite = true)

        val runtime = OfficialPythonRuntimeJni(targetContext.filesDir)
        val session = OfficialPythonRuntimeSession(
            initializeRuntime = { runtime.initializeVerifiedRuntime(privatePrefix, "3.14").pythonVersion },
            executeCode = { source -> runtime.executeSimpleString(source) },
            interruptRuntime = { runtime.requestInterrupt() },
            setPausedRuntime = { paused -> runtime.setExecutionPaused(paused) }
        )
        val script = File(targetContext.filesDir, "cpython-session-smoke.py")
        script.writeText(
            "print('session-ready', flush=True)\n" +
                "name = input('Name: ')\n" +
                "print('session-echo=' + name, flush=True)\n"
        )
        val output = StringBuffer()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Int> {
                session.execute(
                    script = script,
                    workingDirectory = targetContext.filesDir,
                    onOutput = { chunk -> synchronized(output) { output.append(chunk) } }
                )
            }
            val inputDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (!session.isInputReady && !result.isDone && System.nanoTime() < inputDeadline) {
                Thread.sleep(25)
            }
            assertTrue("Embedded CPython did not open the terminal input channel", session.isInputReady)
            session.writeInput("from-terminal\n")
            assertEquals("Embedded CPython session failed", 0, result.get(30, TimeUnit.SECONDS))
            val captured = synchronized(output) { output.toString() }
            assertTrue(captured.contains("session-ready"))
            assertTrue(captured.contains("Name: "))
            assertTrue(captured.contains("session-echo=from-terminal"))
        } finally {
            session.close()
            executor.shutdownNow()
            script.delete()
        }
    }

    @Test
    fun embeddedSessionExecutesStdlibModuleWithPythonMArguments() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val stagedPrefixPath = requireNotNull(InstrumentationRegistry.getArguments().getString("droidpy.cpython.source"))
        val targetContext = instrumentation.targetContext
        val privatePrefix = File(targetContext.filesDir, "cpython-runtimes/3.14.11/prefix")
        privatePrefix.deleteRecursively()
        File(stagedPrefixPath).copyRecursively(privatePrefix, overwrite = true)

        val runtime = OfficialPythonRuntimeJni(targetContext.filesDir)
        val session = OfficialPythonRuntimeSession(
            initializeRuntime = { runtime.initializeVerifiedRuntime(privatePrefix, "3.14").pythonVersion },
            executeCode = { source -> runtime.executeSimpleString(source) },
            interruptRuntime = { runtime.requestInterrupt() },
            setPausedRuntime = { paused -> runtime.setExecutionPaused(paused) }
        )
        val input = File(targetContext.filesDir, "cpython-json-module-input.json")
        input.writeText("{\"module\": \"official\", \"ready\": true}")
        val output = StringBuffer()
        try {
            val exitCode = session.executeModule(
                module = "json.tool",
                arguments = listOf(input.absolutePath),
                workingDirectory = targetContext.filesDir,
                onOutput = { chunk -> synchronized(output) { output.append(chunk) } }
            )
            assertEquals("python -m json.tool failed in embedded CPython", 0, exitCode)
            val captured = synchronized(output) { output.toString() }
            assertTrue(captured.contains("\"module\": \"official\""))
            assertTrue(captured.contains("\"ready\": true"))
        } finally {
            session.close()
            input.delete()
        }
    }

    
    @Test
    fun embeddedSessionCanPauseResumeAndStopWhilePausedAtSafeLineBoundaries() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val stagedPrefixPath = requireNotNull(InstrumentationRegistry.getArguments().getString("droidpy.cpython.source"))
        val targetContext = instrumentation.targetContext
        val privatePrefix = File(targetContext.filesDir, "cpython-runtimes/3.14.11/prefix")
        privatePrefix.deleteRecursively()
        File(stagedPrefixPath).copyRecursively(privatePrefix, overwrite = true)

        val runtime = OfficialPythonRuntimeJni(targetContext.filesDir)
        val session = OfficialPythonRuntimeSession(
            initializeRuntime = { runtime.initializeVerifiedRuntime(privatePrefix, "3.14").pythonVersion },
            executeCode = { source -> runtime.executeSimpleString(source) },
            interruptRuntime = { runtime.requestInterrupt() },
            setPausedRuntime = { paused -> runtime.setExecutionPaused(paused) }
        )
        val counterFile = File(targetContext.filesDir, "cpython-pause-counter.txt")
        val script = File(targetContext.filesDir, "cpython-pause-smoke.py")
        script.writeText(
            "import pathlib, time\n" +
                "counter_path = pathlib.Path(${pythonString(counterFile.absolutePath)})\n" +
                "temporary_path = counter_path.with_suffix('.tmp')\n" +
                "counter = 0\n" +
                "while True:\n" +
                "    counter += 1\n" +
                "    temporary_path.write_text(str(counter), encoding='utf-8')\n" +
                "    temporary_path.replace(counter_path)\n" +
                "    time.sleep(0.02)\n"
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Int> {
                session.execute(script, targetContext.filesDir, onOutput = {})
            }
            val startDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while ((!session.isInputReady || !counterFile.isFile) &&
                !result.isDone && System.nanoTime() < startDeadline) {
                Thread.sleep(20)
            }
            assertTrue("CPython pause test script did not start", session.isInputReady && counterFile.isFile)
            assertTrue("CPython rejected pause request", session.setPaused(true))

            var stableReads = 0
            var previous = counterFile.readText()
            val pauseDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (stableReads < 3 && System.nanoTime() < pauseDeadline) {
                Thread.sleep(120)
                val current = counterFile.readText()
                if (current == previous) stableReads++ else stableReads = 0
                previous = current
            }
            assertTrue("Python loop did not reach a paused line boundary", stableReads >= 3)
            val pausedValue = counterFile.readText()
            Thread.sleep(300)
            assertEquals("Python continued running while paused", pausedValue, counterFile.readText())

            assertTrue("CPython rejected resume request", session.setPaused(false))
            val resumeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var resumedValue = pausedValue.toLong()
            while (resumedValue <= pausedValue.toLong() && System.nanoTime() < resumeDeadline) {
                resumedValue = counterFile.readText().toLongOrNull() ?: pausedValue.toLong()
                if (resumedValue <= pausedValue.toLong()) Thread.sleep(40)
            }
            assertTrue("Python loop did not continue after resume", resumedValue > pausedValue.toLong())

            assertTrue("CPython rejected second pause request", session.setPaused(true))
            var stopPauseStableReads = 0
            var stopPausePrevious = counterFile.readText()
            val stopPauseDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (stopPauseStableReads < 3 && System.nanoTime() < stopPauseDeadline) {
                Thread.sleep(120)
                val current = counterFile.readText()
                if (current == stopPausePrevious) stopPauseStableReads++ else stopPauseStableReads = 0
                stopPausePrevious = current
            }
            assertTrue("Python did not pause before Stop", stopPauseStableReads >= 3)
            session.interrupt(closeInput = true)
            assertEquals(130, result.get(15, TimeUnit.SECONDS))
        } finally {
            session.close()
            executor.shutdownNow()
            script.delete()
            counterFile.delete()
        }
    }

    private fun pythonString(value: String): String =
        "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'"
}

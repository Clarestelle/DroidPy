package org.droidpy.next.runtime

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficialPythonRuntimeSessionTest {
    
    
    @Test
    fun closeInterruptsAnActiveExecutionBeforeClosingItsSocket() {
        val root = Files.createTempDirectory("droidpy-python-session-close").toFile()
        val script = File(root, "close.py").apply { writeText("pass") }
        val nativeStarted = CountDownLatch(1)
        val interruptDelivered = CountDownLatch(1)
        val session = fakeSession(
            interruptRuntime = { interruptDelivered.countDown() }
        ) { source ->
            val port = extractPort(source)
            Socket("127.0.0.1", port).use { socket ->
                nativeStarted.countDown()
                socket.getInputStream().readBytes()
            }
            0
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Int> {
                session.execute(script, root, onOutput = {})
            }
            assertTrue(nativeStarted.await(5, TimeUnit.SECONDS))
            val inputDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!session.isInputReady && System.nanoTime() < inputDeadline) Thread.sleep(10)
            assertTrue(session.isInputReady)

            session.close()
            assertTrue("Closing the session must deliver a Python interrupt", interruptDelivered.await(2, TimeUnit.SECONDS))
            val finishDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!result.isDone && System.nanoTime() < finishDeadline) Thread.sleep(10)
            assertTrue("Closing the socket must release the execution worker", result.isDone)
        } finally {
            session.close()
            executor.shutdownNow()
            root.deleteRecursively()
        }
    }

    @Test
    fun forwardsPauseAndResumeOnlyWhileAnEmbeddedExecutionIsActive() {
        val root = Files.createTempDirectory("droidpy-python-pause").toFile()
        val script = File(root, "pause.py").apply { writeText("pass") }
        val nativeStarted = CountDownLatch(1)
        val finishNative = CountDownLatch(1)
        val pauseRequests = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        val session = fakeSession(
            execute = { source ->
                val port = extractPort(source)
                Socket("127.0.0.1", port).use { socket ->
                    nativeStarted.countDown()
                    assertTrue(finishNative.await(5, TimeUnit.SECONDS))
                    val output = DataOutputStream(socket.getOutputStream())
                    output.writeByte('E'.code)
                    output.writeInt(0)
                    output.flush()
                }
                0
            },
            setPausedRuntime = { paused -> pauseRequests += paused; true }
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            assertFalse(session.setPaused(true))
            val result = executor.submit<Int> {
                session.execute(script, root, onOutput = {})
            }
            assertTrue(nativeStarted.await(5, TimeUnit.SECONDS))
            val inputDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!session.isInputReady && System.nanoTime() < inputDeadline) Thread.sleep(10)
            assertTrue(session.isInputReady)
            assertTrue(session.setPaused(true))
            assertTrue(session.setPaused(false))
            finishNative.countDown()
            assertEquals(0, result.get(10, TimeUnit.SECONDS))
            assertEquals(listOf(true, false), pauseRequests)
            assertFalse(session.setPaused(false))
        } finally {
            finishNative.countDown()
            session.close()
            executor.shutdownNow()
            root.deleteRecursively()
        }
    }

    @Test
    fun streamsOutputAndReturnsScriptExitCode() {
        val root = Files.createTempDirectory("droidpy-python-session").toFile()
        val script = File(root, "main.py").apply { writeText("print('hello')") }
        val session = fakeSession { source ->
            val port = extractPort(source)
            Socket("127.0.0.1", port).use { socket ->
                val output = DataOutputStream(socket.getOutputStream())
                writeOutput(output, "hello from embedded Python\n")
                output.writeByte('E'.code)
                output.writeInt(7)
                output.flush()
            }
            0
        }

        val output = StringBuilder()
        try {
            val exitCode = session.execute(script, root, onOutput = { output.append(it) })
            assertEquals(7, exitCode)
            assertEquals("hello from embedded Python\n", output.toString())
        } finally {
            session.close()
            root.deleteRecursively()
        }
    }


    @Test
    fun routesStdoutAndStderrInOrderAndReportsSafeDiagnostics() {
        val root = Files.createTempDirectory("droidpy-python-stream-kinds").toFile()
        val script = File(root, "main.py").apply { writeText("raise SystemExit(2)") }
        val session = fakeSession { source ->
            val port = extractPort(source)
            Socket("127.0.0.1", port).use { socket ->
                val output = DataOutputStream(socket.getOutputStream())
                writeFrame(output, 'O', "stdout line\n")
                writeFrame(output, 'S', "usage: sample [options]\n")
                writeFrame(output, 'D', """{"event":"system_exit","exit_code":2}""")
                output.writeByte('E'.code)
                output.writeInt(2)
                output.flush()
            }
            0
        }
        val output = StringBuilder()
        val diagnostics = mutableListOf<JSONObject>()
        try {
            val exitCode = session.execute(
                script,
                root,
                onOutput = { output.append(it) },
                onDiagnostic = { diagnostics += it }
            )
            assertEquals(2, exitCode)
            assertEquals("stdout line\nusage: sample [options]\n", output.toString())
            assertEquals("system_exit", diagnostics.first().optString("event"))
            assertEquals(2, diagnostics.first().optInt("exit_code"))
            val summary = diagnostics.last()
            assertEquals("output_summary", summary.optString("event"))
            assertEquals("stdout line\n".toByteArray(StandardCharsets.UTF_8).size.toLong(), summary.optLong("stdout_bytes"))
            assertEquals("usage: sample [options]\n".toByteArray(StandardCharsets.UTF_8).size.toLong(), summary.optLong("stderr_bytes"))
            assertEquals(1, summary.optInt("stdout_frames"))
            assertEquals(1, summary.optInt("stderr_frames"))
        } finally {
            session.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun terminalInputIsForwardedToEmbeddedPython() {
        val root = Files.createTempDirectory("droidpy-python-input").toFile()
        val script = File(root, "input.py").apply { writeText("input()") }
        lateinit var session: OfficialPythonRuntimeSession
        session = fakeSession { source ->
            val port = extractPort(source)
            Socket("127.0.0.1", port).use { socket ->
                val output = DataOutputStream(socket.getOutputStream())
                val input = DataInputStream(socket.getInputStream())
                writeOutput(output, "prompt")
                val received = ByteArray(6)
                input.readFully(received)
                writeOutput(output, String(received, StandardCharsets.UTF_8))
                output.writeByte('E'.code)
                output.writeInt(0)
                output.flush()
            }
            0
        }

        val output = StringBuilder()
        try {
            val exitCode = session.execute(script, root, onOutput = { text ->
                output.append(text)
                if (text == "prompt") session.writeInput("hello!")
            })
            assertEquals(0, exitCode)
            assertEquals("prompthello!", output.toString())
        } finally {
            session.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun bootstrapUsesScriptPathWorkingDirectoryAndArguments() {
        val root = Files.createTempDirectory("droidpy-python-bootstrap").toFile()
        val script = File(root, "a'b.py").apply { writeText("pass") }
        var captured = ""
        val session = fakeSession { source ->
            captured = source
            val port = extractPort(source)
            Socket("127.0.0.1", port).use { socket ->
                val output = DataOutputStream(socket.getOutputStream())
                output.writeByte('E'.code)
                output.writeInt(0)
                output.flush()
            }
            0
        }
        try {
            session.execute(
                script,
                root,
                arguments = listOf("first", "two's"),
                bridgeUrl = "http://127.0.0.1:1234",
                bridgeToken = "test-token",
                onOutput = {}
            )
            assertTrue(captured.contains("a\\'b.py"))
            assertTrue(captured.contains("'first', 'two\\'s'"))
            assertTrue(captured.contains("DROIDPY_BRIDGE_URL"))
            assertTrue(captured.contains("DROIDPY_BRIDGE_TOKEN"))
            assertTrue(captured.contains("""_DroidPyTextOutput("stdout")"""))
            assertTrue(captured.contains("""_DroidPyTextOutput("stderr")"""))
        } finally {
            session.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun moduleRunnerUsesArgvValuesAndRejectsInvalidModuleNames() {
        val session = fakeSession { 0 }
        try {
            val source = session.buildModuleRunnerSource(
                "pip",
                listOf(
                    "install",
                    "--target",
                    "/tmp/droidpy-isolated-stage",
                    "package with spaces",
                    "two's",
                    "C:\\temp\\wheel.whl"
                )
            )
            assertTrue(source.contains("sys.argv = ['pip', 'install', '--target', '/tmp/droidpy-isolated-stage', 'package with spaces', 'two\\'s', 'C:\\\\temp\\\\wheel.whl']"))
            assertTrue(source.contains("from pip._internal.cli.main import main as _droidpy_pip_main"))
            assertTrue(source.contains("_droidpy_pip_main(sys.argv[1:])"))
            assertTrue(source.contains("_ACTIVE_INSTALLATIONS.clear()"))
            assertTrue(source.contains("sys.modules.get(\"pip._internal.commands.install\")"))
            assertTrue(source.contains("contextlib.nullcontext()"))
            assertTrue(source.contains("_prevent_further_imports = ("))
            assertTrue(source.contains("_ACTIVE_INSTALLATIONS.clear()"))
            assertTrue(source.contains("_droidpy_import_blocker = getattr("))
            assertTrue(source.contains("finder is not _droidpy_import_blocker"))
            assertTrue(source.contains("_prevent_further_imports = ("))
            assertTrue(source.startsWith("import runpy" + '\n' + "import sys" + '\n'))
            assertFalse(source.contains("runpy.run_module('pip', run_name=\"__main__\")"))
            assertTrue(Regex("""(?m)^finally:$""").containsMatchIn(source))
            assertTrue(Regex("""(?m)^\s+sys\.meta_path\[:\] = \[$""").containsMatchIn(source))
            assertTrue(source.contains("finder for finder in sys.meta_path"))

            val nonInstallSource = session.buildModuleRunnerSource("pip", listOf("list", "--format=json"))
            assertTrue(nonInstallSource.contains("_droidpy_pip_main(sys.argv[1:])"))
            assertFalse(nonInstallSource.contains("contextlib.nullcontext()"))

            var rejected = false
            try {
                session.buildModuleRunnerSource("../pip", emptyList())
            } catch (_: IllegalArgumentException) {
                rejected = true
            }
            assertTrue(rejected)
        } finally {
            session.close()
        }
    }

    @Test
    fun executesGeneratedSourceThroughTheSameRuntimeChannel() {
        val root = Files.createTempDirectory("droidpy-python-source").toFile()
        var captured = ""
        val session = fakeSession { source ->
            captured = source
            val port = extractPort(source)
            Socket("127.0.0.1", port).use { socket ->
                val output = DataOutputStream(socket.getOutputStream())
                writeOutput(output, "probe result\n")
                output.writeByte('E'.code)
                output.writeInt(0)
                output.flush()
            }
            0
        }
        val output = StringBuilder()
        try {
            val exitCode = session.executeSource("print('probe result')", root, { output.append(it) })
            assertEquals(0, exitCode)
            assertEquals("probe result\n", output.toString())
            assertTrue(captured.contains("droidpy-source-"))
        } finally {
            session.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun cancellationBeforeLaunchSkipsRuntimeInitializationAndNativeExecution() {
        val root = Files.createTempDirectory("droidpy-python-cancel").toFile()
        val script = File(root, "cancel.py").apply { writeText("raise RuntimeError('must not run')") }
        var initialized = false
        var executed = false
        val session = OfficialPythonRuntimeSession(
            initializeRuntime = { initialized = true; "3.14.11" },
            executeCode = { executed = true; 0 },
            interruptRuntime = {}
        )
        try {
            val exitCode = session.execute(
                script = script,
                workingDirectory = root,
                isCancelled = { true },
                onOutput = {}
            )
            assertEquals(130, exitCode)
            assertFalse(initialized)
            assertFalse(executed)
        } finally {
            session.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun concurrentPackageProbeWaitsUntilRunningScriptReleasesInterpreter() {
        val root = Files.createTempDirectory("droidpy-python-session-queue").toFile()
        val firstScript = File(root, "first.py").apply { writeText("pass") }
        val secondScript = File(root, "second.py").apply { writeText("pass") }
        val nativeStarted = CountDownLatch(1)
        val releaseNative = CountDownLatch(1)
        val secondCallStarted = CountDownLatch(1)
        val invocation = java.util.concurrent.atomic.AtomicInteger()
        val session = fakeSession { source ->
            val call = invocation.incrementAndGet()
            val port = extractPort(source)
            Socket("127.0.0.1", port).use { socket ->
                if (call == 1) {
                    nativeStarted.countDown()
                    check(releaseNative.await(5, TimeUnit.SECONDS))
                }
                val output = DataOutputStream(socket.getOutputStream())
                output.writeByte('E'.code)
                output.writeInt(0)
                output.flush()
            }
            0
        }
        val workers = Executors.newFixedThreadPool(2)
        try {
            val first = workers.submit<Int> {
                session.execute(firstScript, root, onOutput = {})
            }
            assertTrue(nativeStarted.await(5, TimeUnit.SECONDS))
            val second = workers.submit<Int> {
                secondCallStarted.countDown()
                session.execute(secondScript, root, onOutput = {})
            }
            assertTrue(secondCallStarted.await(5, TimeUnit.SECONDS))
            Thread.sleep(150)
            assertFalse("Second interpreter operation must wait, not fail as busy", second.isDone)
            releaseNative.countDown()
            assertEquals(0, first.get(5, TimeUnit.SECONDS))
            assertEquals(0, second.get(5, TimeUnit.SECONDS))
            assertEquals(2, invocation.get())
        } finally {
            releaseNative.countDown()
            workers.shutdownNow()
            session.close()
            root.deleteRecursively()
        }
    }

    private fun fakeSession(
        setPausedRuntime: (Boolean) -> Boolean = { false },
        interruptRuntime: () -> Unit = {},
        execute: (String) -> Int
    ) = OfficialPythonRuntimeSession(
        initializeRuntime = { "3.14.11" },
        executeCode = execute,
        interruptRuntime = interruptRuntime,
        setPausedRuntime = setPausedRuntime
    )

    private fun extractPort(source: String): Int =
        Regex("""create_connection\(\("127\.0\.0\.1", (\d+)\)""")
            .find(source)?.groupValues?.get(1)?.toInt()
            ?: error("Could not find the session port in generated Python bootstrap")

    private fun writeOutput(output: DataOutputStream, value: String) =
        writeFrame(output, 'O', value)

    private fun writeFrame(output: DataOutputStream, type: Char, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        output.writeByte(type.code)
        output.writeInt(bytes.size)
        output.write(bytes)
        output.flush()
    }
}

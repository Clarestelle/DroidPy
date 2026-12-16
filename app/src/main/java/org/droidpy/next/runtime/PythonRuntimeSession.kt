package org.droidpy.next.runtime

import java.io.Closeable
import java.io.File
import org.json.JSONObject

/**
 * Complete lifecycle and terminal contract for one official CPython runtime session.
 *
 * The UI/bridge layer depends on this boundary rather than the in-process JNI implementation,
 * allowing a Binder-backed session hosted by the isolated :python process to replace it without
 * changing script, package, stdin, Stop, or Pause call sites.
 */
internal interface PythonRuntimeSession : PythonRuntimeExecutor, Closeable {
    val isInputReady: Boolean

    fun initialize(): String

    fun execute(
        script: File,
        workingDirectory: File,
        arguments: List<String> = emptyList(),
        bridgeUrl: String = "",
        bridgeToken: String = "",
        isCancelled: () -> Boolean = { false },
        onOutput: (String) -> Unit,
        onDiagnostic: (JSONObject) -> Unit = {},
        scriptSearchPaths: List<File> = emptyList()
    ): Int

    fun writeInput(data: String)

    fun setPaused(paused: Boolean): Boolean

    fun interrupt(closeInput: Boolean = false): Boolean
}

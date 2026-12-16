package org.droidpy.next.runtime

import java.io.File

/**
 * Execution boundary consumed by official-runtime package operations.
 *
 * Keeping pip and compatibility probes behind this interface allows the same package
 * workflows to run through an in-process test session or a Binder-backed Python service
 * without coupling package management to the JNI session implementation.
 */
internal interface PythonRuntimeExecutor {
    fun executeSource(
        source: String,
        workingDirectory: File,
        onOutput: (String) -> Unit
    ): Int

    fun executeModule(
        module: String,
        arguments: List<String>,
        workingDirectory: File,
        moduleSearchPaths: List<File> = emptyList(),
        bridgeUrl: String = "",
        bridgeToken: String = "",
        isCancelled: () -> Boolean = { false },
        onOutput: (String) -> Unit
    ): Int
}

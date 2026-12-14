package org.droidpy.next.runtime

/** Prevents package commands from silently targeting the legacy interpreter while an embedded
 * official CPython runtime is selected. */
internal object PythonPackageRoutingPolicy {
    private val pythonModulePip = Regex(
        """(?i)^\s*(?:(?:\S*/)?python(?:3(?:\.\d+)?)?\s+-m\s+)?pip3?(?:\s|$)"""
    )
    private val droidPyPipLauncher = Regex(
        """(?i)^\s*"?[^\s"]*/\.droidpy_bin/pip3?"?(?:\s|$)"""
    )

    fun isPipCommand(command: String): Boolean =
        pythonModulePip.containsMatchIn(command) || droidPyPipLauncher.containsMatchIn(command)

    fun shouldBlockPipCommand(officialRuntimeSelected: Boolean, command: String): Boolean =
        officialRuntimeSelected && isPipCommand(command)

    fun shouldBlockPipInstallMode(officialRuntimeSelected: Boolean, mode: String): Boolean =
        officialRuntimeSelected && mode.trim().lowercase() in setOf("pip", "pip-upgrade")
}

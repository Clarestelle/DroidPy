package org.droidpy.next.runtime

import java.io.File

/**
 * Resolves the shared native helper installed by EmbeddedTermuxBridge.
 *
 * DroidPy keeps bridge-managed helper scripts under the Termux HOME directory,
 * not under PREFIX. Keeping this path policy centralized prevents diagnostics
 * from looking in a different environment directory than the installer uses.
 */
object NativeDiagnosticsScriptLocator {
    fun resolve(homeDirectory: File): File =
        File(File(homeDirectory, ".droidpy_lib"), "droidpy_native.py")
}

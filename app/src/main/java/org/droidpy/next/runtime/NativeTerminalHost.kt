package org.droidpy.next.runtime

import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import org.droidpy.next.EmbeddedTermuxBridge

/**
 * Terminal-specific capabilities exposed by the native runtime system.
 * The UI may render the Termux session, but it does not own the bridge.
 */
internal data class PreparedNativeTerminalSession(
    val shellPath: String,
    val workingDirectory: String,
    val arguments: Array<String>,
    val environment: Array<String>
)

interface NativeTerminalHost {
    fun activeSession(): TerminalSession?
    fun prepareSession(): PreparedNativeTerminalSession
    fun createSession(prepared: PreparedNativeTerminalSession, client: TerminalSessionClient): TerminalSession?
    fun registerPid(session: TerminalSession, pid: Int)
    fun writeActivePythonInput(text: String): Boolean
    fun logDiagnostic(tag: String, message: String)
    /** Cursor survives terminal-pane recreation so streamed output is never replayed. */
    fun externalOutputCursor(session: TerminalSession): String = ""
    fun updateExternalOutputCursor(session: TerminalSession, value: String) {}
    fun finishSession(session: TerminalSession)
}

internal class BridgeNativeTerminalHost(
    private val bridge: EmbeddedTermuxBridge
) : NativeTerminalHost {
    private val outputCursorLock = Any()
    private var outputCursorSession: TerminalSession? = null
    private var outputCursor = ""

    override fun externalOutputCursor(session: TerminalSession): String =
        synchronized(outputCursorLock) {
            if (outputCursorSession !== session) {
                outputCursorSession = session
                outputCursor = ""
            }
            outputCursor
        }

    override fun updateExternalOutputCursor(session: TerminalSession, value: String) {
        synchronized(outputCursorLock) {
            if (outputCursorSession !== session) outputCursorSession = session
            outputCursor = value
        }
    }

    override fun activeSession(): TerminalSession? =
        bridge.activeNativeTerminalSession()

    override fun prepareSession(): PreparedNativeTerminalSession =
        bridge.prepareNativeTerminalSession()

    override fun createSession(
        prepared: PreparedNativeTerminalSession,
        client: TerminalSessionClient
    ): TerminalSession? = bridge.createNativeTerminalSession(prepared, client)

    override fun registerPid(session: TerminalSession, pid: Int) =
        bridge.registerNativeTerminalPid(session, pid)

    override fun writeActivePythonInput(text: String): Boolean =
        bridge.writeActivePythonInput(text)

    override fun logDiagnostic(tag: String, message: String) =
        bridge.logDiagnostic(tag, message)

    override fun finishSession(session: TerminalSession) =
        bridge.finishNativeTerminalSession(session)
}

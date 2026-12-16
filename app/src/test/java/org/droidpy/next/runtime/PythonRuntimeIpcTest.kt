package org.droidpy.next.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PythonRuntimeIpcTest {
    @Test
    fun protocolMessageIdsAreUniqueAndPositive() {
        val messageIds = listOf(
            PythonRuntimeIpc.MESSAGE_PING,
            PythonRuntimeIpc.MESSAGE_PONG,
            PythonRuntimeIpc.MESSAGE_INITIALIZE,
            PythonRuntimeIpc.MESSAGE_INITIALIZED,
            PythonRuntimeIpc.MESSAGE_CLOSE,
            PythonRuntimeIpc.MESSAGE_CLOSED,
            PythonRuntimeIpc.MESSAGE_EXECUTE,
            PythonRuntimeIpc.MESSAGE_EXECUTE_ACCEPTED,
            PythonRuntimeIpc.MESSAGE_OUTPUT,
            PythonRuntimeIpc.MESSAGE_DIAGNOSTIC,
            PythonRuntimeIpc.MESSAGE_EXECUTION_COMPLETED,
            PythonRuntimeIpc.MESSAGE_WRITE_INPUT,
            PythonRuntimeIpc.MESSAGE_INPUT_WRITTEN,
            PythonRuntimeIpc.MESSAGE_SET_PAUSED,
            PythonRuntimeIpc.MESSAGE_PAUSE_CHANGED,
            PythonRuntimeIpc.MESSAGE_INTERRUPT,
            PythonRuntimeIpc.MESSAGE_INTERRUPTED
        )

        assertEquals(messageIds.size, messageIds.toSet().size)
        assertTrue(messageIds.all { it > 0 })
    }

    @Test
    fun protocolVersionAndRequiredEnvelopeKeysRemainStable() {
        assertEquals(2, PythonRuntimeIpc.PROTOCOL_VERSION)
        assertEquals("protocol_version", PythonRuntimeIpc.KEY_PROTOCOL_VERSION)
        assertEquals("request_id", PythonRuntimeIpc.KEY_REQUEST_ID)
        assertEquals("runtime_prefix", PythonRuntimeIpc.KEY_RUNTIME_PREFIX)
        assertEquals("script_path", PythonRuntimeIpc.KEY_SCRIPT_PATH)
        assertEquals("diagnostic_json", PythonRuntimeIpc.KEY_DIAGNOSTIC_JSON)
        assertEquals("bridge_token", PythonRuntimeIpc.KEY_BRIDGE_TOKEN)
    }
}

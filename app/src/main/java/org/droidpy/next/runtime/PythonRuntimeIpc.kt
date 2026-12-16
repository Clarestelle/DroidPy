package org.droidpy.next.runtime

/**
 * Versioned Binder/Messenger wire contract between the main process and :python.
 * Message payloads stay primitive so the contract remains stable without parceling runtime objects.
 */
internal object PythonRuntimeIpc {
    const val PROTOCOL_VERSION = 1

    const val MESSAGE_PING = 1
    const val MESSAGE_PONG = 2

    const val KEY_PROTOCOL_VERSION = "protocol_version"
    const val KEY_PROCESS_ID = "process_id"
    const val KEY_PROCESS_NAME = "process_name"
}

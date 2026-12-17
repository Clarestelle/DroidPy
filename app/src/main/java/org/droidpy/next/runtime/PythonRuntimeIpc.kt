package org.droidpy.next.runtime

/**
 * Versioned Binder/Messenger wire contract between the main process and :python.
 *
 * Keep payloads primitive and versioned. File paths refer only to app-private files shared by
 * the two same-UID processes. JSON is used for string lists and diagnostic objects so no runtime
 * objects, callbacks, or class loaders cross the process boundary.
 *
 * The bridge token is a credential: it may cross this private Binder channel when required, but
 * must never be written to logs or diagnostic output.
 */
internal object PythonRuntimeIpc {
    const val PROTOCOL_VERSION = 2

    // Connection and capability negotiation.
    const val MESSAGE_PING = 1
    const val MESSAGE_PONG = 2

    // Runtime lifecycle.
    const val MESSAGE_INITIALIZE = 10
    const val MESSAGE_INITIALIZED = 11
    const val MESSAGE_CLOSE = 12
    const val MESSAGE_CLOSED = 13

    // Serialized execution. OUTPUT and DIAGNOSTIC are streamed before COMPLETED.
    const val MESSAGE_EXECUTE = 20
    const val MESSAGE_EXECUTE_ACCEPTED = 21
    const val MESSAGE_OUTPUT = 22
    const val MESSAGE_DIAGNOSTIC = 23
    const val MESSAGE_EXECUTION_COMPLETED = 24

    // Interactive execution controls.
    const val MESSAGE_WRITE_INPUT = 30
    const val MESSAGE_INPUT_WRITTEN = 31
    const val MESSAGE_SET_PAUSED = 32
    const val MESSAGE_PAUSE_CHANGED = 33
    const val MESSAGE_INTERRUPT = 34
    const val MESSAGE_INTERRUPTED = 35

    // Common envelope.
    const val KEY_PROTOCOL_VERSION = "protocol_version"
    const val KEY_REQUEST_ID = "request_id"
    const val KEY_PROCESS_ID = "process_id"
    const val KEY_PROCESS_NAME = "process_name"
    const val KEY_ACCEPTED = "accepted"
    const val KEY_ERROR = "error"
    const val KEY_INPUT_READY = "input_ready"

    // Runtime initialization.
    const val KEY_RUNTIME_PREFIX = "runtime_prefix"
    const val KEY_EXPECTED_VERSION = "expected_version"
    const val KEY_RUNTIME_VERSION = "runtime_version"

    // Script execution.
    const val KEY_SCRIPT_PATH = "script_path"
    const val KEY_WORKING_DIRECTORY = "working_directory"
    const val KEY_ARGUMENTS_JSON = "arguments_json"
    const val KEY_SCRIPT_SEARCH_PATHS_JSON = "script_search_paths_json"
    const val KEY_BRIDGE_URL = "bridge_url"
    const val KEY_BRIDGE_TOKEN = "bridge_token"
    const val KEY_EXIT_CODE = "exit_code"
    const val KEY_OUTPUT = "output"
    const val KEY_DIAGNOSTIC_JSON = "diagnostic_json"

    // Interactive controls.
    const val KEY_INPUT = "input"
    const val KEY_PAUSED = "paused"
    const val KEY_CLOSE_INPUT = "close_input"
}

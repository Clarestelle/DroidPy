# DroidPy — Two-System Architecture

## Decision

DroidPy has exactly two top-level systems:

1. **Interface System** — owns everything the user sees and operates.
2. **Native Runtime System** — owns the Android-private execution environment and all work performed by Python, Shell, PTY, and Termux packages.

The systems communicate through one explicit runtime contract. PTY, Bash, Termux, and package tools are implementation modules inside the Native Runtime System; they are not additional top-level systems.

This is a responsibility boundary, not a requirement to collapse the code into two giant classes or files.

## 1. Interface System

The official CPython provider runs in a dedicated Android `:python` service process. The
Interface System continues to communicate only through `RuntimeGateway`; process identity,
Binder/Messenger transport and native interpreter state remain inside the Native Runtime System.
The existing loopback HTTP bridge remains a compatibility facade during migration, and the
interactive terminal continues to use its real PTY.

Owns:
- Jetpack Compose workspace, editor, terminal presentation, settings, browser presentation, and navigation.
- Theme, layout adaptation, gestures, dialogs, and Android IME presentation.
- User intent and display state: run, stop, pause, resume, clear, copy, logs, initialization progress, and package-backup prompts.
- Rendering terminal output and forwarding user input to the runtime contract.

Must not own:
- Shell process creation or termination.
- PTY lifecycle or direct writes to a TerminalSession.
- Python/package installation, package inventory, backup restoration, or prefix repair.
- Runtime filesystem repair or process-tree cleanup.
- HTTP endpoint construction, authentication token handling, or duplicated bridge protocol parsing in individual screens.

## 2. Native Runtime System

Owns:
- App-private Termux prefix preparation, bootstrap, permission/symlink repair, and runtime lifecycle.
- PTY and interactive Shell sessions, stdin/stdout, signals, process tracking, and cancellation.
- Python initialization and execution, package installation, package inventory, backup and restore.
- Runtime workspace/file operations and protected local bridge services.
- Runtime health, diagnostics, and structured execution events.

Internal modules should remain independently testable. Initial module boundaries:
- Runtime lifecycle and prefix management.
- Terminal/PTY session management.
- Process execution and cancellation.
- Python and package operations.
- Package backup and recovery.
- Runtime file/workspace operations.
- Diagnostics and bridge transport.

## 3. The direct connection contract

The Interface System talks to one runtime-facing API (a RuntimeGateway contract), not to individual implementation classes.

The contract must expose typed operations and events rather than leaking endpoint strings, authentication tokens, TerminalSession, Process, or Termux implementation details into UI composables.

Required capability groups:
- Lifecycle and health.
- Interactive terminal session attach/input/resize/detach.
- Python initialize/run/stop/pause/resume.
- Streaming output, completion, and structured errors.
- Package inventory, backup status/save/restore.
- Logs and diagnostic export.
- Workspace/file operations.

Long-running work must be asynchronous and cancellable. UI rendering must never wait on blocking runtime work. Output events must preserve ordering and distinguish stdout, stderr, progress, state changes, and completion.

## 4. Migration rules

1. Preserve the current working native UI and interactive PTY behavior.
2. Do not replace PTY with ordinary pipes: interactive input, terminal control sequences, Ctrl+C, and terminal applications depend on terminal semantics.
3. Do not wipe, recreate, or silently replace an existing Termux prefix, installed packages, backups, or user workspace during refactoring.
4. Do not run two competing runtime sessions for one active terminal.
5. Keep the existing bridge/API behavior compatible while callers are migrated.
6. Move one responsibility at a time; add regression tests before deleting old paths.
7. Keep Android 10+ phone and Android 13 tablet behavior, including landscape split layout, unchanged unless a change is specifically required and tested.

## 5. Current baseline and first migration targets

The current code already has useful foundations, but the boundary is leaking:
- MainActivity.kt owns a large amount of workspace UI and also duplicates HTTP calls to the runtime.
- NativeTerminalScreen.kt contains terminal presentation, PTY session handling, initialization orchestration, and several separate HTTP clients.
- EmbeddedTermuxBridge.kt combines bridge transport/routing with PTY lifecycle, process execution, package management, backup, storage, and diagnostics.
- TermuxRuntimeManager.kt prepares the prefix and starts the bridge, but its concrete bridge and endpoint/token details are passed through the UI.

First migration sequence:
1. Introduce the single RuntimeGateway contract and one implementation/client for existing bridge operations.
2. Move runtime HTTP/protocol handling out of MainActivity.kt and NativeTerminalScreen.kt; screens receive typed operations/events only.
3. Make TermuxRuntimeManager the runtime-system lifecycle entry point and hide endpoint/token/bridge construction behind the runtime facade.
4. Split EmbeddedTermuxBridge.kt by responsibility without changing route behavior or package/prefix semantics.
5. Add contract, PTY, initialization, package-recovery, and lifecycle regression tests before removing compatibility code.

## 6. Acceptance criteria

The architecture is considered migrated only when:
- UI modules no longer construct runtime URLs, attach bridge authentication headers, or parse raw bridge event lines.
- UI modules do not depend on EmbeddedTermuxBridge, TerminalSession, or Process.
- All runtime operations pass through one typed contract.
- Runtime modules can be tested without Compose UI.
- Existing interactive terminal, initialization, package backup/recovery, and workspace behavior remain intact.
- Signed Beta builds and device tests pass on the supported Android phone/tablet targets.

**Important:** This document establishes the target and migration rules. It does not claim that the code migration or device verification is already complete.

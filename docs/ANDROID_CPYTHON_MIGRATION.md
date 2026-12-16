# Android CPython runtime migration

## Decision

DroidPy's long-term primary Python runtime is the official CPython Android distribution for `aarch64-linux-android`, beginning with a pinned Python 3.14 maintenance release. The current reference package is the official Python 3.14.11 Android embeddable package (aarch64). Do not track a floating "latest" URL in production builds: pin the exact release, artifact URL, and verified SHA-256/signature metadata.

The current pinned reference artifact is:

- URL: `https://www.python.org/ftp/python/3.14.11/python-3.14.11-aarch64-linux-android.tar.gz`
- SHA-256: `7d4ee7897a964d7045a4f0938d19491583a5e747165d69ad25dfa038189e8ab4`
- Target: `aarch64-linux-android` / `arm64-v8a`

The checksum is pinned from the official Python 3.14.11 release page. The CI preflight verifies this artifact and its ELF architecture before any JNI integration work. Do not track a floating "latest" URL in production builds.

This is a staged migration. The existing Termux prefix, Python 3.14.10 environment, package database, shell and PTY remain intact until the official runtime has passed the same end-to-end acceptance matrix. No existing user scripts or accepted behavior may be broken to accelerate the migration.


## Isolated Python process decision

The official CPython interpreter is hosted only by the Android service declared with
`android:process=":python"`. The main/UI process must not load `libpython` or call the JNI
embedding boundary. The service is the sole owner of the interpreter lifecycle and is started
as a foreground service while a user-visible Python task or package transaction is active.

The control plane uses Android Binder through a versioned `Messenger` contract. It carries
commands, ordered output/diagnostic events, stdin and lifecycle notifications; it never exposes
Binder handles, process IDs or authentication tokens to UI composables. The existing loopback
HTTP routes remain as a compatibility facade for the terminal/PTY and existing clients while
Python execution is moved behind the Binder-backed runtime gateway. PTY remains a real PTY; no
ordinary-pipe replacement is permitted.

The Python service owns both official-runtime script execution and official-runtime pip
transactions. The Termux shell/PTY provider remains in its existing process and prefix. Both
providers use the same app-private shared site-packages directory and the same durable
`SharedPythonPackageRegistry`; per-runtime overlays remain separate. Registry coordination uses
the existing OS-level `FileChannel` lock, with startup recovery required before accepting new
package transactions. Pure-Python files may be shared; native extensions require a positive
runtime-specific ABI/SOABI/Android-API compatibility decision and otherwise remain in that
runtime's overlay with an explicit incompatibility result.

Stop first requests cooperative interruption, waits up to two seconds, and then kills the
isolated Python process if execution is still active. A killed or crashed process is discarded;
its interpreter is never finalized and reused. The next Run creates a fresh service process.

Initialization must use `PyConfig` / `Py_InitializeFromConfig`; the native layer must not mutate
the process-global environment with `setenv`. Process startup must be process-aware because
`Application.onCreate` executes in both the UI and isolated service processes.

## Important platform distinction

The official CPython Android package is an embeddable runtime, not a drop-in Termux-style command-line Python installation. The supported application integration is to package/load `libpython3.x.so`, its dependent shared libraries and standard library, then initialize CPython through the embedding API from native Android code (JNI). Do not assume an official `python` executable exists or is supported.

The Android CPython ABI is `aarch64-linux-android`; Android wheel platform tags use `android_<api-level>_arm64_v8a`. Android uses Bionic rather than glibc. A Linux `manylinux_aarch64` wheel or a Termux-built `.so` is not automatically compatible with this runtime.

The Android CPython standard library has platform-specific omissions, including `curses`, `readline`, `grp`, `multiprocessing`, `tkinter` and `turtle`. Compatibility checks must report these honestly rather than silently substituting behavior.

## Runtime responsibilities

### DroidPy

DroidPy owns:
- The native editor, terminal UI, Run/Stop/Pause controls and user-facing Python status.
- Runtime selection, lifecycle, script execution, stdin/stdout/stderr streaming, cancellation and diagnostics.
- The package marketplace, pip/PyPI interaction, dependency resolution, install/update/downgrade/uninstall, backups and storage management.
- The user-visible compatibility matrix and the policy deciding which runtime/provider is active.

The existing `RuntimeGateway` remains the UI-facing boundary. Runtime-specific details must not leak back into Compose screens.

### Termux during migration

Termux remains a compatibility provider for:
- The current interactive shell and PTY.
- Existing command-line utilities and package tools needed by the current app.
- A temporary legacy Python execution path while official CPython parity is being proven.

Termux Python must not be removed, overwritten, or silently redirected until the official runtime can execute existing scripts and the required package set. Later, Termux Python may be demoted to an optional build/diagnostic fallback before it is removed from the normal runtime path. This project does not require removing the Termux shell at the same time.

### Frostwork

Frostwork remains an independent project and the source of truth for its Python compatibility library and Android compatibility/build metadata.

Current Frostwork HTML navigation, encoding and extraction APIs remain pure Python and must continue to work as a normal package. The private `frostwork` distribution alias used to satisfy the `w3lib 2.6` dependency is local to DroidPy; never publish that alias to PyPI or replace it with the upstream Rust/PyO3 distribution.

Frostwork's future Android ARM64 build backend is responsible for:
- Building and validating Android-tagged wheels and compatible native shared libraries when a suitable upstream wheel does not exist.
- Handling C/C++/Rust build dependencies and explicit Android/Bionic compatibility shims where feasible.
- Recording source hashes, Python implementation/version/SOABI, Android API level, ABI, NDK/compiler versions, build flags, dependency graph and artifact hashes.
- Testing built artifacts against the exact official CPython Android runtime and API level before marking them compatible.

Frostwork does **not** own DroidPy's package-market UI, pip resolver, package install/uninstall lifecycle, user storage controls or runtime selection.

## Migration stages

### Stage 0 — Keep current behavior stable

- Keep the current Termux runtime as the production execution provider.
- Keep Frostwork 0.3.1+android pinned and tested against real `w3lib 2.6.0`.
- Continue crawler-manager work without changing the runtime underneath it.
- Preserve the existing bridge routes and `RuntimeGateway` contract.

### Stage 1 — Verify official artifacts in CI

- Download the exact python.org Android aarch64 embeddable package for the pinned CPython patch release.
- Verify its published checksum/signature before extraction.
- Inspect the package layout and all required shared-library dependencies.
- Record the runtime version, Android minimum API, ABI and SOABI in a machine-readable manifest.
- Build a small isolated JNI test target; do not change the production runtime selection yet.

### Stage 2 — Add an embedded CPython provider beside Termux

- Add an Android NDK/CMake/JNI layer based on CPython's Android embedding model.
- Keep the official runtime in a separate app-private directory; never unpack it over `files/usr`.
- Configure `PyConfig` explicitly for home, module search paths, site-packages, argv, working directory, environment and writable cache/temp directories.
- Stream Python stdout/stderr and interactive stdin through a controlled native bridge without writing secrets or script contents to diagnostic logs.
- Define safe Stop/interrupt behavior, interpreter lifecycle, thread/GIL policy and crash recovery before exposing the provider to normal runs.
- Preserve the existing bridge HTTP routes so the UI can switch providers without a UI rewrite.

### Stage 3 — Prove script and package parity

Run the same unchanged script corpus against both providers. Cover:
- `sys.version`, `sys.platform`, paths, encodings, filesystem access and working directory.
- stdout/stderr streaming, input(), Unicode, terminal formatting, long-running tasks, Stop and exception handling.
- threading, asyncio, TLS/certificates, DNS/network access, HTTP clients and manual browser handoff.
- Pure-Python packages, Frostwork, `w3lib 2.6.0`, requests, httpx, aiohttp and the supported crawler stack.
- Package install, upgrade, downgrade, uninstall, dependency checks, backups, restore and offline cache behavior.
- Explicit reporting for Android standard-library omissions and unsupported native extensions.

A Linux-only test or a successful wheel download is not proof of Android compatibility. Emulator tests and ARM64 device tests must be recorded separately.

### Stage 4 — Make official CPython the default

Only after the parity gates pass:
- Route normal editor Run operations through the official CPython provider.
- Make pip resolve/install against the official Android runtime's tags and writable site-packages.
- Keep the Termux Python provider available as a reversible fallback for the beta transition.
- Ensure the terminal's `python`/ `python -m pip` commands have a deliberate, documented route to the selected provider; never leave two unrelated package environments appearing to be one.

### Stage 5 — Fade out Termux Python

Remove Termux Python from first-run initialization and normal runtime requirements only after:
- The declared common-package compatibility target is measured against the official CPython Android ABI.
- Frostwork/native wheel coverage is sufficient for the supported crawler and scientific package set.
- Existing scripts, package operations, browser handoff and recovery pass automated regression.
- Migration and rollback of existing user packages/data are safe and documented.

The Termux shell and selected command-line tools may remain independently if they still provide value.

## Native wheel rules

- Use Android platform tags such as `android_29_arm64_v8a` (or a lower API tag only when the artifact is actually built and tested for it).
- Match the CPython version and ABI/SOABI exactly.
- Link Android extension modules against the corresponding `libpython3.x.so` as required by CPython's Android model.
- Use Android NDK/Bionic-compatible libraries; never relabel or repack glibc/Linux wheels as Android wheels.
- Never assume a Termux `.so` is loadable by the official CPython runtime. It must pass ABI/dependency inspection and real import/API tests first.
- Cache keys must include Python version/SOABI, Android API level, ABI, NDK/compiler, build flags and dependency hashes.

## Current implementation boundary

At the current DroidPy branch revision, `TermuxRuntimeManager` owns both the Termux prefix and bridge startup, while `EmbeddedTermuxBridge` owns shell/PTY operations, Python health probing, environment construction, pip/package routing and Python subprocess execution. `RuntimeGateway` is already a useful UI-facing protocol boundary, but it is not yet a complete provider abstraction.

The first implementation refactor should separate:
1. The shell/PTY provider and its lifecycle.
2. The Python execution provider and its lifecycle.
3. Package/environment operations bound to a specific Python runtime identity.

Do not simply rename `TermuxRuntimeManager` or swap the Python executable path. The official provider needs JNI embedding and a tested execution/IO lifecycle, not a fake command-line shim.

## Reference

- Official Android Python releases: https://www.python.org/downloads/android/
- CPython Android usage: https://docs.python.org/3/using/android.html
- CPython Android build/test guide: https://github.com/python/cpython/blob/main/Platforms/Android/README.md
- PEP 738 Android platform and wheel tags: https://peps.python.org/pep-0738/

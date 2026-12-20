# DroidPy

A native Android Python development environment built with Kotlin, Jetpack Compose, and an embedded Termux-compatible shell/PTY.

## Project identity

- **Application:** DroidPy 2.0
- **Repository:** `sumengjin/DroidPy-2.0`
- **Default branch:** `main`
- **Latest CI-verified Beta build:** [check the newest successful GitHub Actions run and Artifact](https://github.com/sumengjin/DroidPy-2.0/actions).
- **Status:** active development; Beta only, no Stable release published
- **Android:** minimum API 29 (Android 10+); ARM64 (`arm64-v8a`) package
- **UI:** Kotlin + Jetpack Compose + Material 3
- **Stable application ID:** `org.droidpy.next`
- **Beta application ID:** `org.droidpy.next.beta`

The Android workflow validates Stable/Beta regression suites, Termux ARM64 bootstrap, APK package/versionCode and APK v2 signature. A green CI run does not imply a physical-device test.

## Build channels

DroidPy has two product flavors:

| Channel | Application ID | Version name | Bridge port | Status |
|---|---|---|---:|---|
| Stable | `org.droidpy.next` | `2.0.0` | `8765` | Not released |
| Beta | `org.droidpy.next.beta` | `2.0.0-Beta` | `8767` | Active testing |

GitHub Actions builds the signed Beta APK from pushes to `main`. The APK is ARM64-only. Release builds enable R8 minification and resource shrinking. Signing is configured through the repository's CI signing environment; signing secrets must never be committed.

## Current project status

### Implemented in the current mainline

- Native Android application shell and Compose-based UI foundation.
- Embedded Termux-compatible prefix, shell/PTY bridge, and package-management integration.
- Python 3.14.10 in the current Termux environment, with health probing and package-management integration.
- Stable and Beta product flavors with separate application IDs and loopback bridge ports.
- Python package catalog and compatibility policy, documented in [Package compatibility](docs/PACKAGE_COMPATIBILITY.md).
- Separate native-code project storage and starter templates for C++20/CMake and Rust/Cargo, including path-safety checks and repository tests.
- On-demand Termux toolchain catalog entries for native development (compiler/build tools are not bundled into the APK).

### In progress / not yet complete

- Finish wiring and validating the native editor/terminal workspace and adaptive phone/tablet behavior.
- Add the C++/Rust project browser, create/import flow, multi-file editor integration, build actions, and run lifecycle.
- Validate native compilation and execution on physical Android devices, including Android 11 and Android 13.
- Continue package installation, upgrade, rollback, and compatibility testing in the embedded environment.

### Explicit limitations

- C++/Rust support currently means project model/storage, templates, tests, and package-catalog groundwork. **A complete native project UI and build/run workflow are not yet implemented.**
- A Linux Python smoke test is not proof of Android/Bionic wheel compatibility. See the compatibility matrix for per-package limitations.
- CI success does not imply physical-device verification; device tests must be recorded separately from workflow results.
- Stable is not released. Do not treat a successful Beta build as a Stable release.

## Architecture and technical notes

- [Python package compatibility matrix](docs/PACKAGE_COMPATIBILITY.md)
- [Native C++ / Rust project foundation](docs/architecture/NATIVE_CODE_PROJECTS.md)

The native C++/Rust project tree is intentionally separate from the Python workspace. Project paths are relative, traversal is rejected, and symbolic links are not followed. Build commands must be scoped to the selected project and should initially use one worker to limit device memory and thermal pressure.

## Development and contribution workflow

- Treat `main` as the only integration and build baseline.
- Make one focused change per commit; verify the changed GitHub file and commit SHA before proceeding.
- Start only one CI workflow at a time, and only after the relevant commit is complete. Wait for its result before starting another workflow.
- If CI fails, fix and commit the failure before starting the next run.
- Do not merge an old branch wholesale. Compare it against current `main` and selectively port only changes that are still needed and do not regress newer mainline behavior.
- Keep temporary integration branches short-lived. Preserve the current mainline and a deliberate recovery baseline; remove stale work branches after confirming their changes are merged, superseded, or safely abandoned.
- At delivery, verify the exact commit, workflow result, APK artifact, APK signature, and device test status separately.

## Licensing

- DroidPy 2.0 original project code: **GPL-3.0-only** (see [LICENSE](LICENSE)).
- Third-party components keep their own licenses; see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
- The Termux ARM64 bootstrap is an aggregate of 83 separately licensed packages, not one GPL-3.0-only work. Its upstream license files are retained inside the archive.
- The vendored TerminalView and embedded Frostwork components retain their Apache-2.0 licenses.

## Legacy project

The original `sumengjin/DroidPy` repository is reference material only. DroidPy 2.0 is the active native rewrite; do not copy its old WebView UI, build scripts, or workflows into this repository without deliberate review.

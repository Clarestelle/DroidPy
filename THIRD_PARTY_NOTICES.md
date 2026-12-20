# DroidPy 2.0 — Third-party notices

This file identifies third-party software redistributed by DroidPy 2.0. It does not replace the license text or copyright notices shipped by each upstream project. Third-party components retain their own terms; the DroidPy project license does not relicense them.

## DroidPy original code

The original DroidPy 2.0 application and project code is licensed under **GPL-3.0-only**. See the repository `LICENSE` file and the copy at `assets/licenses/GPL-3.0.txt`.

The following separately licensed components are excluded from that project-wide grant:
- `terminal-view/**`: Apache-2.0.
- `app/src/main/assets/python/frostwork/**` and its `.dist-info` metadata: Apache-2.0.
- Third-party Maven artifacts and the Termux bootstrap: their respective upstream licenses below.

## Termux ARM64 bootstrap

DroidPy redistributes the official Termux bootstrap archive as an aggregate of separately licensed packages; **the archive is not itself licensed as a single GPL-3.0 work**.

- Upstream: https://github.com/termux/termux-packages
- Release: `bootstrap-2026.12.13-r1+apt.android-7`
- Asset: `bootstrap-aarch64.zip`
- SHA-256: `0a8e54d74183e906585d81e00fb12366b0ded42deb1ff19d43ca3250cb5d1639`
- Exact source commit for package recipes: `1e6ed3cb18671944a9fc546e1f0febb84a0a848f`
- Installed package records: `var/lib/dpkg/status` inside the archive (83 package records).
- Upstream recipe license metadata: `TERMUX_PKG_LICENSE` in the corresponding package recipe at the pinned source commit.

The pinned archive already contains `share/LICENSES/GPL-3.0.txt`, `share/LICENSES/Apache-2.0.txt`, and other common license texts supplied by Termux's `termux-licenses` package. It also retains package-specific material under `share/doc/**`, including `copyright`, `COPYING`, and `LICENSE` files where provided. DroidPy's build removes only optional `libexec/installed-tests/**` entries; it must not remove `share/LICENSES/**` or `share/doc/**`.

The 83 installed package records use multiple license declarations. Examples of single-license groups declared by the upstream recipes are:

| Declared license | Packages |
|---|---|
| GPL-3.0 | bash, coreutils, diffutils, findutils, gawk, grep, gzip, inetutils, nano, readline, sed, tar, termux-am-socket, termux-licenses, termux-tools, gpgv |
| GPL-2.0 | apt, attr, debianutils, dpkg, ed, libassuan, liblz4, net-tools, patch, psmisc, zstd |
| Apache-2.0 | command-not-found, openssl, termux-am, termux-exec, termux-keyring |
| MIT | libandroid-posix-semaphore, libcurl, libffi, libnghttp2, libnghttp3, libngtcp2, ncurses, termux-core |
| BSD-3-Clause | dash, libandroid-glob, libevent, libssh2, libunbound, p11-kit, pcre2 |
| BSD-2-Clause | dos2unix, libmagic |
| BSD | libbz2, bzip2, libtirpc, unzip |
| LGPL-2.1 | dialog, libcap-ng, libgpg-error, libtasn1, procps |
| LGPL-2.0 | libnpth |
| LGPL-3.0 | libgmp, libmpfr |
| MPL-2.0 | ca-certificates |
| Public Domain | libandroid-selinux, resolv-conf |
| NCSA | libc++ |
| Zlib | zlib |

Some package recipes declare multiple licenses or a custom license. These must not be collapsed into a single SPDX identifier:

| Package(s) | Upstream recipe declaration |
|---|---|
| less | GPL-3.0, custom |
| libacl | LGPL-2.1, GPL-2.0 |
| libandroid-support | Apache-2.0, MIT |
| libgcrypt | GPL-2.0, LGPL-2.1, BSD 3-Clause, MIT, Public Domain |
| libgnutls | LGPL-2.1, GPL-3.0 |
| libiconv | LGPL-2.1, GPL-3.0 |
| libidn2 | LGPL-3.0, GPL-2.0, GPL-3.0 |
| liblzma / xz-utils | LGPL-2.1, GPL-2.0, GPL-3.0 |
| libmd | custom |
| libnettle | GPL-2.0, LGPL-3.0 |
| libsmartcols / util-linux | GPL-3.0-or-later, GPL-2.0-or-later, LGPL-2.1-or-later, BSD 3-Clause, BSD, ISC |
| libunistring | LGPL-3.0, GPL-2.0 |
| lsof | custom |
| xxhash | BSD, GPL-2.0 |

Split binary packages inherit the license declaration of their upstream source recipe: `bzip2` from `libbz2`, `curl` from `libcurl`, `gpgv` from `gnupg`, `libsmartcols` from `util-linux`, and `xz-utils` from `liblzma`. For `custom` entries, retain and consult the corresponding package documentation and source terms; do not substitute a guessed SPDX license.

## Termux terminal components

- **terminal-view** — source vendored from https://github.com/termux/termux-app/tree/v0.118.0/terminal-view. Upstream identifies the Terminal Emulator for Android code used here as Apache-2.0. DroidPy's local modifications are documented in `terminal-view/README.md`. The full license is retained at `terminal-view/LICENSE-APACHE-2.0.txt` and copied to `assets/licenses/Apache-2.0.txt`.
- **terminal-emulator** — Maven artifact `com.termux.termux-app:terminal-emulator:0.118.0`; the Termux app v0.118.0 license notice identifies this library as an Apache-2.0 exception. Upstream notice: https://github.com/termux/termux-app/blob/v0.118.0/LICENSE.md.

The Termux app's own repository license is GPLv3-only, but that does not turn the separate Termux bootstrap archive or the Apache-licensed terminal libraries into a single GPLv3 component.

## Frostwork

- Component: DroidPy's embedded Frostwork compatibility package, version `0.3.1+android`.
- License: **Apache-2.0**, as declared by the package metadata and the Frostwork source project's `pyproject.toml`.
- Upstream: https://github.com/sumengjin/Frostwork
- The upstream license is included alongside the embedded package at `assets/python/frostwork-0.3.1+android.dist-info/LICENSE`.

## Android and Kotlin runtime dependencies

The following application runtime dependency families are distributed under Apache-2.0; the full license text is included at `assets/licenses/Apache-2.0.txt`:

- AndroidX Core, Lifecycle, Activity, WebKit, WorkManager and Compose UI / Material 3 / Material icons.
- Kotlin standard library and kotlinx.coroutines.
- Termux terminal-emulator 0.118.0, as described above.

JUnit and `org.json` are test-only dependencies. Android Gradle Plugin, Kotlin Gradle plugins, Gradle, JDK and Android SDK are build-time tools and are not bundled as application runtime libraries.

Frostwork's Python dependencies (including html5lib, cssselect2, elementpath and charset-normalizer) are installed separately by the Python package environment; they are not bundled in this APK. Their licenses must be respected when those packages are installed or redistributed separately.

## Preservation rule

Do not remove or rewrite upstream copyright, license, `NOTICE`, `COPYING`, or package-specific `share/doc/**` files. When changing the bootstrap release or runtime dependency graph, refresh this inventory from the exact versions shipped in the new APK.

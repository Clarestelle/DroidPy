# Termux ARM64 bootstrap pin

DroidPy bundles the official Termux ARM64 bootstrap as an APK asset. The Android build must use a reproducible, integrity-checked archive rather than the moving `releases/latest` URL.

| Field | Pinned value |
|---|---|
| Repository | [termux/termux-packages](https://github.com/termux/termux-packages) |
| Release tag | `bootstrap-2026.12.13-r1+apt.android-7` |
| Asset | `bootstrap-aarch64.zip` |
| Download URL | [Official release asset](https://github.com/termux/termux-packages/releases/download/bootstrap-2026.12.13-r1%2Bapt.android-7/bootstrap-aarch64.zip) |
| SHA-256 | `0a8e54d74183e906585d81e00fb12366b0ded42deb1ff19d43ca3250cb5d1639` |
| Asset size | 33,134,919 bytes |

The digest is the SHA-256 published for this exact asset by the GitHub Releases API. The Android workflow verifies the downloaded bytes with `sha256sum --check --strict`, validates the ZIP, and requires the bootstrap symlink manifest before removing optional test-only binaries.

## Updating the pin

1. Select a specific official Termux bootstrap release tag; never use `releases/latest` in a reproducible build.
2. Read the `bootstrap-aarch64.zip` asset's SHA-256 digest from the official GitHub Releases API.
3. Update the release tag, encoded download URL, digest, and this document together.
4. Run the full DroidPy Android workflow and inspect the exact resulting APK artifact and signature.

The runtime extracts only the bundled APK asset. It does not download a moving bootstrap archive at application startup.


## License payload and package provenance

The pinned archive is an aggregate, not a single-license program. The exact release's package recipe source commit is `1e6ed3cb18671944a9fc546e1f0febb84a0a848f`. Its installed `var/lib/dpkg/status` records 83 packages. Each package keeps the license declared by its own upstream recipe; split packages inherit the source recipe's declaration.

The archive already contains `share/LICENSES/GPL-3.0.txt` and `share/LICENSES/Apache-2.0.txt`, plus other common license texts. Package-specific copyright and license material is retained under `share/doc/**`. The presence of a GPL-3.0 text file does not mean the complete bootstrap archive is licensed under GPL-3.0.

CI must fail if the pinned archive is missing either of those common license texts or the `share/doc/` directory. The optional test-binary cleanup must preserve all license and copyright paths.

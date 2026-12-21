# Vitamin Cleaner (Android)

> **Legacy repair tool.** Prefer NoNpDrm or FAGDec if you can re-dump. Vita3K
> does not support Vitamin dumps, and Vitamin's own developers warn that it can
> corrupt game data or saves. This app repairs existing Vitamin dumps; it cannot
> create a NoNpDrm dump or fix corruption already introduced during dumping.

Removes the Vitamin loader from a PS Vita VPK so the game installs and runs in
Vita3K without the *"Vitamin dumps are not supported"* rejection.

## Vita3K compatibility

Vita3K's quickstart lists `.pkg`, VCI, NoNpDrm, FAGDec, and manually decrypted
games as supported; Vitamin dumps are unsupported and Maidump is unstable.
A `.vpk` is only an archive container, so homebrew VPKs are fine — the problem
is a commercial VPK produced by Vitamin or Maidump, not the extension itself.
NoNpDrm and FAGDec are the recommended dump methods.

This is the Android front end for
[`vitamin-cleaner`](https://github.com/isygold/vitamin-cleaner) (the Termux
Python CLI). The patching logic is a direct Kotlin port of the validated CLI.

## What it does

Vitamin repoints `module_info.module_start` in `eboot.bin` at a Thumb stub that
loads `app0:sce_module/steroid.suprx` and then tail-calls the real entry point.
For a handful of `SceAppUtil`/`SceLibKernel` I/O imports it also replaces the
original 16-byte stub slots with ARM thunks and redirects their import-table
entries at a shared dead stub. The app:

1. stream-reads the selected VPK/zip,
2. parses the SELF/ELF headers and locates module info via `e_entry`,
3. scans the `module_start` target for Thumb `ldr Rt, [pc, #imm]` literals,
4. confirms the stub by finding the `steroid.suprx` path string,
5. repoints `module_start` and every export aimed at the loader stub
   (including `NID_MODULE_START`) at the real entry point,
6. finds hooked imports from duplicate entry targets and executable
   `movw`/`movt`/`ldr`/`bx` thunk slots, points them back at their original
   contiguous stub slots, and restores the normal unresolved-stub bytes,
7. drops `sce_module/steroid.suprx`,
8. repacks, reopens the output, and validates it before saving.

While a VPK is being prepared, cleaned or saved, the app shows an ongoing
notification with percentage progress; the in-app progress card also shows
the percentage and bytes completed. When saving finishes it posts a completion
notification showing the filename/location. Android 13+ asks for notification
permission once on first launch.

After cleaning, the app opens Android's system **save dialog**
(`ACTION_CREATE_DOCUMENT`) with a suggested filename (`<name>-clean.vpk`).
You can browse to any folder the system file picker exposes, edit the
filename, and confirm where to save. The validated VPK is then written to
that chosen document through the Storage Access Framework. This grants the
app access to the selected storage location for saving/sharing without
requesting broad all-files permission. The input file is never modified.

## In-app updates

The app checks GitHub Releases on launch and from the **App updates** card.
When a newer signed release exists, it shows the release notes, downloads
`vitamin-cleaner-<version>.apk`, checks the published `.apk.sha256` checksum
and verifies that the APK is a newer build of this package, then opens
Android's package installer. If Android blocks installs from this app the
first time, the app opens the "install unknown apps" permission page and
continues after you allow it.

Releases are signed with a persistent release key. `v1.4.0` is the first
signed build, so the old debug-signed APK must be uninstalled once before
installing `v1.4.0`; later signed releases can update it in place.

The `v1.4.0` -> `v1.4.1` in-app update was verified on device, including the
percentage progress shown in the notification and in-app progress card.

## Split releases (`*_install.vpk` + `*_ftp/`)

Some Vitamin releases ship in two halves: `TITLEID_install.vpk` holds only
`eboot.bin` + `sce_sys/*`, while `TITLEID_ftp/` holds the `run/` game data and
`sce_module/` libraries (including `steroid.suprx`). Neither half works alone.

- The app detects an installer-only VPK: Vitamin stub present, no
  `steroid.suprx`, and no entries outside `eboot.bin` and `sce_sys/`.
- It asks you to select the companion folder (SAF folder picker).
- It merges both halves into one VPK, drops any `steroid.suprx` from either
  half, keeps the VPK's entries when paths collide, and validates the output.
- If the selected folder adds no game data, the app refuses and lets you pick
  a different folder.

## Zip-wrapped releases

You can also select a zip that contains the VPK instead of the bare VPK:

- A zip holding `TITLEID_install.vpk` + `TITLEID_ftp/...` is unwrapped and
  merged automatically in one step.
- A zip holding the VPK + a sibling `TITLEID_ftp.zip` (or loose
  `sce_module/`, `run/`, `sce_sys/` next to the VPK) is handled the same way.
- A zip holding just a full VPK is unwrapped and cleaned.
- Wrapper folders (e.g. `UN1T 13/`), `__MACOSX/`, `.DS_Store` and `Thumbs.db`
  are ignored. Output is named after the inner VPK.
- When prompted for the companion of a loose installer-only VPK, you can pick
  either the folder or its zip (`TITLEID_ftp.zip`). A zip that looks like a
  whole release (contains a VPK or `eboot.bin`) is refused as a companion.

## Password-protected zips

Encrypted release zips are supported too:

- Both ZipCrypto (traditional zip password) and WinZip AES-128/192/256 are
  decrypted in-app; no external tool is needed.
- When the selected file, embedded data zip, or chosen companion zip is
  encrypted, the app opens a password prompt card instead of failing.
- The password field has a show/hide visibility icon. A wrong password shows
  an inline error and keeps the prompt open so it can be retried.
- After unlocking, encrypted zips go through the same unwrap/merge/clean
  pipeline as ordinary zips.

## Detection is pattern based, not game specific

No offsets are hardcoded. The app refuses instead of guessing when:

- `steroid.suprx` exists but no loader stub is found,
- the real entry literal cannot be located,
- the entry is outside an executable segment,
- the entry falls outside the module info segment,
- the import table mentions `steroid`,
- a hooked-import layout is ambiguous,
- the patched eboot still matches the stub signature,
- a stale export aimed at the loader stub or a hook redirect remains,
- the output archive fails validation.

## What it cannot do

This produces a **de-Vitaminized decrypted dump**, not a NoNpDrm dump. A
genuine NoNpDrm dump keeps the original encrypted PFS/eboot plus a fake
`work.bin` license; Vitamin replaced that encrypted data, so it cannot be
reconstructed.

Cleaning removes the loader and restores the patched entry points and imports,
but it cannot repair game data or saves that Vitamin corrupted while dumping.
If you can re-dump, use NoNpDrm or FAGDec on hardware instead.

## Build

CI runs unit tests on every push. Branch builds upload the debug APK as a
`vitamin-cleaner-<short-sha>` workflow artifact.

Pushing a `v*` tag builds, signs and verifies `app-release.apk`, then creates
a GitHub Release with `vitamin-cleaner-<version>.apk` and
`vitamin-cleaner-<version>.apk.sha256`. Signing uses these repository secrets:

- `VITAMIN_KEYSTORE_BASE64` — base64 of the release keystore
- `VITAMIN_KEYSTORE_PASSWORD`
- `VITAMIN_KEY_ALIAS`
- `VITAMIN_KEY_PASSWORD`

To build a signed release locally, set `VITAMIN_KEYSTORE_FILE`,
`VITAMIN_KEYSTORE_PASSWORD`, `VITAMIN_KEY_ALIAS` and `VITAMIN_KEY_PASSWORD`,
then run `./gradlew assembleRelease`. Keep the keystore and passwords safe:
every future in-app update must be signed with the same key.

Local builds need JDK 17 and the Android SDK (compileSdk 34).

## Structure

- `app/src/main/java/com/isygold/vitamincleaner/VitaminCleaner.kt` — SELF
  parser, stub detector, streaming repacker and output validation
- `CleanerViewModel.kt` — background job, progress, system save-dialog output
- `UpdateViewModel.kt` — GitHub Release checks, verified APK download, install state
- `MainActivity.kt` — Compose UI, save/install pickers
- `app/src/test/java/.../VitaminCleanerTest.kt` — JVM tests against synthetic
  SELFs shaped like the verified Limbo vector and the Unit 13 hooked-import
  layout
- `app/src/test/java/.../UpdateVersionTest.kt` — updater version and checksum tests

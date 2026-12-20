# Vitamin Cleaner (Android)

Removes the Vitamin loader from a PS Vita VPK so the game installs and runs in
Vita3K without the *"Vitamin dumps are not supported"* rejection.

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

After cleaning, the app opens Android's system **save dialog**
(`ACTION_CREATE_DOCUMENT`) with a suggested filename (`<name>-clean.vpk`).
You can browse to any folder the system file picker exposes, edit the
filename, and confirm where to save. The validated VPK is then written to
that chosen document through the Storage Access Framework. This grants the
app access to the selected storage location for saving/sharing without
requesting broad all-files permission. The input file is never modified.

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
reconstructed. Re-dump on hardware with NoNpDrm/FAGDec if you need one.

## Build

CI builds every push:

```
./gradlew testDebugUnitTest assembleDebug
```

The APK is uploaded as the `vitamin-cleaner-<short-sha>` workflow artifact.
Tagging `v*` also attaches the APK to a GitHub Release.

Local builds need JDK 17 and the Android SDK (compileSdk 34).

## Structure

- `app/src/main/java/com/isygold/vitamincleaner/VitaminCleaner.kt` — SELF
  parser, stub detector, streaming repacker and output validation
- `CleanerViewModel.kt` — background job, progress, system save-dialog output
- `MainActivity.kt` — Compose UI
- `app/src/test/java/.../VitaminCleanerTest.kt` — JVM tests against synthetic
  SELFs shaped like the verified Limbo vector and the Unit 13 hooked-import
  layout

# Vitamin Cleaner (Android)

Removes the Vitamin loader from a PS Vita VPK so the game installs and runs in
Vita3K without the *"Vitamin dumps are not supported"* rejection.

This is the Android front end for
[`vitamin-cleaner`](https://github.com/isygold/vitamin-cleaner) (the Termux
Python CLI). The patching logic is a direct Kotlin port of the validated CLI.

## What it does

Vitamin repoints `module_info.module_start` in `eboot.bin` at a Thumb stub that
loads `app0:sce_module/steroid.suprx` and then tail-calls the real entry point.
The app:

1. stream-reads the selected VPK/zip,
2. parses the SELF/ELF headers and locates module info via `e_entry`,
3. scans the `module_start` target for Thumb `ldr Rt, [pc, #imm]` literals,
4. confirms the stub by finding the `steroid.suprx` path string,
5. repoints `module_start` at the real entry point,
6. drops `sce_module/steroid.suprx`,
7. repacks, reopens the output, and validates it before saving.

Output goes to `Download/<name>-clean.vpk` via MediaStore, then can be shared.

The input file is never modified. No storage permission is needed (the app
targets API 29+ and uses MediaStore).

## Detection is pattern based, not game specific

No offsets are hardcoded. The app refuses instead of guessing when:

- `steroid.suprx` exists but no loader stub is found,
- the real entry literal cannot be located,
- the entry is outside an executable segment,
- the entry falls outside the module info segment,
- the import table mentions `steroid`,
- the patched eboot still matches the stub signature,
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
- `CleanerViewModel.kt` — background job, progress, MediaStore output
- `MainActivity.kt` — Compose UI
- `app/src/test/java/.../VitaminCleanerTest.kt` — JVM tests against a
  synthetic SELF shaped like the verified Limbo vector

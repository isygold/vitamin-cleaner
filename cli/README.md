# vitamin-cleaner (Termux Python CLI)

> **Legacy repair tool.** Prefer NoNpDrm or FAGDec if you can re-dump. Vita3K
> does not support Vitamin dumps, and Vitamin's own developers warn that it can
> corrupt game data or saves. This tool repairs existing Vitamin dumps; it cannot
> create a NoNpDrm dump or fix corruption already introduced during dumping.

Removes the Vitamin loader from a PS Vita VPK dump so the game installs and
runs in Vita3K without the *"Vitamin dumps are not supported"* rejection.

Python standard library only — no pip packages, no build step. Runs directly in
Termux. There is also an Android app front end in the
[repository root](https://github.com/isygold/vitamin-cleaner).

## Vita3K compatibility

Vita3K's quickstart lists `.pkg`, VCI, NoNpDrm, FAGDec, and manually decrypted
games as supported; Vitamin dumps are unsupported and Maidump is unstable.
A `.vpk` is only an archive container, so homebrew VPKs are fine — the problem
is a commercial VPK produced by Vitamin or Maidump, not the extension itself.
NoNpDrm and FAGDec are the recommended dump methods.

## What Vitamin changes

A Vitamin dump is a **decrypted** dump with a small loader injected into
`eboot.bin`:

1. `module_info.module_start` is repointed at a Thumb stub instead of the
   game's real entry point.
2. That stub calls
   `sceKernelLoadStartModule("app0:sce_module/steroid.suprx", 0, 0, 0)`
   and then tail-calls the real entry point.
3. A copy of `steroid.suprx` is shipped in `sce_module/`.
4. For a handful of `SceAppUtil`/`SceLibKernel` I/O imports (such as
   `DrmOpen`, `DrmClose`, `sceIoOpen`, `sceIoDopen` and `sceIoGetstat`),
   Vitamin overwrites the import's original 16-byte stub slot with an ARM
   thunk that jumps through a hook table filled in by `steroid.suprx`. To
   stop the ELF loader from overwriting those thunks, the import-table
   entry is redirected to a shared dead stub slot.

The game code itself is untouched. Removing the loader means:

- repointing `module_start` and the `NID_MODULE_START` main export at the
  real entry point,
- restoring the hooked import-table entries to their original contiguous
  stub slots and writing the normal unresolved import-stub bytes back into
  those slots,
- deleting `sce_module/steroid.suprx`,
- repacking the archive.

## What it cannot do

This produces a **de-Vitaminized decrypted dump**, not a NoNpDrm dump.

NoNpDrm is a dump *method*, not a repack format. A genuine NoNpDrm dump keeps
the original encrypted PFS/eboot and adds a fake `work.bin` license, which
Vita3K decrypts at install time. Vitamin replaced that encrypted data with
decrypted data, so the originals cannot be recovered from a Vitamin dump. If
you need a true NoNpDrm dump, re-dump the game on a Vita running
NoNpDrm/FAGDec.

Cleaning removes the loader and restores the patched entry points and imports,
but it cannot repair game data or saves that Vitamin corrupted while dumping.
If you can re-dump, use NoNpDrm or FAGDec on hardware instead.

## Requirements

- Python 3.8 or newer (Termux: `pkg install python`)
- Read access to the input archive, write access to the output directory

## Usage

```sh
# analyze only, write nothing
python3 vitamin_cleaner.py Game.vpk --dry-run

# clean, writing Game-clean.vpk next to the input
python3 vitamin_cleaner.py Game.vpk

# explicit output path
python3 vitamin_cleaner.py Game.vpk -o /sdcard/Download/Game-clean.vpk

# extra detail: segments, stub literals, entry candidates
python3 vitamin_cleaner.py Game.vpk -o out.vpk --verbose
```

Exit codes: `0` success or already clean, `1` refused or failed.

The input is never modified. Output is written to a temporary file first and
only renamed into place after the archive is complete.

Run from this `cli/` directory (or add it to `PYTHONPATH`). See the
[Android app README](../README.md) for the GUI, split-release merging,
zip-wrapped releases, and encrypted zip support.

## How detection works

The cleaner does not hardcode any game's offsets. It:

1. Opens the archive and picks the shallowest `eboot.bin` (handles both flat
   VPKs and `<TITLE_ID>/app/...` layouts).
2. Parses the SELF header, ELF header, and program headers.
3. Locates the module info via `e_entry` (segment index in the top 2 bits).
4. Reads `module_start` and scans the target for 16-bit Thumb
   `ldr Rt, [pc, #imm]` literal loads.
5. Requires one of those literals to point at a string containing both
   `steroid` and `suprx`; otherwise it reports "not a Vitamin stub".
6. Stops treating bytes after the literal pool as code, then takes the last
   odd (Thumb) executable pointer before the pool as the real entry — the stub
   loads the entry last and tail-calls it.
7. Refuses if the import table mentions `steroid`, if the entry is outside an
   executable segment, or if the entry segment differs from the module info
   segment.
8. Finds hooked function imports by scanning import tables for duplicate
   entry targets and executable `movw`/`movt`/`ldr`/`bx` thunk slots. The
   original 16-byte stub slot for each hooked import is recovered from the
   surrounding contiguous import-stub layout. Ambiguous layouts are refused,
   not guessed.

## Validation before the output is trusted

After repacking, the cleaner reopens the output and checks:

- every zip CRC (`testzip()`),
- no `steroid.suprx` entry remains,
- the file count equals input files minus removed entries,
- the patched `module_start` reads back correctly,
- the patched eboot no longer matches the Vitamin stub signature,
- no Vitamin hook-entry redirects or thunk slots remain,
- the main `NID_MODULE_START` export points at the real entry point.

If any check fails, the output is deleted and the tool exits non-zero.

## Known limitations

- **Thumb stubs only.** The stub scanner understands 16-bit Thumb
  `ldr` literal loads. A dump whose stub uses `ldr.w`, `movw`/`movt`, or a
  different loader would be refused rather than mispatched. Use
  `--entry <address>` if you know the real entry point.
- **Decrypted dumps only.** This does not decrypt anything and does not
  handle NoNpDrm `work.bin` licenses.
- **One archive at a time.** Batch mode is not implemented.
- **Not a universal de-Vitaminizer.** Only the `steroid.suprx` loader is
  removed. Other Vitamin variants (different loader module names) are out of
  scope.

## Verified test vector

Limbo (`PCSE00268`, US):

| | value |
|---|---|
| input | Vitamin-shaped VPK |
| stub | `0x812d96cc` |
| real entry | `0x8115393d` |
| patched `module_start` | `0x0015393d` |
| patched `NID_MODULE_START` export | `0x8115393d` |
| v1.2 patched `eboot.bin` SHA-256 | `cb987d6191886eb7e92dd54b65f5d0a476902f2d05f61261764ba4844cf0c29e` |

The v1.1 patch (module_start only, SHA-256
`5d706c1e4c36e171de12a203862c7a65a21f92a3e230d805ad8fa4befb915542`)
was installed in Vita3K and played at a stable 30 FPS; its stub loaded no
steroid and tail-called the game entry. Limbo has no hooked imports, so the
v1.2 output differs from v1.1 only by the main export being repointed at the
same real entry point.

The cleaner also handles the prefixed `PCSE00268/app/...` zip layout and
reports "already clean" for an already-patched VPK.

## Regression test

`selftest_limbo.py` rebuilds a Vitamin-shaped archive from a cleaned Limbo
VPK, runs the cleaner, and requires the patched eboot to hash to the v1.2
value above. `selftest_hooks.py` builds a synthetic SELF with a hooked import
(redirected entry, ARM thunk and stale `NID_MODULE_START` export) and checks
that the cleaner restores the original slot and export. Use them after
changing the detection code, and to confirm the toolchain works on a new
device:

```sh
python3 selftest_limbo.py /sdcard/Download/Limbo-clean.vpk
python3 selftest_hooks.py
```

Expected last lines: `PASS: patched eboot matches the v1.2 vector` and
`PASS: hooked import restored and stub/export repointed`.

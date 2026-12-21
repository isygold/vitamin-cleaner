#!/usr/bin/env python3
"""
Regression test for vitamin_cleaner.py using the verified Limbo vector.

Limbo (PCSE00268) is the one dump whose patch has been confirmed in Vita3K.
A cleaned VPK still contains the original stub code (only module_start and
the NID_MODULE_START export were repointed), so this test can rebuild a
Vitamin-shaped archive from it:

  * set module_start back to the stub at 0x2d96cc (and the export back to
    the stub, as Vitamin leaves it)
  * add a stand-in sce_module/steroid.suprx
  * run the cleaner
  * require the patched eboot to hash to the expected v1.2 output and the
    export to point at the real entry point

Usage:
    python3 selftest_limbo.py /path/to/Limbo-clean.vpk
"""

import hashlib
import os
import shutil
import sys
import tempfile
import zipfile

import vitamin_cleaner as vc

STUB_MODULE_START = 0x2D96CC
MODULE_START_FIELD = 0x26D6C0  # file offset in Limbo's eboot.bin
EXPECTED_EBOOT_SHA256 = (
    "cb987d6191886eb7e92dd54b65f5d0a476902f2d05f61261764ba4844cf0c29e"
)
EXPORT_ENTRY_FILE = 0x26DE84  # module export entry table entry for NID_MODULE_START


def fail(msg):
    print(f"FAIL: {msg}")
    return 1


def main(argv):
    if len(argv) != 2:
        print(__doc__.strip())
        return 2
    clean_vpk = argv[1]
    if not os.path.exists(clean_vpk):
        return fail(f"missing input: {clean_vpk}")

    work = tempfile.mkdtemp(prefix="vc-selftest-")
    try:
        src = os.path.join(work, "src")
        os.makedirs(src)
        with zipfile.ZipFile(clean_vpk) as z:
            z.extractall(src)

        eboot = os.path.join(src, "eboot.bin")
        data = bytearray(open(eboot, "rb").read())
        if len(data) <= MODULE_START_FIELD + 4:
            return fail("eboot.bin is too small for the Limbo layout")
        data[MODULE_START_FIELD : MODULE_START_FIELD + 4] = STUB_MODULE_START.to_bytes(
            4, "little"
        )
        # Vitamin leaves the main NID_MODULE_START export pointing at the
        # injected stub; the cleaner must rewrite it to the real entry too.
        data[EXPORT_ENTRY_FILE : EXPORT_ENTRY_FILE + 4] = (
            0x812D96CD
        ).to_bytes(4, "little")
        open(eboot, "wb").write(data)

        os.makedirs(os.path.join(src, "sce_module"), exist_ok=True)
        shutil.copyfile(
            os.path.join(src, "sce_sys", "about", "right.suprx"),
            os.path.join(src, "sce_module", "steroid.suprx"),
        )

        fixture = os.path.join(work, "Limbo-vitamin.vpk")
        with zipfile.ZipFile(fixture, "w", zipfile.ZIP_DEFLATED, compresslevel=1) as z:
            for base, dirs, files in os.walk(src):
                dirs.sort()
                for name in sorted(files):
                    full = os.path.join(base, name)
                    z.write(full, os.path.relpath(full, src))

        out = os.path.join(work, "out.vpk")
        rc = vc.clean(fixture, out)
        if rc != 0:
            return fail(f"cleaner returned {rc}")

        with zipfile.ZipFile(out) as z:
            patched = z.read("eboot.bin")
            if any("steroid" in n.lower() for n in z.namelist()):
                return fail("steroid entry survived")
            if z.testzip() is not None:
                return fail("output CRC check failed")

        got = hashlib.sha256(patched).hexdigest()
        if got != EXPECTED_EBOOT_SHA256:
            return fail(f"eboot hash {got} != {EXPECTED_EBOOT_SHA256}")

        info = vc.SelfInfo(patched, "eboot.bin")
        if info.module_start != 0x15393D:
            return fail(f"module_start 0x{info.module_start:08x} != 0x0015393d")
        if info.find_vitamin_stub() is not None:
            return fail("patched eboot still matches the stub signature")
        exports = info.module_start_exports()
        if len(exports) != 1 or exports[0]["value"] != 0x8115393D:
            return fail(f"NID_MODULE_START export not repointed: {exports}")
        if info.find_hook_restorations()[1]:
            return fail("patched eboot still has Vitamin hook redirects")

        print("PASS: patched eboot matches the v1.2 vector")
        return 0
    finally:
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main(sys.argv))

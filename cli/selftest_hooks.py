#!/usr/bin/env python3
"""
Synthetic regression test for Vitamin hook-table restoration.

Builds a minimal SELF with the same import shape as Unit 13:

  * module_start points at a Thumb steroid.suprx stub
  * a four-function import table with contiguous 16-byte stub slots
  * one import entry redirected to a dead stub slot, while its original
    slot holds a Vitamin ARM hook thunk (movw/movt/ldr/bx)
  * a second import entry legitimately owns the dead stub slot
  * NID_MODULE_START export still pointing at the stub

The cleaner must repoint module_start and the export at the real entry,
restore the hooked import, put the standard stub bytes back in its slot,
leave the legitimately shared slot untouched, and remove steroid.suprx.
"""

import hashlib
import os
import struct
import sys
import tempfile
import zipfile

import vitamin_cleaner as vc

HEADER_LEN = 0x1000
SEG0_OFF = 0x80
SEG0_VADDR = 0x81000000
SEG0_SIZE = 0x1000
ENTRY_VADDR = 0x81000301
ENTRY_OFFSET = 0x301
STUB_OFFSET = 0x200
HOOK_SLOT = 0x81000610
DEAD_SLOT = 0x81000630


def build_self():
    data = bytearray(HEADER_LEN + SEG0_SIZE)

    def u8(off, value):
        data[off] = value

    def u16(off, value):
        struct.pack_into("<H", data, off, value)

    def u32(off, value):
        struct.pack_into("<I", data, off, value)

    def u64(off, value):
        struct.pack_into("<Q", data, off, value)

    # SELF header
    u32(0x00, vc.SELF_MAGIC)
    u32(0x04, 3)
    u16(0x08, 0)
    u16(0x0A, 1)
    u32(0x0C, 0)
    u64(0x10, HEADER_LEN)
    u64(0x18, 0x1000)
    u64(0x20, len(data))
    u64(0x28, 0)
    u64(0x30, 0)
    u64(0x38, 0)
    u64(0x40, 0xA0)
    u64(0x48, 0xE0)

    # ELF header
    e = 0xA0
    data[e : e + 7] = b"\x7fELF\x01\x01\x01"
    u16(e + 16, vc.ET_SCE_EXEC)
    u16(e + 18, 40)
    u32(e + 20, 1)
    u32(e + 24, 0x100)  # e_entry: segment 0, module info offset 0x100
    u32(e + 28, 0xE0)
    u32(e + 36, 0x05000000)
    u16(e + 40, 52)
    u16(e + 42, 32)
    u16(e + 44, 1)

    # One executable PT_LOAD segment
    ph = 0xE0
    u32(ph + 0x00, vc.PT_LOAD)
    u32(ph + 0x04, SEG0_OFF)
    u32(ph + 0x08, SEG0_VADDR)
    u32(ph + 0x0C, SEG0_VADDR)
    u32(ph + 0x10, SEG0_SIZE)
    u32(ph + 0x14, SEG0_SIZE)
    u32(ph + 0x18, 5)
    u32(ph + 0x1C, 0)

    seg = HEADER_LEN + SEG0_OFF

    def at(seg_off):
        return seg + seg_off

    # Module info at segment offset 0x100
    mi = at(0x100)
    struct.pack_into("<HH27sB", data, mi, 0, 0x101, b"TestGame", 6)
    u32(mi + 32, 0)  # gp_value
    u32(mi + 36, 0x5A0)  # export_top
    u32(mi + 40, 0x5C0)  # export_end
    u32(mi + 44, 0x500)  # import_top
    u32(mi + 48, 0x524)  # import_end
    u32(mi + 52, 0x11223344)  # module_nid
    u32(mi + 56, 0)
    u32(mi + 60, 0)
    u32(mi + 64, 0)
    u32(mi + 68, STUB_OFFSET)  # module_start
    u32(mi + 72, 0xFFFFFFFF)

    # Vitamin stub at 0x200
    stub = at(STUB_OFFSET)
    u16(stub, 0x4801)  # ldr r0, [pc, #4] -> literal at 0x208
    u16(stub + 2, 0x4C02)  # ldr r4, [pc, #8] -> literal at 0x20C
    u16(stub + 4, 0x4720)  # bx r4
    u32(stub + 8, SEG0_VADDR + 0x400)  # "app0:sce_module/steroid.suprx"
    u32(stub + 12, ENTRY_VADDR)

    # Real entry at 0x300
    u16(at(0x300), 0x4770)  # bx lr

    # Loader path string at 0x400
    path = b"app0:sce_module/steroid.suprx\0"
    data[at(0x400) : at(0x400) + len(path)] = path

    # Short import record at 0x500 (0x24 bytes)
    imp = at(0x500)
    u16(imp + 0, 0x24)
    u16(imp + 2, 0)
    u16(imp + 4, 0)
    u16(imp + 6, 4)  # num_syms_funcs
    u32(imp + 0x08, 0)
    u32(imp + 0x0C, 0)
    u32(imp + 0x10, SEG0_VADDR + 0x540)  # library_name
    u32(imp + 0x14, SEG0_VADDR + 0x560)  # func_nid_table
    u32(imp + 0x18, SEG0_VADDR + 0x580)  # func_entry_table
    u32(imp + 0x1C, 0)
    u32(imp + 0x20, 0)

    data[at(0x540) : at(0x540) + 8] = b"TestLib\0"

    for i, nid in enumerate((0x11111111, 0x22222222, 0x33333333, 0x44444444)):
        u32(at(0x560) + i * 4, nid)

    entries = [
        SEG0_VADDR + 0x600,  # normal unique slot
        SEG0_VADDR + 0x630,  # hooked: redirected to the dead slot
        SEG0_VADDR + 0x620,  # normal unique slot
        SEG0_VADDR + 0x630,  # legitimate owner of the dead slot
    ]
    for i, entry in enumerate(entries):
        u32(at(0x580) + i * 4, entry)

    # Export record at 0x5A0 (0x20 bytes), one NID_MODULE_START export
    exp = at(0x5A0)
    u16(exp + 0, 0x20)
    u16(exp + 2, 0)
    u16(exp + 4, 0x8000)
    u16(exp + 6, 1)
    u32(exp + 8, 0)
    u32(exp + 12, 0)
    u32(exp + 16, 0)
    u32(exp + 20, 0)  # main library, no name
    u32(exp + 24, SEG0_VADDR + 0x5C0)  # func_nid_table
    u32(exp + 28, SEG0_VADDR + 0x5D0)  # func_entry_table
    u32(at(0x5C0), vc.NID_MODULE_START)
    u32(at(0x5D0), SEG0_VADDR + STUB_OFFSET + 1)  # stale export to stub

    # Four contiguous 16-byte import stub slots at 0x600..0x63F
    for off in (0x600, 0x620, 0x630):
        data[at(off) : at(off) + 16] = vc.DEFAULT_IMPORT_STUB

    # Vitamin hook thunk in the original slot for import index 1.
    # movw ip, #0x0f00; movt ip, #0x8100; ldr ip, [ip]; bx ip
    thunk = struct.pack("<4I", 0xE300CF00, 0xE348C100, 0xE59CC000, 0xE12FFF1C)
    data[at(0x610) : at(0x610) + 16] = thunk
    u32(at(0xF00), SEG0_VADDR + 0x600)  # hook table entry read by the thunk

    return bytes(data)


def fail(msg):
    print(f"FAIL: {msg}")
    return 1


def main():
    work = tempfile.mkdtemp(prefix="vc-hooks-")
    try:
        input_path = os.path.join(work, "input.vpk")
        output_path = os.path.join(work, "output.vpk")
        self_bytes = build_self()
        with zipfile.ZipFile(input_path, "w", zipfile.ZIP_DEFLATED) as zf:
            zf.writestr("sce_sys/param.sfo", bytes(64))
            zf.writestr("eboot.bin", self_bytes)
            zf.writestr("readme.txt", b"hello")
            zf.writestr("sce_module/steroid.suprx", bytes(128))

        rc = vc.clean(input_path, output_path)
        if rc != 0:
            return fail(f"clean() returned {rc}")
        if os.path.exists(input_path) is False:
            return fail("input disappeared")

        with zipfile.ZipFile(input_path) as zin:
            if zin.read("eboot.bin") != self_bytes:
                return fail("cleaner mutated the input eboot")
        with zipfile.ZipFile(output_path) as zout:
            names = zout.namelist()
            if any(n.endswith("steroid.suprx") for n in names):
                return fail("output still contains steroid.suprx")
            if zout.testzip() is not None:
                return fail("output CRC check failed")
            out_eboot = zout.read("eboot.bin")

        info = vc.SelfInfo(out_eboot, "eboot.bin")
        if info.module_start != ENTRY_OFFSET:
            return fail(f"module_start 0x{info.module_start:x} != 0x{ENTRY_OFFSET:x}")
        exports = info.module_start_exports()
        if len(exports) != 1 or exports[0]["value"] != ENTRY_VADDR:
            return fail(f"export not repointed to entry: {exports}")
        if info.find_vitamin_stub() is not None:
            return fail("patched eboot still detects the stub")
        plans = info.find_hook_restorations()[1]
        if plans:
            return fail(f"patched eboot still has {len(plans)} hook redirect(s)")

        table = info.read_import_tables()[0]
        expected_entries = [
            SEG0_VADDR + 0x600,
            HOOK_SLOT,
            SEG0_VADDR + 0x620,
            DEAD_SLOT,
        ]
        if table["entries"] != expected_entries:
            return fail(
                "restored entries "
                f"{[hex(e) for e in table['entries']]} != "
                f"{[hex(e) for e in expected_entries]}"
            )
        for slot in expected_entries:
            seg_index = info.segment_for_vaddr(slot)
            slot_file = info.vaddr_to_file(seg_index, slot)
            if out_eboot[slot_file : slot_file + 16] != vc.DEFAULT_IMPORT_STUB:
                return fail(f"slot 0x{slot:08x} does not hold the default stub")
        if info.hook_thunk_target(HOOK_SLOT) is not None:
            return fail("hook thunk bytes were not cleared")

        # A second run over the cleaned archive must report already clean.
        out2 = os.path.join(work, "output2.vpk")
        if vc.clean(output_path, out2) != 0:
            return fail("already-clean detection failed")
        if os.path.exists(out2):
            return fail("cleaner wrote an output for an already-clean archive")

        print("PASS: hooked import restored and stub/export repointed")
        return 0
    finally:
        import shutil

        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())

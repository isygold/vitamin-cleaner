#!/usr/bin/env python3
"""
vitamin_cleaner.py - remove the Vitamin loader from a PS Vita VPK/zip dump.

The Vitamin dumper injects a loader into the game's eboot.bin:

  * it repoints the SELF module_info.module_start at a small Thumb stub
  * the stub calls sceKernelLoadStartModule("app0:sce_module/steroid.suprx")
  * then tail-calls the game's real entry point
  * a copy of steroid.suprx is stored in sce_module/

This tool detects that stub, repoints module_start and the module's
NID_MODULE_START export at the real entry, removes steroid.suprx, and undoes
the Vitamin I/O hook redirections so the eboot calls the real system imports
again. It does not decrypt or re-encrypt anything; the dump must already be
decrypted (as Vitamin dumps are).

The result is a de-Vitaminized decrypted dump. It is NOT a NoNpDrm dump: a
genuine NoNpDrm dump contains the original encrypted PFS data plus a fake
license, and has to be re-dumped on hardware with NoNpDrm/FAGDec.

Standard library only. Tested with Python 3.11 in Termux.
"""

import argparse
import hashlib
import os
import shutil
import struct
import sys
import zipfile

__version__ = "1.2.0"

SELF_MAGIC = 0x00454353
PT_LOAD = 1
PF_X = 1
ET_SCE_EXEC = 0xFE00
ET_SCE_RELEXEC = 0xFE01

MODULE_INFO_FMT = "<HH27sB" + "I" * 15
MODULE_INFO_SIZE = struct.calcsize(MODULE_INFO_FMT)
MODULE_START_OFF = 0x44

STEROID_SUFFIX = "sce_module/steroid.suprx"
NID_MODULE_START = 0x935CD196
IMPORT_STUB_SIZE = 0x10
# The standard unresolved import stub: mvn r0,#0; bx lr; mov r0,r0; .word 0
DEFAULT_IMPORT_STUB = bytes.fromhex("0000e0e31eff2fe10000a0e100000000")


class CleanerError(Exception):
    pass


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def is_exec_segment(seg):
    return bool(seg["flags"] & PF_X)


class SelfInfo:
    """Minimal SELF/ELF parser for Vita executables."""

    def __init__(self, data, path="<memory>"):
        self.data = data
        self.path = path

        if len(data) < 0x100:
            raise CleanerError(f"{path}: file is too small to be a SELF")

        magic, version, _sdk_type, header_type, _metadata = struct.unpack_from(
            "<IIHHI", data, 0
        )
        if magic != SELF_MAGIC:
            raise CleanerError(f"{path}: not a SELF (magic 0x{magic:08x})")
        self.version = version
        self.header_type = header_type

        (
            self.header_len,
            self.elf_filesize,
            self.self_filesize,
            self.unknown,
            self.self_offset,
            self.appinfo_offset,
            self.elf_offset,
            self.phdr_offset,
            self.shdr_offset,
            self.section_info_offset,
            self.sceversion_offset,
            self.controlinfo_offset,
            self.controlinfo_size,
            self.padding,
        ) = struct.unpack_from("<QQQQQQQQQQQQQQ", data, 0x10)

        if self.elf_offset + 52 > len(data):
            raise CleanerError(f"{path}: ELF header offset out of range")
        e = data[self.elf_offset : self.elf_offset + 52]
        (
            _e_ident,
            self.e_type,
            self.e_machine,
            _e_version,
            self.e_entry,
            self.e_phoff,
            _e_shoff,
            self.e_flags,
            _e_ehsize,
            _e_phentsize,
            self.e_phnum,
            _e_shentsize,
            _e_shnum,
            _e_shstrndx,
        ) = struct.unpack("<16sHHIIIIIHHHHHH", e)

        if self.e_type not in (ET_SCE_EXEC, ET_SCE_RELEXEC):
            raise CleanerError(f"{path}: unsupported ELF type 0x{self.e_type:04x}")
        if self.e_phnum <= 0 or self.e_phnum > 16:
            raise CleanerError(f"{path}: unreasonable e_phnum {self.e_phnum}")

        self.phdrs = []
        for i in range(self.e_phnum):
            off = self.phdr_offset + i * 32
            if off + 32 > len(data):
                raise CleanerError(f"{path}: program header {i} out of range")
            p = struct.unpack_from("<IIIIIIII", data, off)
            self.phdrs.append(
                {
                    "index": i,
                    "type": p[0],
                    "offset": p[1],
                    "vaddr": p[2],
                    "paddr": p[3],
                    "filesz": p[4],
                    "memsz": p[5],
                    "flags": p[6],
                    "align": p[7],
                }
            )

        self.module_info_seg = self.e_entry >> 30
        self.module_info_offset = self.e_entry & 0x3FFFFFFF
        if self.module_info_seg >= len(self.phdrs):
            raise CleanerError(
                f"{path}: module info segment {self.module_info_seg} out of range"
            )

        seg = self.phdrs[self.module_info_seg]
        self.module_info_file = (
            self.header_len + seg["offset"] + self.module_info_offset
        )
        if self.module_info_file + MODULE_INFO_SIZE > len(data):
            raise CleanerError(f"{path}: module info out of range")

        mi = struct.unpack_from(MODULE_INFO_FMT, data, self.module_info_file)
        (
            self.attrs,
            self.mod_version,
            self.name_raw,
            self.mod_type,
            self.gp_value,
            self.export_top,
            self.export_end,
            self.import_top,
            self.import_end,
            self.module_nid,
            self.tls_start,
            self.tls_filesz,
            self.tls_memsz,
            self.module_start,
            self.module_stop,
            self.exidx_top,
            self.exidx_end,
            self.extab_top,
            self.extab_end,
        ) = mi

        self.name = self.name_raw.split(b"\0")[0].decode("latin1", "replace")
        self.module_info_vaddr = seg["vaddr"] + self.module_info_offset

    # ------------------------------------------------------------------
    # address helpers
    # ------------------------------------------------------------------

    def segment_for_vaddr(self, vaddr):
        for seg in self.phdrs:
            if (
                seg["type"] == PT_LOAD
                and seg["vaddr"] <= vaddr < seg["vaddr"] + seg["memsz"]
            ):
                return seg["index"]
        return None

    def vaddr_to_file(self, seg_index, vaddr):
        seg = self.phdrs[seg_index]
        return self.header_len + seg["offset"] + (vaddr - seg["vaddr"])

    def read_string_at_vaddr(self, vaddr, max_len=256):
        seg_index = self.segment_for_vaddr(vaddr)
        if seg_index is None:
            return None
        off = self.vaddr_to_file(seg_index, vaddr)
        if off < 0 or off >= len(self.data):
            return None
        end = self.data.find(b"\0", off, min(off + max_len, len(self.data)))
        if end < 0:
            return None
        return self.data[off:end].decode("latin1", "replace")

    def _u32_vaddr(self, vaddr):
        seg_index = self.segment_for_vaddr(vaddr)
        if seg_index is None:
            return None
        off = self.vaddr_to_file(seg_index, vaddr)
        if off < 0 or off + 4 > len(self.data):
            return None
        return struct.unpack_from("<I", self.data, off)[0]

    def _u32_table(self, vaddr, count):
        seg_index = self.segment_for_vaddr(vaddr)
        if seg_index is None:
            raise CleanerError(f"{self.path}: table 0x{vaddr:08x} is outside segments")
        off = self.vaddr_to_file(seg_index, vaddr)
        size = count * 4
        if off < 0 or off + size > len(self.data):
            raise CleanerError(f"{self.path}: table 0x{vaddr:08x} is out of range")
        return list(struct.unpack_from("<%dI" % count, self.data, off)), off

    def read_imports(self):
        """Return the library names in the module info import table."""
        return [entry["lib"] for entry in self.read_import_tables()]

    def read_import_tables(self):
        """Parse function imports: library name, NIDs, stub slots and table file offset."""
        seg = self.phdrs[self.module_info_seg]
        base = self.header_len + seg["offset"]
        off = self.import_top
        end = self.import_end
        tables = []
        while off < end:
            pos = base + off
            if pos < 0 or pos + 0x24 > len(self.data):
                raise CleanerError(
                    f"{self.path}: import entry at segment offset 0x{off:x} is out of range"
                )
            size = self.data[pos]
            if size == 0:
                break
            if size == 0x34:
                libname = struct.unpack_from("<I", self.data, pos + 0x14)[0]
                nidt = struct.unpack_from("<I", self.data, pos + 0x1C)[0]
                entt = struct.unpack_from("<I", self.data, pos + 0x20)[0]
            elif size == 0x24:
                libname = struct.unpack_from("<I", self.data, pos + 0x10)[0]
                nidt = struct.unpack_from("<I", self.data, pos + 0x14)[0]
                entt = struct.unpack_from("<I", self.data, pos + 0x18)[0]
            else:
                raise CleanerError(
                    f"{self.path}: unknown import entry size 0x{size:x} "
                    f"at segment offset 0x{off:x}"
                )
            if pos + size > len(self.data):
                raise CleanerError(
                    f"{self.path}: import entry at segment offset 0x{off:x} is truncated"
                )
            lib = self.read_string_at_vaddr(libname) if libname else None
            nf = struct.unpack_from("<H", self.data, pos + 6)[0]
            if nf:
                if not nidt or not entt:
                    raise CleanerError(
                        f"{self.path}: import table 0x{off:x} has functions without tables"
                    )
                nids, _ = self._u32_table(nidt, nf)
                entries, entry_table_file = self._u32_table(entt, nf)
            else:
                nids, entries, entry_table_file = [], [], None
            tables.append(
                {
                    "lib": lib or "",
                    "nids": nids,
                    "entries": entries,
                    "entry_table_file": entry_table_file,
                    "nid_table_vaddr": nidt,
                    "entry_table_vaddr": entt,
                }
            )
            off += size
        return tables

    def hook_thunk_target(self, vaddr):
        """Return the hook-table target if vaddr holds a Vitamin ARM thunk.

        The injected stub has the form:
            movw ip, #lo
            movt ip, #hi
            ldr  ip, [ip]
            bx   ip
        Any register can be used by the encoding. Only the exact four-word
        pattern is accepted.
        """
        if vaddr & 3:
            return None
        seg_index = self.segment_for_vaddr(vaddr)
        if seg_index is None or not is_exec_segment(self.phdrs[seg_index]):
            return None
        off = self.vaddr_to_file(seg_index, vaddr)
        if off < 0 or off + IMPORT_STUB_SIZE > len(self.data):
            return None
        w0, w1, w2, w3 = struct.unpack_from("<4I", self.data, off)
        if (w0 & 0xFFF00000) != 0xE3000000:
            return None
        if (w1 & 0xFFF00000) != 0xE3400000:
            return None
        rt = (w0 >> 12) & 0xF
        if ((w1 >> 12) & 0xF) != rt:
            return None
        lo = ((w0 >> 16) & 0xF) << 12 | (w0 & 0xFFF)
        hi = ((w1 >> 16) & 0xF) << 12 | (w1 & 0xFFF)
        target = (hi << 16) | lo
        if w2 != (0xE5900000 | (rt << 16) | (rt << 12)):
            return None
        if w3 != (0xE12FFF10 | rt):
            return None
        if self.segment_for_vaddr(target) is None:
            return None
        return target

    def find_hook_restorations(self):
        """Find Vitamin-hooked imports that must be pointed back at their stub slots.

        Vitamin overwrites an imported function's 16-byte stub slot with an
        indirect ARM thunk and redirects the import table entry to a shared
        dead stub so the ELF loader does not overwrite it. The original slot
        is recovered from the surrounding contiguous 16-byte stub layout.
        """
        from collections import Counter

        tables = self.read_import_tables()
        counts = Counter(
            target
            for table in tables
            for target in table["entries"]
        )
        plans = []
        planned_slots = set()

        def add_plan(table, index, old_entry, slot, hook_target, direct):
            if slot in planned_slots:
                raise CleanerError(
                    f"{self.path}: two hooked imports resolve to the same stub "
                    f"slot 0x{slot:08x}"
                )
            planned_slots.add(slot)
            plans.append(
                {
                    "lib": table["lib"],
                    "index": index,
                    "nid": table["nids"][index],
                    "old_entry": old_entry,
                    "new_entry": slot,
                    "slot": slot,
                    "hook_target": hook_target,
                    "direct": direct,
                    "entry_file": table["entry_table_file"] + index * 4,
                }
            )

        for table in tables:
            nids = table["nids"]
            entries = table["entries"]
            for i, (nid, _target) in enumerate(zip(nids, entries)):
                target = entries[i]
                hook_target = self.hook_thunk_target(target)
                if hook_target is not None:
                    add_plan(table, i, target, target, hook_target, True)
                    continue
                if counts[target] <= 1:
                    continue

                left = None
                right = None
                for j in range(i - 1, -1, -1):
                    t = entries[j]
                    if counts[t] == 1 and self.hook_thunk_target(t) is None:
                        left = (t + (i - j) * IMPORT_STUB_SIZE) & 0xFFFFFFFF
                        break
                for j in range(i + 1, len(entries)):
                    t = entries[j]
                    if counts[t] == 1 and self.hook_thunk_target(t) is None:
                        right = (t - (j - i) * IMPORT_STUB_SIZE) & 0xFFFFFFFF
                        break
                candidates = [x for x in (left, right) if x is not None]
                if not candidates:
                    continue
                if len(set(candidates)) > 1:
                    thunk_candidates = [
                        x for x in set(candidates)
                        if self.hook_thunk_target(x) is not None
                    ]
                    if len(thunk_candidates) != 1:
                        raise CleanerError(
                            f"{self.path}: cannot resolve original stub slot for "
                            f"{table['lib']} import {i} (NID 0x{nid:08x})"
                        )
                    expected = thunk_candidates[0]
                else:
                    expected = candidates[0]
                hook_target = self.hook_thunk_target(expected)
                if hook_target is None:
                    continue
                add_plan(table, i, target, expected, hook_target, False)
        return tables, plans

    def module_start_exports(self):
        """Return NID_MODULE_START export entries as dicts with file offsets."""
        seg = self.phdrs[self.module_info_seg]
        base = self.header_len + seg["offset"]
        off = self.export_top
        end = self.export_end
        out = []
        while off < end:
            pos = base + off
            if pos < 0 or pos + 0x20 > len(self.data):
                raise CleanerError(
                    f"{self.path}: export record at segment offset 0x{off:x} is out of range"
                )
            size = self.data[pos]
            if size == 0:
                break
            if size < 0x20 or pos + size > len(self.data):
                raise CleanerError(
                    f"{self.path}: malformed export record at segment offset 0x{off:x}"
                )
            nf = struct.unpack_from("<H", self.data, pos + 6)[0]
            libname = struct.unpack_from("<I", self.data, pos + 20)[0]
            nidt = struct.unpack_from("<I", self.data, pos + 24)[0]
            entt = struct.unpack_from("<I", self.data, pos + 28)[0]
            lib = self.read_string_at_vaddr(libname) if libname else "(main)"
            if nf and nidt and entt:
                nids, _ = self._u32_table(nidt, nf)
                entries, entry_table_file = self._u32_table(entt, nf)
                for i, (nid, value) in enumerate(zip(nids, entries)):
                    if nid == NID_MODULE_START:
                        out.append(
                            {
                                "lib": lib or "(main)",
                                "index": i,
                                "value": value,
                                "file_off": entry_table_file + i * 4,
                            }
                        )
            off += size
        return out

    def patched_bytes(self, new_module_start):
        patched = bytearray(self.data)
        struct.pack_into(
            "<I", patched, self.module_info_file + MODULE_START_OFF, new_module_start
        )
        seg = self.phdrs[self.module_info_seg]
        new_entry_vaddr = (seg["vaddr"] + new_module_start) & 0xFFFFFFFF

        for export in self.module_start_exports():
            struct.pack_into("<I", patched, export["file_off"], new_entry_vaddr)

        _tables, plans = self.find_hook_restorations()
        for plan in plans:
            if plan["new_entry"] != plan["old_entry"]:
                struct.pack_into(
                    "<I", patched, plan["entry_file"], plan["new_entry"]
                )
            slot_seg = self.segment_for_vaddr(plan["slot"])
            slot_file = self.vaddr_to_file(slot_seg, plan["slot"])
            if slot_file < 0 or slot_file + IMPORT_STUB_SIZE > len(patched):
                raise CleanerError(
                    f"{self.path}: hook stub slot 0x{plan['slot']:08x} is out of range"
                )
            patched[slot_file : slot_file + IMPORT_STUB_SIZE] = DEFAULT_IMPORT_STUB
        return bytes(patched)

    # ------------------------------------------------------------------
    # Vitamin stub detection
    # ------------------------------------------------------------------

    def scan_thumb_literals(self, base_vaddr, base_file, max_bytes=0x100):
        """Find 16-bit Thumb `ldr Rt, [pc, #imm]` literals in a stub."""
        literals = []
        off = base_file
        end = min(base_file + max_bytes, len(self.data))
        while off + 2 <= end:
            hw = struct.unpack_from("<H", self.data, off)[0]
            if (hw & 0xF800) == 0x4800:  # LDR (literal), T1
                rt = (hw >> 8) & 7
                imm = (hw & 0xFF) * 4
                instr_vaddr = base_vaddr + (off - base_file)
                lit_vaddr = ((instr_vaddr + 4) & ~3) + imm
                seg_index = self.segment_for_vaddr(lit_vaddr)
                if seg_index is not None:
                    lit_file = self.vaddr_to_file(seg_index, lit_vaddr)
                    if 0 <= lit_file and lit_file + 4 <= len(self.data):
                        value = struct.unpack_from("<I", self.data, lit_file)[0]
                        literals.append(
                            {
                                "instr_off": off - base_file,
                                "instr_vaddr": instr_vaddr,
                                "rt": rt,
                                "lit_vaddr": lit_vaddr,
                                "value": value,
                                "seg": seg_index,
                            }
                        )
            # Advance by the instruction length. Thumb-2 32-bit encodings
            # start with 11101, 11110 or 11111 in bits 15..11.
            if (hw & 0xF800) >= 0xE800:
                off += 4
            else:
                off += 2
        return literals

    def is_steroid_string(self, vaddr):
        s = self.read_string_at_vaddr(vaddr)
        return bool(s and "steroid" in s.lower() and "suprx" in s.lower())

    def find_vitamin_stub(self):
        """Return a dict describing the Vitamin loader, or None."""
        if self.module_start in (0, 0xFFFFFFFF):
            return None

        seg = self.phdrs[self.module_info_seg]
        if not is_exec_segment(seg):
            return None

        stub_vaddr = seg["vaddr"] + self.module_start
        stub_file = self.header_len + seg["offset"] + self.module_start
        if stub_file + 4 > len(self.data):
            return None

        literals = self.scan_thumb_literals(stub_vaddr, stub_file, 0x100)
        string_literals = [
            lit for lit in literals if self.is_steroid_string(lit["value"])
        ]
        if not string_literals:
            return None

        # The literal pool starts at the first literal address. Only treat
        # instructions before that as code, so literal-pool data cannot
        # produce false candidates.
        pool_start = min(lit["lit_vaddr"] for lit in literals) - stub_vaddr
        code_literals = [lit for lit in literals if lit["instr_off"] < pool_start]

        entry_literals = []
        for lit in code_literals:
            value = lit["value"]
            if value & 1:
                target = value & ~1
                target_seg = self.segment_for_vaddr(target)
                if target_seg is not None and is_exec_segment(
                    self.phdrs[target_seg]
                ):
                    if not (stub_vaddr <= target < stub_vaddr + 0x100):
                        entry_literals.append(lit)

        entry_literals.sort(key=lambda x: x["instr_off"], reverse=True)
        entry = entry_literals[0] if entry_literals else None

        return {
            "stub_vaddr": stub_vaddr,
            "stub_file": stub_file,
            "string_literals": string_literals,
            "entry_literals": entry_literals,
            "entry": entry,
        }

    def describe(self):
        lines = []
        for seg in self.phdrs:
            lines.append(
                "  seg {index}: type {type} vaddr 0x{vaddr:08x} "
                "filesz 0x{filesz:x} memsz 0x{memsz:x} flags {flags}".format(**seg)
            )
        return "\n".join(lines)


# ----------------------------------------------------------------------
# archive helpers
# ----------------------------------------------------------------------


def find_eboot(zf):
    names = [n for n in zf.namelist() if not n.endswith("/")]
    candidates = [n for n in names if n.rsplit("/", 1)[-1] == "eboot.bin"]
    if not candidates:
        candidates = [
            n for n in names if n.rsplit("/", 1)[-1].lower() == "eboot.bin"
        ]
    if not candidates:
        raise CleanerError("no eboot.bin found in archive")
    candidates.sort(key=lambda n: (n.count("/"), len(n)))
    return candidates[0]


def find_steroid_entries(zf):
    return [
        n
        for n in zf.namelist()
        if n.lower().endswith(STEROID_SUFFIX) and not n.endswith("/")
    ]


def analyze(zf):
    eboot_path = find_eboot(zf)
    eboot_data = zf.read(eboot_path)
    info = SelfInfo(eboot_data, eboot_path)
    stub = info.find_vitamin_stub()
    steroid_entries = find_steroid_entries(zf)
    return eboot_path, eboot_data, info, stub, steroid_entries


class Progress:
    """Single-line progress output on a terminal; silent when piped."""

    def __init__(self, total, enabled):
        self.total = max(total, 1)
        self.enabled = enabled and sys.stdout.isatty()
        self.done = 0
        self.step = 5
        self.next_mark = self.step
        self.active = False

    def add(self, n):
        if not self.enabled:
            return
        self.done += n
        pct = min(100, self.done * 100 // self.total)
        if pct >= self.next_mark:
            self.next_mark = (pct // self.step + 1) * self.step
            self.active = True
            sys.stdout.write(f"\r  packing {pct:3d}%")
            sys.stdout.flush()

    def finish(self):
        if self.active:
            sys.stdout.write("\r" + " " * 24 + "\r")
            sys.stdout.flush()


def clean(input_path, output_path, dry_run=False, verbose=False, entry_override=None):
    if not os.path.exists(input_path):
        raise CleanerError(f"input does not exist: {input_path}")
    if not zipfile.is_zipfile(input_path):
        raise CleanerError(f"not a zip/VPK archive: {input_path}")
    if os.path.abspath(input_path) == os.path.abspath(output_path):
        raise CleanerError("output path must differ from input path")

    in_size = os.path.getsize(input_path)
    in_hash = sha256_file(input_path)

    print(f"Input : {input_path}")
    print(f"        {in_size:,} bytes  sha256 {in_hash}")

    with zipfile.ZipFile(input_path, "r") as zin:
        eboot_path, eboot_data, info, stub, steroid_entries = analyze(zin)
        print(f"Eboot : {eboot_path} ({len(eboot_data):,} bytes)")
        print(
            f"SELF  : version {info.version}, ELF type 0x{info.e_type:04x}, "
            f"{info.e_phnum} segments"
        )
        if verbose:
            print(info.describe())
        print(
            f"Module: {info.name!r} (nid 0x{info.module_nid:08x}, "
            f"type 0x{info.mod_type:02x})"
        )
        print(
            f"module_start: 0x{info.module_start:08x} "
            f"(segment {info.module_info_seg}, offset 0x{info.module_info_offset:x})"
        )

        if stub is None:
            if entry_override is not None:
                raise CleanerError(
                    "no Vitamin loader stub found, so there is nothing to repoint; "
                    "--entry only applies to dumps with a stub"
                )
            if not steroid_entries:
                print("Status: no Vitamin stub and no steroid.suprx - already clean.")
                print("        nothing written.")
                return 0
            raise CleanerError(
                "steroid.suprx is present but the Vitamin loader stub was not found; "
                "refusing to guess at an unknown layout"
            )

        seg = info.phdrs[info.module_info_seg]

        if entry_override is not None:
            entry_vaddr = entry_override
            print(f"Entry : 0x{entry_vaddr:08x} (manual override)")
        else:
            entry = stub["entry"]
            if entry is None:
                raise CleanerError(
                    "Vitamin stub found, but the real entry literal could not be "
                    "located; re-run with --entry <address> if you know it"
                )
            entry_vaddr = entry["value"]
            print(
                f"Stub  : 0x{stub['stub_vaddr']:08x} "
                f"(string @ 0x{stub['string_literals'][0]['value']:08x})"
            )
            if verbose:
                for lit in stub["entry_literals"]:
                    print(
                        f"        candidate 0x{lit['value']:08x} "
                        f"from literal 0x{lit['lit_vaddr']:08x}"
                    )
            print(
                f"Entry : 0x{entry_vaddr:08x} -> module_start 0x"
                f"{entry_vaddr - seg['vaddr']:08x}"
            )

        target = entry_vaddr & ~1
        target_seg = info.segment_for_vaddr(target)
        if target_seg is None:
            raise CleanerError(
                f"real entry 0x{entry_vaddr:08x} is not inside any segment"
            )
        if not is_exec_segment(info.phdrs[target_seg]):
            raise CleanerError(
                f"real entry 0x{entry_vaddr:08x} is not in an executable segment"
            )
        if not entry_vaddr & 1:
            print(
                "Warning: entry address is even, so it will run in ARM mode; "
                "Vita code entry points are normally Thumb (odd).",
                file=sys.stderr,
            )
        entry_file = info.vaddr_to_file(target_seg, target)
        if entry_file + 4 <= len(info.data):
            if info.data[entry_file : entry_file + 4] == b"\0\0\0\0":
                print(
                    "Warning: the bytes at the chosen entry are all zero.",
                    file=sys.stderr,
                )

        new_module_start = entry_vaddr - seg["vaddr"]
        if not (0 <= new_module_start < seg["memsz"]):
            raise CleanerError(
                f"real entry 0x{entry_vaddr:08x} is outside the module info segment"
            )

        imports = info.read_imports()
        print(f"Imports: {len(imports)} libraries")
        if any("steroid" in name.lower() for name in imports):
            raise CleanerError("eboot imports steroid; refusing to patch")

        patched = info.patched_bytes(new_module_start)
        check = SelfInfo(patched, eboot_path)
        if check.module_start != new_module_start:
            raise CleanerError("patch verification failed")
        if check.find_vitamin_stub() is not None:
            raise CleanerError("patched eboot still detects a Vitamin stub")
        _check_tables, check_plans = check.find_hook_restorations()
        if check_plans:
            raise CleanerError(
                f"patched eboot still has {len(check_plans)} Vitamin hook redirect(s)"
            )

        print(f"Remove : {len(steroid_entries)} steroid entr(y/ies)")
        for n in steroid_entries:
            print(f"         {n}")

        if dry_run:
            print("Status: dry run - no output written.")
            return 0

        out_dir = os.path.dirname(os.path.abspath(output_path))
        os.makedirs(out_dir, exist_ok=True)

        entries = [zi for zi in zin.infolist() if not zi.filename.endswith("/")]
        kept = [zi for zi in entries if zi.filename not in steroid_entries]
        total = sum(zi.file_size for zi in kept)
        total += max(0, len(patched) - len(eboot_data))
        progress = Progress(total, enabled=not verbose)

        tmp_output = output_path + ".tmp"
        try:
            with zipfile.ZipFile(
                tmp_output, "w", zipfile.ZIP_DEFLATED, compresslevel=9
            ) as zout:
                for zinfo in kept:
                    name = zinfo.filename
                    if name == eboot_path:
                        zout.writestr(zinfo, patched)
                        progress.add(len(patched))
                    else:
                        zinfo.compress_type = zipfile.ZIP_DEFLATED
                        with zin.open(zinfo) as src, zout.open(zinfo, "w") as dst:
                            while True:
                                chunk = src.read(1024 * 1024)
                                if not chunk:
                                    break
                                dst.write(chunk)
                                progress.add(len(chunk))
            progress.finish()
            os.replace(tmp_output, output_path)
        except BaseException:
            progress.finish()
            try:
                os.unlink(tmp_output)
            except OSError:
                pass
            raise

    # ------------------------------------------------------------------
    # validate output
    # ------------------------------------------------------------------
    with zipfile.ZipFile(output_path, "r") as zout:
        bad = zout.testzip()
        if bad is not None:
            raise CleanerError(f"output zip CRC failed at {bad}")
        names = zout.namelist()
        if any(n.lower().endswith(STEROID_SUFFIX) for n in names):
            raise CleanerError("output still contains steroid.suprx")
        if len(names) != len(kept):
            raise CleanerError(
                f"output has {len(names)} files, expected {len(kept)}"
            )
        out_eboot = zout.read(eboot_path)
        out_info = SelfInfo(out_eboot, eboot_path)
        if out_info.module_start != new_module_start:
            raise CleanerError("output module_start does not match the patch")
        if out_info.find_vitamin_stub() is not None:
            raise CleanerError("output eboot still has a Vitamin stub")
        _out_tables, out_plans = out_info.find_hook_restorations()
        if out_plans:
            raise CleanerError(
                f"output eboot still has {len(out_plans)} Vitamin hook redirect(s)"
            )

    out_size = os.path.getsize(output_path)
    out_hash = sha256_file(output_path)
    print(f"Output: {output_path}")
    print(f"        {out_size:,} bytes  sha256 {out_hash}")
    print(
        f"Status: cleaned ({len(names)} files, "
        f"{len(steroid_entries)} removed, CRC OK)"
    )
    return 0


def parse_address(text):
    text = text.strip()
    try:
        if text.lower().startswith("0x"):
            return int(text, 16)
        return int(text, 16) if any(c in "abcdefABCDEF" for c in text) else int(text)
    except ValueError:
        raise argparse.ArgumentTypeError(f"invalid address: {text!r}")


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Remove the Vitamin loader from a PS Vita VPK/zip dump.",
        epilog=(
            "Only decrypted Vitamin dumps are handled. The output is a "
            "de-Vitaminized decrypted dump, not a NoNpDrm dump."
        ),
    )
    parser.add_argument("input", help="input .vpk or .zip")
    parser.add_argument(
        "-o", "--output", help="output .vpk/.zip (default: <input>-clean.vpk)"
    )
    parser.add_argument(
        "--dry-run", action="store_true", help="analyze only; write nothing"
    )
    parser.add_argument(
        "--entry",
        type=parse_address,
        metavar="ADDR",
        help="force the real entry address (e.g. 0x8115393d) when detection fails",
    )
    parser.add_argument("-v", "--verbose", action="store_true", help="more detail")
    parser.add_argument("--version", action="version", version=__version__)
    args = parser.parse_args(argv)

    if args.output:
        output = args.output
    else:
        root, _ = os.path.splitext(args.input)
        output = root + "-clean.vpk"

    try:
        return clean(
            args.input,
            output,
            dry_run=args.dry_run,
            verbose=args.verbose,
            entry_override=args.entry,
        )
    except CleanerError as exc:
        sys.stdout.flush()
        print(f"error: {exc}", file=sys.stderr)
        return 1
    except zipfile.BadZipFile as exc:
        sys.stdout.flush()
        print(f"error: corrupt or unreadable zip/VPK: {exc}", file=sys.stderr)
        return 1
    except (OSError, struct.error) as exc:
        sys.stdout.flush()
        print(f"error: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())

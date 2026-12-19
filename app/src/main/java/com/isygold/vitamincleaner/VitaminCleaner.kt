package com.isygold.vitamincleaner

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class CleanerException(message: String) : Exception(message)

class CancelledException : Exception("Cancelled")

/**
 * A file from a companion folder (the `_ftp` half of a split release).
 * [open] is called on the IO thread to stream the file into the output VPK.
 */
class CompanionFile(
    val path: String,
    val size: Long,
    val open: () -> InputStream,
)

/** Little-endian readers for the SELF/ELF structures. */
private object Le {
    fun u8(b: ByteArray, off: Int): Int = b[off].toInt() and 0xFF

    fun u16(b: ByteArray, off: Int): Int = u8(b, off) or (u8(b, off + 1) shl 8)

    fun u32(b: ByteArray, off: Int): Long =
        u16(b, off).toLong() or (u16(b, off + 2).toLong() shl 16)

    fun putU32(b: ByteArray, off: Int, v: Long) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
        b[off + 2] = ((v ushr 16) and 0xFF).toByte()
        b[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    fun i64(b: ByteArray, off: Int): Long = u32(b, off) or (u32(b, off + 4) shl 32)
}

/**
 * Minimal SELF/ELF parser plus the Vitamin loader detector.
 *
 * Detection is pattern based: the stub is located through
 * module_info.module_start, its Thumb `ldr Rt, [pc, #imm]` literals are
 * resolved, and the loader is confirmed by a literal pointing at a string
 * that contains both "steroid" and "suprx".
 */
class SelfInfo(val data: ByteArray, val path: String) {

    data class Phdr(
        val index: Int,
        val type: Long,
        val offset: Long,
        val vaddr: Long,
        val filesz: Long,
        val memsz: Long,
        val flags: Long,
    )

    data class Literal(
        val instrOff: Long,
        val instrVaddr: Long,
        val rt: Int,
        val litVaddr: Long,
        val value: Long,
    )

    data class Stub(
        val stubVaddr: Long,
        val stringVaddr: Long,
        val entryVaddr: Long?,
        val candidates: List<Literal>,
    )

    data class ImportTable(
        val lib: String,
        val nids: List<Long>,
        val entries: List<Long>,
        val entryTableFile: Long,
    )

    data class HookRestoration(
        val lib: String,
        val index: Int,
        val nid: Long,
        val oldEntry: Long,
        val newEntry: Long,
        val slot: Long,
        val hookTarget: Long,
        val direct: Boolean,
        val entryFile: Long,
    )

    data class ModuleStartExport(
        val lib: String,
        val index: Int,
        val value: Long,
        val fileOff: Long,
    )

    data class ExportEntry(
        val lib: String,
        val nid: Long,
        val index: Int,
        val value: Long,
        val fileOff: Long,
    )

    val headerLen: Long
    val elfOffset: Long
    val phdrOffset: Long
    val eType: Int
    val eEntry: Long
    val phdrs: List<Phdr>

    val moduleInfoSeg: Int
    val moduleInfoOffset: Long
    val moduleInfoFile: Long

    val moduleName: String
    val moduleNid: Long
    val moduleStart: Long
    val exportTop: Long
    val exportEnd: Long
    val importTop: Long
    val importEnd: Long

    init {
        if (data.size < 0x100) {
            throw CleanerException("$path: file is too small to be a SELF")
        }
        val magic = Le.u32(data, 0)
        if (magic != SELF_MAGIC) {
            throw CleanerException("$path: not a SELF (magic 0x%08x)".format(magic))
        }

        headerLen = Le.i64(data, 0x10)
        elfOffset = Le.i64(data, 0x40)
        phdrOffset = Le.i64(data, 0x48)

        if (elfOffset + 52 > data.size) {
            throw CleanerException("$path: ELF header offset out of range")
        }
        val e = elfOffset.toInt()
        eType = Le.u16(data, e + 16)
        eEntry = Le.u32(data, e + 24)
        val ePhnum = Le.u16(data, e + 44)

        if (eType != ET_SCE_EXEC && eType != ET_SCE_RELEXEC) {
            throw CleanerException("$path: unsupported ELF type 0x%04x".format(eType))
        }
        if (ePhnum <= 0 || ePhnum > 16) {
            throw CleanerException("$path: unreasonable e_phnum $ePhnum")
        }

        val segs = ArrayList<Phdr>(ePhnum)
        for (i in 0 until ePhnum) {
            val off = phdrOffset + i * 32L
            if (off + 32 > data.size) {
                throw CleanerException("$path: program header $i out of range")
            }
            val o = off.toInt()
            segs.add(
                Phdr(
                    index = i,
                    type = Le.u32(data, o),
                    offset = Le.u32(data, o + 4),
                    vaddr = Le.u32(data, o + 8),
                    filesz = Le.u32(data, o + 16),
                    memsz = Le.u32(data, o + 20),
                    flags = Le.u32(data, o + 24),
                )
            )
        }
        phdrs = segs

        moduleInfoSeg = (eEntry ushr 30).toInt()
        moduleInfoOffset = eEntry and 0x3FFFFFFFL
        if (moduleInfoSeg >= phdrs.size) {
            throw CleanerException("$path: module info segment $moduleInfoSeg out of range")
        }

        val seg = phdrs[moduleInfoSeg]
        moduleInfoFile = headerLen + seg.offset + moduleInfoOffset
        if (moduleInfoFile + MODULE_INFO_SIZE > data.size) {
            throw CleanerException("$path: module info out of range")
        }

        val mi = moduleInfoFile.toInt()
        moduleName = readName(mi + 4)
        moduleNid = Le.u32(data, mi + 52)
        exportTop = Le.u32(data, mi + 36)
        exportEnd = Le.u32(data, mi + 40)
        importTop = Le.u32(data, mi + 44)
        importEnd = Le.u32(data, mi + 48)
        moduleStart = Le.u32(data, mi + MODULE_START_OFF)
    }

    private fun readName(off: Int): String {
        var end = off
        while (end < off + 27 && data[end] != 0.toByte()) end++
        return String(data, off, end - off, Charsets.ISO_8859_1)
    }

    fun segmentForVaddr(vaddr: Long): Int? {
        for (seg in phdrs) {
            if (seg.type == PT_LOAD && vaddr >= seg.vaddr && vaddr < seg.vaddr + seg.memsz) {
                return seg.index
            }
        }
        return null
    }

    fun vaddrToFile(segIndex: Int, vaddr: Long): Long {
        val seg = phdrs[segIndex]
        return headerLen + seg.offset + (vaddr - seg.vaddr)
    }

    fun readStringAtVaddr(vaddr: Long, maxLen: Int = 256): String? {
        val segIndex = segmentForVaddr(vaddr) ?: return null
        val off = vaddrToFile(segIndex, vaddr)
        if (off < 0 || off >= data.size) return null
        val start = off.toInt()
        val limit = minOf(data.size, start + maxLen)
        var i = start
        while (i < limit && data[i] != 0.toByte()) i++
        if (i >= limit) return null
        return String(data, start, i - start, Charsets.ISO_8859_1)
    }

    private fun u32Table(vaddr: Long, count: Int): Pair<List<Long>, Long> {
        val segIndex = segmentForVaddr(vaddr)
            ?: throw CleanerException("$path: table 0x%08x is outside segments".format(vaddr))
        val off = vaddrToFile(segIndex, vaddr)
        val size = count.toLong() * 4L
        if (off < 0 || off + size > data.size) {
            throw CleanerException("$path: table 0x%08x is out of range".format(vaddr))
        }
        val values = ArrayList<Long>(count)
        var pos = off.toInt()
        for (i in 0 until count) {
            values.add(Le.u32(data, pos))
            pos += 4
        }
        return values to off
    }

    fun readImportTables(): List<ImportTable> {
        val seg = phdrs[moduleInfoSeg]
        val base = headerLen + seg.offset
        var off = importTop
        val tables = ArrayList<ImportTable>()
        while (off < importEnd) {
            val pos = base + off
            if (pos < 0 || pos + 0x24 > data.size) {
                throw CleanerException(
                    "$path: import entry at segment offset 0x%x is out of range".format(off)
                )
            }
            val p = pos.toInt()
            val size = Le.u8(data, p)
            if (size == 0) break
            val libname: Long
            val nidt: Long
            val entt: Long
            when (size) {
                0x34 -> {
                    libname = Le.u32(data, p + 0x14)
                    nidt = Le.u32(data, p + 0x1C)
                    entt = Le.u32(data, p + 0x20)
                }
                0x24 -> {
                    libname = Le.u32(data, p + 0x10)
                    nidt = Le.u32(data, p + 0x14)
                    entt = Le.u32(data, p + 0x18)
                }
                else -> throw CleanerException(
                    "$path: unknown import entry size 0x%x at segment offset 0x%x"
                        .format(size, off)
                )
            }
            if (pos + size > data.size) {
                throw CleanerException(
                    "$path: import entry at segment offset 0x%x is truncated".format(off)
                )
            }
            val lib = if (libname != 0L) readStringAtVaddr(libname) else null
            val nf = Le.u16(data, p + 6)
            if (nf > 0) {
                if (nidt == 0L || entt == 0L) {
                    throw CleanerException(
                        "$path: import table 0x%x has functions without tables".format(off)
                    )
                }
                val (nids, _) = u32Table(nidt, nf)
                val (entries, entryFile) = u32Table(entt, nf)
                tables.add(ImportTable(lib ?: "", nids, entries, entryFile))
            } else {
                tables.add(ImportTable(lib ?: "", emptyList(), emptyList(), -1L))
            }
            off += size.toLong()
        }
        return tables
    }

    fun readImports(): List<String> =
        readImportTables().filter { it.lib.isNotEmpty() }.map { it.lib }

    fun hookThunkTarget(vaddr: Long): Long? {
        if ((vaddr and 3L) != 0L) return null
        val segIndex = segmentForVaddr(vaddr) ?: return null
        if ((phdrs[segIndex].flags and PF_X) == 0L) return null
        val off = vaddrToFile(segIndex, vaddr)
        if (off < 0 || off + IMPORT_STUB_SIZE.toLong() > data.size) return null
        val o = off.toInt()
        val w0 = Le.u32(data, o)
        val w1 = Le.u32(data, o + 4)
        val w2 = Le.u32(data, o + 8)
        val w3 = Le.u32(data, o + 12)
        if ((w0 and 0xFFF00000L) != 0xE3000000L) return null
        if ((w1 and 0xFFF00000L) != 0xE3400000L) return null
        val rt = (w0 ushr 12) and 0xFL
        if (((w1 ushr 12) and 0xFL) != rt) return null
        val lo = (((w0 ushr 16) and 0xFL) shl 12) or (w0 and 0xFFFL)
        val hi = (((w1 ushr 16) and 0xFL) shl 12) or (w1 and 0xFFFL)
        val target = (hi shl 16) or lo
        if (w2 != (0xE5900000L or (rt shl 16) or (rt shl 12))) return null
        if (w3 != (0xE12FFF10L or rt)) return null
        if (segmentForVaddr(target) == null) return null
        return target
    }

    fun findHookRestorations(): Pair<List<ImportTable>, List<HookRestoration>> {
        val tables = readImportTables()
        val counts = HashMap<Long, Int>()
        for (table in tables) {
            for (target in table.entries) {
                counts[target] = (counts[target] ?: 0) + 1
            }
        }
        val plans = ArrayList<HookRestoration>()
        val plannedSlots = HashSet<Long>()

        fun addPlan(
            table: ImportTable,
            index: Int,
            oldEntry: Long,
            slot: Long,
            hookTarget: Long,
            direct: Boolean,
        ) {
            if (!plannedSlots.add(slot)) {
                throw CleanerException(
                    "$path: two hooked imports resolve to the same stub slot 0x%08x"
                        .format(slot)
                )
            }
            plans.add(
                HookRestoration(
                    lib = table.lib,
                    index = index,
                    nid = table.nids[index],
                    oldEntry = oldEntry,
                    newEntry = slot,
                    slot = slot,
                    hookTarget = hookTarget,
                    direct = direct,
                    entryFile = table.entryTableFile + index.toLong() * 4L,
                )
            )
        }

        for (table in tables) {
            val nids = table.nids
            val entries = table.entries
            for (i in nids.indices) {
                val target = entries[i]
                val directHook = hookThunkTarget(target)
                if (directHook != null) {
                    addPlan(table, i, target, target, directHook, true)
                    continue
                }
                if ((counts[target] ?: 0) <= 1) continue

                var left: Long? = null
                var right: Long? = null
                for (j in i - 1 downTo 0) {
                    val t = entries[j]
                    if (counts[t] == 1 && hookThunkTarget(t) == null) {
                        left = (t + (i - j).toLong() * IMPORT_STUB_SIZE) and 0xFFFFFFFFL
                        break
                    }
                }
                for (j in i + 1 until entries.size) {
                    val t = entries[j]
                    if (counts[t] == 1 && hookThunkTarget(t) == null) {
                        right = (t - (j - i).toLong() * IMPORT_STUB_SIZE) and 0xFFFFFFFFL
                        break
                    }
                }
                val candidates = listOfNotNull(left, right).distinct()
                if (candidates.isEmpty()) continue
                val expected: Long
                if (candidates.size > 1) {
                    val thunkCandidates = candidates.filter { hookThunkTarget(it) != null }
                    if (thunkCandidates.size != 1) {
                        throw CleanerException(
                            "$path: cannot resolve original stub slot for ${table.lib} " +
                                "import $i (NID 0x%08x)".format(nids[i])
                        )
                    }
                    expected = thunkCandidates[0]
                } else {
                    expected = candidates[0]
                }
                val hook = hookThunkTarget(expected) ?: continue
                addPlan(table, i, target, expected, hook, false)
            }
        }
        return tables to plans
    }

    /**
     * Every export entry, not just `NID_MODULE_START`. Vitamin repoints the
     * main module_start export at its loader stub; some dumps also carry
     * additional exports aimed at the same stub. Matching on the value makes
     * the cleanup independent of the export's NID.
     */
    fun exportEntries(): List<ExportEntry> {
        val seg = phdrs[moduleInfoSeg]
        val base = headerLen + seg.offset
        val out = ArrayList<ExportEntry>()
        if (exportTop == exportEnd) return out
        if (exportTop > exportEnd || exportEnd > seg.memsz) {
            throw CleanerException(
                "$path: export table range 0x%x..0x%x is outside the module info segment"
                    .format(exportTop, exportEnd)
            )
        }
        var off = exportTop
        while (off < exportEnd) {
            val pos = base + off
            if (pos < 0 || pos + 0x20 > data.size) {
                throw CleanerException(
                    "$path: export record at segment offset 0x%x is out of range".format(off)
                )
            }
            val p = pos.toInt()
            val size = Le.u8(data, p)
            if (size == 0) break
            if (size < 0x20 || pos + size.toLong() > data.size) {
                throw CleanerException(
                    "$path: malformed export record at segment offset 0x%x".format(off)
                )
            }
            val nf = Le.u16(data, p + 6)
            val libname = Le.u32(data, p + 20)
            val nidt = Le.u32(data, p + 24)
            val entt = Le.u32(data, p + 28)
            val lib = if (libname != 0L) readStringAtVaddr(libname) else null
            if (nf > 0 && nidt != 0L && entt != 0L) {
                val (nids, _) = u32Table(nidt, nf)
                val (entries, entryFile) = u32Table(entt, nf)
                for (i in nids.indices) {
                    out.add(
                        ExportEntry(
                            lib = lib ?: "(main)",
                            nid = nids[i],
                            index = i,
                            value = entries[i],
                            fileOff = entryFile + i.toLong() * 4L,
                        )
                    )
                }
            }
            off += size.toLong()
        }
        return out
    }

    fun moduleStartExports(): List<ModuleStartExport> =
        exportEntries()
            .filter { it.nid == NID_MODULE_START }
            .map {
                ModuleStartExport(
                    lib = it.lib,
                    index = it.index,
                    value = it.value,
                    fileOff = it.fileOff,
                )
            }

    /** Exports whose target is [vaddr] (ARM) or its Thumb form. */
    fun exportsPointingTo(vaddr: Long): List<ExportEntry> {
        val thumb = (vaddr or 1L) and 0xFFFFFFFFL
        return exportEntries().filter { it.value == vaddr || it.value == thumb }
    }

    fun scanThumbLiterals(baseVaddr: Long, baseFile: Long, maxBytes: Int): List<Literal> {
        val out = ArrayList<Literal>()
        var off = baseFile
        val end = minOf(baseFile + maxBytes, data.size.toLong())
        while (off + 2 <= end) {
            val hw = Le.u16(data, off.toInt())
            if ((hw and 0xF800) == 0x4800) {
                val rt = (hw ushr 8) and 7
                val imm = (hw and 0xFF) * 4
                val instrVaddr = baseVaddr + (off - baseFile)
                val litVaddr = ((instrVaddr + 4) and 3L.inv()) + imm
                val segIndex = segmentForVaddr(litVaddr)
                if (segIndex != null) {
                    val litFile = vaddrToFile(segIndex, litVaddr)
                    if (litFile >= 0 && litFile + 4 <= data.size) {
                        out.add(
                            Literal(
                                instrOff = off - baseFile,
                                instrVaddr = instrVaddr,
                                rt = rt,
                                litVaddr = litVaddr,
                                value = Le.u32(data, litFile.toInt()),
                            )
                        )
                    }
                }
            }
            off += if ((hw and 0xF800) >= 0xE800) 4 else 2
        }
        return out
    }

    private fun isSteroidString(vaddr: Long): Boolean {
        val s = readStringAtVaddr(vaddr)?.lowercase() ?: return false
        return s.contains("steroid") && s.contains("suprx")
    }

    fun findVitaminStub(): Stub? {
        if (moduleStart == 0L || moduleStart == 0xFFFFFFFFL) return null

        val seg = phdrs[moduleInfoSeg]
        if ((seg.flags and PF_X) == 0L) return null

        val stubVaddr = seg.vaddr + moduleStart
        val stubFile = headerLen + seg.offset + moduleStart
        if (stubFile + 4 > data.size) return null

        val literals = scanThumbLiterals(stubVaddr, stubFile, 0x100)
        val stringLits = literals.filter { isSteroidString(it.value) }
        if (stringLits.isEmpty()) return null

        // Only instructions before the literal pool count as code.
        val poolStart = literals.minOf { it.litVaddr } - stubVaddr
        val codeLits = literals.filter { it.instrOff < poolStart }

        val candidates = codeLits.filter { lit ->
            val v = lit.value
            if ((v and 1L) == 0L) return@filter false
            val target = v and 1L.inv()
            val segIndex = segmentForVaddr(target) ?: return@filter false
            if ((phdrs[segIndex].flags and PF_X) == 0L) return@filter false
            !(target >= stubVaddr && target < stubVaddr + 0x100)
        }

        val entry = candidates.maxByOrNull { it.instrOff }
        return Stub(
            stubVaddr = stubVaddr,
            stringVaddr = stringLits.first().value,
            entryVaddr = entry?.value,
            candidates = candidates,
        )
    }

    fun patchedBytes(newModuleStart: Long): ByteArray {
        val copy = data.copyOf()
        Le.putU32(copy, (moduleInfoFile + MODULE_START_OFF).toInt(), newModuleStart)

        val seg = phdrs[moduleInfoSeg]
        val newEntryVaddr = (seg.vaddr + newModuleStart) and 0xFFFFFFFFL
        val oldStubVaddr = (seg.vaddr + moduleStart) and 0xFFFFFFFFL

        // Repoint both the named module_start export and any other export
        // that Vitamin redirected at the loader stub.
        val exportOffsets = LinkedHashSet<Long>()
        for (export in moduleStartExports()) exportOffsets.add(export.fileOff)
        for (export in exportsPointingTo(oldStubVaddr)) exportOffsets.add(export.fileOff)
        for (fileOff in exportOffsets) {
            if (fileOff < 0 || fileOff + 4 > copy.size) {
                throw CleanerException(
                    "$path: export entry at file offset 0x%x is out of range".format(fileOff)
                )
            }
            Le.putU32(copy, fileOff.toInt(), newEntryVaddr)
        }

        val (_, plans) = findHookRestorations()
        for (plan in plans) {
            if (plan.newEntry != plan.oldEntry) {
                Le.putU32(copy, plan.entryFile.toInt(), plan.newEntry)
            }
            val slotSeg = segmentForVaddr(plan.slot)
                ?: throw CleanerException(
                    "$path: hook stub slot 0x%08x is outside segments".format(plan.slot)
                )
            val slotFile = vaddrToFile(slotSeg, plan.slot)
            if (slotFile < 0 || slotFile + IMPORT_STUB_SIZE > copy.size) {
                throw CleanerException(
                    "$path: hook stub slot 0x%08x is out of range".format(plan.slot)
                )
            }
            DEFAULT_IMPORT_STUB.copyInto(copy, slotFile.toInt())
        }
        return copy
    }

    companion object {
        const val SELF_MAGIC = 0x00454353L
        const val PT_LOAD = 1L
        const val PF_X = 1L
        const val ET_SCE_EXEC = 0xFE00
        const val ET_SCE_RELEXEC = 0xFE01
        const val MODULE_START_OFF = 0x44
        const val MODULE_INFO_SIZE = 0x5C
        const val NID_MODULE_START = 0x935CD196L
        const val IMPORT_STUB_SIZE = 0x10
        val DEFAULT_IMPORT_STUB = byteArrayOf(
            0x00, 0x00, 0xE0.toByte(), 0xE3.toByte(),
            0x1E, 0xFF.toByte(), 0x2F, 0xE1.toByte(),
            0x00, 0x00, 0xA0.toByte(), 0xE1.toByte(),
            0x00, 0x00, 0x00, 0x00,
        )
    }
}

/**
 * Streams a VPK/zip, patches the eboot in place, drops steroid.suprx, and
 * writes a validated output archive.
 */
object VitaminCleaner {

    private const val STEROID_SUFFIX = "sce_module/steroid.suprx"

    data class Result(
        val file: File,
        val moduleName: String,
        val moduleStart: Long,
        val stubAddress: Long,
        val entryAddress: Long,
        val importCount: Int,
        val removedEntries: Int,
        val mergedFiles: Int,
        val fileCount: Int,
        val size: Long,
        val sha256: String,
    )

    sealed class Outcome {
        data class Cleaned(val result: Result) : Outcome()
        data class AlreadyClean(val moduleName: String, val moduleStart: Long) : Outcome()

        /** Installer-only VPK (eboot + sce_sys, no game data); needs its `_ftp` folder. */
        data class NeedsDataFolder(val moduleName: String, val entryAddress: Long) : Outcome()
    }

    fun clean(
        input: InputStream,
        workDir: File,
        onProgress: (Long) -> Unit,
        isCancelled: () -> Boolean,
        companion: List<CompanionFile> = emptyList(),
    ): Outcome {
        val temp = File.createTempFile("clean-", ".vpk", workDir)
        var mergedTemp: File? = null
        var keep = false
        try {
            var ebootName: String? = null
            var info: SelfInfo? = null
            var stub: SelfInfo.Stub? = null
            var newStart = 0L
            var removed = 0
            var files = 0
            var read = 0L
            var gameContent = false
            val seenNames = HashSet<String>()

            ZipInputStream(input.buffered(1 shl 20)).use { zis ->
                ZipOutputStream(temp.outputStream().buffered(1 shl 20)).use { zos ->
                    zos.setLevel(Deflater.DEFAULT_COMPRESSION)
                    while (true) {
                        if (isCancelled()) throw CancelledException()
                        val entry = zis.nextEntry ?: break
                        val name = entry.name
                        if (name.endsWith("/")) continue

                        val lower = name.lowercase()
                        if (lower.endsWith(STEROID_SUFFIX)) {
                            removed++
                            continue
                        }

                        if (lower.substringAfterLast('/') == "eboot.bin") {
                            if (ebootName != null) {
                                throw CleanerException("archive has more than one eboot.bin")
                            }
                            ebootName = name
                            val bytes = zis.readBytes()
                            read += bytes.size
                            onProgress(read)

                            val si = SelfInfo(bytes, name)
                            info = si
                            val found = si.findVitaminStub()
                            stub = found
                            var payload = bytes

                            if (found != null) {
                                val entryAddr = found.entryVaddr
                                    ?: throw CleanerException(
                                        "Vitamin stub found, but the real entry point could not be located"
                                    )
                                val seg = si.phdrs[si.moduleInfoSeg]
                                newStart = entryAddr - seg.vaddr
                                if (newStart < 0 || newStart >= seg.memsz) {
                                    throw CleanerException(
                                        "real entry 0x%08x is outside the module info segment".format(entryAddr)
                                    )
                                }
                                payload = si.patchedBytes(newStart)
                                verifyPatchedEboot(
                                    info = SelfInfo(payload, name),
                                    label = "patched eboot",
                                    newModuleStart = newStart,
                                    oldStubVaddr = found.stubVaddr,
                                )
                            }

                            zos.putNextEntry(zipEntry(name, entry.time))
                            zos.write(payload)
                            zos.closeEntry()
                            files++
                            seenNames.add(lower)
                            continue
                        }

                        if (!lower.startsWith("sce_sys/")) gameContent = true

                        zos.putNextEntry(zipEntry(name, entry.time))
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            if (isCancelled()) throw CancelledException()
                            val n = zis.read(buf)
                            if (n < 0) break
                            zos.write(buf, 0, n)
                            read += n
                            onProgress(read)
                        }
                        zos.closeEntry()
                        files++
                        seenNames.add(lower)
                    }
                }
            }

            val si = info ?: throw CleanerException("no eboot.bin found in archive")
            val foundStub = stub
            if (foundStub == null) {
                if (removed == 0) {
                    return Outcome.AlreadyClean(si.moduleName, si.moduleStart)
                }
                throw CleanerException(
                    "steroid.suprx is present but the Vitamin loader stub was not found"
                )
            }
            val entryAddr = foundStub.entryVaddr
                ?: throw CleanerException("Vitamin stub found, but the real entry point could not be located")

            val imports = try {
                si.readImports()
            } catch (e: CleanerException) {
                null
            }
            if (imports?.any { it.lowercase().contains("steroid") } == true) {
                throw CleanerException("eboot imports steroid; refusing to patch")
            }

            // Split release: an installer-only VPK holds just eboot.bin and
            // sce_sys/*, with the Vitamin stub still in place and no steroid
            // module or game data. Its companion _ftp folder has the rest.
            if (companion.isEmpty() && removed == 0 && !gameContent) {
                return Outcome.NeedsDataFolder(si.moduleName, entryAddr)
            }

            var output = temp
            var mergedFiles = 0
            if (companion.isNotEmpty()) {
                val out = File.createTempFile("merge-", ".vpk", workDir)
                mergedTemp = out
                val buf = ByteArray(256 * 1024)
                ZipOutputStream(out.outputStream().buffered(1 shl 20)).use { zos ->
                    zos.setLevel(Deflater.DEFAULT_COMPRESSION)
                    ZipFile(temp).use { zf ->
                        val en = zf.entries()
                        while (en.hasMoreElements()) {
                            val e = en.nextElement()
                            if (e.isDirectory) continue
                            if (isCancelled()) throw CancelledException()
                            zos.putNextEntry(zipEntry(e.name, e.time))
                            zf.getInputStream(e).use { ins ->
                                while (true) {
                                    if (isCancelled()) throw CancelledException()
                                    val n = ins.read(buf)
                                    if (n < 0) break
                                    zos.write(buf, 0, n)
                                    read += n
                                    onProgress(read)
                                }
                            }
                            zos.closeEntry()
                        }
                    }
                    for (cf in companion) {
                        if (isCancelled()) throw CancelledException()
                        val path = companionPath(cf.path)
                        val lower = path.lowercase()
                        if (lower.endsWith(STEROID_SUFFIX)) {
                            removed++
                            continue
                        }
                        // The VPK half is authoritative for files it contains.
                        if (!seenNames.add(lower)) continue
                        zos.putNextEntry(ZipEntry(path))
                        cf.open().buffered(1 shl 16).use { ins ->
                            while (true) {
                                if (isCancelled()) throw CancelledException()
                                val n = ins.read(buf)
                                if (n < 0) break
                                zos.write(buf, 0, n)
                                read += n
                                onProgress(read)
                            }
                        }
                        zos.closeEntry()
                        files++
                        mergedFiles++
                    }
                }
                if (mergedFiles == 0) {
                    throw CleanerException("the selected folder did not add any game data")
                }
                output = out
            }

            // Reopen the archive and verify what was written.
            ZipFile(output).use { zf ->
                if (zf.size() != files) {
                    throw CleanerException("output has ${zf.size()} entries, expected $files")
                }
                var stillSteroid = false
                val en = zf.entries()
                while (en.hasMoreElements()) {
                    if (en.nextElement().name.lowercase().endsWith(STEROID_SUFFIX)) {
                        stillSteroid = true
                    }
                }
                if (stillSteroid) throw CleanerException("output still contains steroid.suprx")

                val entry = zf.getEntry(ebootName!!)
                    ?: throw CleanerException("output is missing eboot.bin")
                val outBytes = zf.getInputStream(entry).use { it.readBytes() }
                verifyPatchedEboot(
                    info = SelfInfo(outBytes, ebootName!!),
                    label = "output eboot",
                    newModuleStart = newStart,
                    oldStubVaddr = foundStub.stubVaddr,
                )
            }

            val sha = sha256(output)
            val result = Result(
                file = output,
                moduleName = si.moduleName,
                moduleStart = si.moduleStart,
                stubAddress = foundStub.stubVaddr,
                entryAddress = entryAddr,
                importCount = imports?.size ?: -1,
                removedEntries = removed,
                mergedFiles = mergedFiles,
                fileCount = files,
                size = output.length(),
                sha256 = sha,
            )
            keep = true
            if (output !== temp) temp.delete()
            return Outcome.Cleaned(result)
        } finally {
            if (!keep) {
                temp.delete()
                mergedTemp?.delete()
            }
        }
    }

    /**
     * Refuses a partially cleaned eboot. A Vitamin wrapper leaves three kinds
     * of traces, and all of them must be gone before the output is trusted:
     * the `module_start` pointer, every export aimed at the loader stub, and
     * every redirected import stub.
     */
    private fun verifyPatchedEboot(
        info: SelfInfo,
        label: String,
        newModuleStart: Long,
        oldStubVaddr: Long,
    ) {
        if (info.moduleStart != newModuleStart) {
            throw CleanerException("$label module_start does not match the patch")
        }
        if (info.findVitaminStub() != null) {
            throw CleanerException("$label still matches the Vitamin stub")
        }
        val expectedExport =
            (info.phdrs[info.moduleInfoSeg].vaddr + newModuleStart) and 0xFFFFFFFFL
        if (info.moduleStartExports().any { it.value != expectedExport }) {
            throw CleanerException("$label has a stale NID_MODULE_START export")
        }
        val staleStubExports = info.exportsPointingTo(oldStubVaddr)
        if (staleStubExports.isNotEmpty()) {
            throw CleanerException(
                "$label still has ${staleStubExports.size} export(s) pointing at the Vitamin stub"
            )
        }
        val leftover = info.findHookRestorations().second
        if (leftover.isNotEmpty()) {
            throw CleanerException(
                "$label still has ${leftover.size} Vitamin hook redirect(s)"
            )
        }
    }

    private fun companionPath(raw: String): String {
        val path = raw.replace('\\', '/').trimStart('/')
        if (path.isEmpty()) {
            throw CleanerException("the selected folder contains a file with an empty path")
        }
        val parts = path.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) {
            throw CleanerException("invalid path in the selected folder: $raw")
        }
        return path
    }

    private fun zipEntry(name: String, time: Long): ZipEntry {
        val e = ZipEntry(name)
        if (time > 0) e.time = time
        return e
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

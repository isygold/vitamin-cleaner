package com.isygold.vitamincleaner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * The app cannot ship a 100 MB game dump as a fixture, so this builds a
 * synthetic SELF with the same shape as the verified Limbo vector:
 *
 *   segment 0 vaddr 0x81000000, module info at 0x100, stub at 0x200,
 *   real entry at 0x300 (Thumb, odd), string at 0x400.
 */
class VitaminCleanerTest {

    private val headerLen = 0x1000
    private val seg0Off = 0x80
    private val seg0Vaddr = 0x81000000L
    private val seg0Size = 0x1000
    private val entryVaddr = 0x81000301L
    private val entryModuleStart = 0x301L

    @Test
    fun patchesVitaminStubAndDropsSteroid() {
        val dir = Files.createTempDirectory("vc-test").toFile()
        try {
            val outcome = VitaminCleaner.clean(
                input = ByteArrayInputStream(buildArchive(buildSelf(0x200L), true)),
                workDir = dir,
                onProgress = {},
                isCancelled = { false },
            )

            assertTrue(outcome is VitaminCleaner.Outcome.Cleaned)
            val result = (outcome as VitaminCleaner.Outcome.Cleaned).result
            assertEquals("TestGame", result.moduleName)
            assertEquals(1, result.removedEntries)
            assertEquals(3, result.fileCount)
            assertEquals(entryVaddr, result.entryAddress)
            assertEquals(64, result.sha256.length)

            ZipFile(result.file).use { zf ->
                assertNull(zf.getEntry("sce_module/steroid.suprx"))
                val bytes = zf.getInputStream(zf.getEntry("eboot.bin")!!).use { it.readBytes() }
                val info = SelfInfo(bytes, "eboot.bin")
                assertEquals(entryModuleStart, info.moduleStart)
                assertNull(info.findVitaminStub())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun reportsAlreadyCleanArchive() {
        val dir = Files.createTempDirectory("vc-test").toFile()
        try {
            val outcome = VitaminCleaner.clean(
                input = ByteArrayInputStream(buildArchive(buildSelf(entryModuleStart), false)),
                workDir = dir,
                onProgress = {},
                isCancelled = { false },
            )
            assertTrue(outcome is VitaminCleaner.Outcome.AlreadyClean)
            val already = outcome as VitaminCleaner.Outcome.AlreadyClean
            assertEquals("TestGame", already.moduleName)
            assertEquals(entryModuleStart, already.moduleStart)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test(expected = CleanerException::class)
    fun refusesSteroidWithoutStub() {
        val dir = Files.createTempDirectory("vc-test").toFile()
        try {
            VitaminCleaner.clean(
                input = ByteArrayInputStream(buildArchive(buildSelf(entryModuleStart), true)),
                workDir = dir,
                onProgress = {},
                isCancelled = { false },
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test(expected = CleanerException::class)
    fun refusesArchiveWithoutEboot() {
        val dir = Files.createTempDirectory("vc-test").toFile()
        try {
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zos ->
                zos.putNextEntry(ZipEntry("readme.txt"))
                zos.write("hello".toByteArray())
                zos.closeEntry()
            }
            VitaminCleaner.clean(
                input = ByteArrayInputStream(out.toByteArray()),
                workDir = dir,
                onProgress = {},
                isCancelled = { false },
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun cleansFullVpkMissingSteroidWithoutAskingForFolder() {
        val dir = Files.createTempDirectory("vc-test").toFile()
        try {
            val outcome = VitaminCleaner.clean(
                input = ByteArrayInputStream(buildArchive(buildSelf(0x200L), false)),
                workDir = dir,
                onProgress = {},
                isCancelled = { false },
            )
            assertTrue(outcome is VitaminCleaner.Outcome.Cleaned)
            val result = (outcome as VitaminCleaner.Outcome.Cleaned).result
            assertEquals(0, result.removedEntries)
            assertEquals(0, result.mergedFiles)
            assertEquals(3, result.fileCount)
            assertEquals(entryModuleStart, SelfInfo(
                ZipFile(result.file).use { zf ->
                    zf.getInputStream(zf.getEntry("eboot.bin")!!).use { it.readBytes() }
                },
                "eboot.bin",
            ).moduleStart)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun installerOnlyVpkRequestsDataFolder() {
        val dir = Files.createTempDirectory("vc-test").toFile()
        try {
            val outcome = VitaminCleaner.clean(
                input = ByteArrayInputStream(buildInstallerArchive(buildSelf(0x200L))),
                workDir = dir,
                onProgress = {},
                isCancelled = { false },
            )
            assertTrue(outcome is VitaminCleaner.Outcome.NeedsDataFolder)
            val needs = outcome as VitaminCleaner.Outcome.NeedsDataFolder
            assertEquals("TestGame", needs.moduleName)
            assertEquals(entryVaddr, needs.entryAddress)
            assertEquals(0, dir.listFiles()?.size ?: 0)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun mergesCompanionFolderAndDropsSteroid() {
        val dir = Files.createTempDirectory("vc-test").toFile()
        try {
            val companion = listOf(
                companion("sce_module/steroid.suprx", ByteArray(128)),
                companion("sce_module/libfios3.suprx", ByteArray(256) { 1 }),
                companion("run/data.bin", ByteArray(1024) { 2 }),
                companion("sce_sys/param.sfo", ByteArray(64)), // duplicate VPK entry
            )
            val outcome = VitaminCleaner.clean(
                input = ByteArrayInputStream(buildInstallerArchive(buildSelf(0x200L))),
                workDir = dir,
                onProgress = {},
                isCancelled = { false },
                companion = companion,
            )
            assertTrue(outcome is VitaminCleaner.Outcome.Cleaned)
            val result = (outcome as VitaminCleaner.Outcome.Cleaned).result
            assertEquals("TestGame", result.moduleName)
            assertEquals(1, result.removedEntries)
            assertEquals(2, result.mergedFiles)
            assertEquals(5, result.fileCount)
            assertEquals(entryVaddr, result.entryAddress)
            assertEquals(64, result.sha256.length)

            ZipFile(result.file).use { zf ->
                val names = HashSet<String>()
                val en = zf.entries()
                while (en.hasMoreElements()) names.add(en.nextElement().name)
                assertEquals(5, names.size)
                assertTrue("run/data.bin" in names)
                assertTrue("sce_module/libfios3.suprx" in names)
                assertTrue(names.none { it.contains("steroid") })
                val bytes = zf.getInputStream(zf.getEntry("eboot.bin")!!).use { it.readBytes() }
                val info = SelfInfo(bytes, "eboot.bin")
                assertEquals(entryModuleStart, info.moduleStart)
                assertNull(info.findVitaminStub())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test(expected = CleanerException::class)
    fun rejectsCompanionPathTraversal() {
        val dir = Files.createTempDirectory("vc-test").toFile()
        try {
            VitaminCleaner.clean(
                input = ByteArrayInputStream(buildInstallerArchive(buildSelf(0x200L))),
                workDir = dir,
                onProgress = {},
                isCancelled = { false },
                companion = listOf(companion("../evil.bin", byteArrayOf(1))),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun companion(path: String, bytes: ByteArray) = CompanionFile(
        path = path,
        size = bytes.size.toLong(),
        open = { ByteArrayInputStream(bytes) },
    )

    private fun buildInstallerArchive(self: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            zos.putNextEntry(ZipEntry("sce_sys/param.sfo"))
            zos.write(ByteArray(64))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("sce_sys/icon0.png"))
            zos.write(ByteArray(8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("eboot.bin"))
            zos.write(self)
            zos.closeEntry()
        }
        return out.toByteArray()
    }

    private fun buildArchive(self: ByteArray, withSteroid: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            zos.putNextEntry(ZipEntry("sce_sys/param.sfo"))
            zos.write(ByteArray(64))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("eboot.bin"))
            zos.write(self)
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("readme.txt"))
            zos.write("hello".toByteArray())
            zos.closeEntry()

            if (withSteroid) {
                zos.putNextEntry(ZipEntry("sce_module/steroid.suprx"))
                zos.write(ByteArray(128))
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun buildSelf(moduleStart: Long): ByteArray {
        val data = ByteArray(headerLen + seg0Size)

        fun u8(off: Int, v: Int) {
            data[off] = v.toByte()
        }

        fun u16(off: Int, v: Int) {
            u8(off, v and 0xFF)
            u8(off + 1, (v ushr 8) and 0xFF)
        }

        fun u32(off: Int, v: Long) {
            u16(off, (v and 0xFFFF).toInt())
            u16(off + 2, ((v ushr 16) and 0xFFFF).toInt())
        }

        fun u64(off: Int, v: Long) {
            u32(off, v and 0xFFFFFFFFL)
            u32(off + 4, v ushr 32)
        }

        // SELF header
        u32(0x00, 0x00454353L)
        u32(0x04, 3L)
        u16(0x08, 0)
        u16(0x0A, 1)
        u32(0x0C, 0L)
        u64(0x10, headerLen.toLong())
        u64(0x18, 0x1000L)
        u64(0x20, data.size.toLong())
        u64(0x28, 0L)
        u64(0x30, 0L)
        u64(0x38, 0L)
        u64(0x40, 0xA0L)
        u64(0x48, 0xE0L)
        u64(0x50, 0L)
        u64(0x58, 0L)
        u64(0x60, 0L)
        u64(0x68, 0L)
        u64(0x70, 0L)
        u64(0x78, 0L)

        // ELF header
        val e = 0xA0
        u8(e, 0x7F)
        u8(e + 1, 'E'.code)
        u8(e + 2, 'L'.code)
        u8(e + 3, 'F'.code)
        u8(e + 4, 1)
        u8(e + 5, 1)
        u8(e + 6, 1)
        u16(e + 16, 0xFE00)
        u16(e + 18, 40)
        u32(e + 20, 1L)
        u32(e + 24, 0x100L) // e_entry: segment 0, offset 0x100
        u32(e + 28, 0xE0L)
        u32(e + 32, 0L)
        u32(e + 36, 0x5000000L)
        u16(e + 40, 52)
        u16(e + 42, 32)
        u16(e + 44, 1)

        // Program header
        u32(0xE0, 1L)
        u32(0xE4, seg0Off.toLong())
        u32(0xE8, seg0Vaddr)
        u32(0xEC, seg0Vaddr)
        u32(0xF0, seg0Size.toLong())
        u32(0xF4, seg0Size.toLong())
        u32(0xF8, 5L)
        u32(0xFC, 0L)

        // Module info
        val mi = headerLen + seg0Off + 0x100
        u16(mi, 0)
        u16(mi + 2, 0x101)
        "TestGame".toByteArray(Charsets.ISO_8859_1).copyInto(data, mi + 4)
        data[mi + 31] = 6
        u32(mi + 44, 0L)
        u32(mi + 48, 0L)
        u32(mi + 52, 0x11223344L)
        u32(mi + 0x44, moduleStart)
        u32(mi + 0x48, 0xFFFFFFFFL)

        // Vitamin stub: load string, load entry, tail-call
        val stub = headerLen + seg0Off + 0x200
        u16(stub, 0x4801) // ldr r0, [pc, #4] -> 0x81000208, string pointer
        u16(stub + 2, 0x4C02) // ldr r4, [pc, #8] -> 0x8100020C, entry pointer
        u16(stub + 4, 0x4720) // bx r4
        u32(stub + 8, 0x81000400L) // pointer to "app0:sce_module/steroid.suprx"
        u32(stub + 12, entryVaddr) // real entry, Thumb

        // Real entry code
        u16(headerLen + seg0Off + 0x300, 0x4770) // bx lr

        // Loader module path
        val path = "app0:sce_module/steroid.suprx\u0000"
            .toByteArray(Charsets.ISO_8859_1)
        path.copyInto(data, headerLen + seg0Off + 0x400)

        return data
    }
}

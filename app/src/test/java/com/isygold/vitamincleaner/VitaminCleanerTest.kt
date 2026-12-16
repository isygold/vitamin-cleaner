package com.isygold.vitamincleaner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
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

    @Test
    fun analyzesAndCleansOuterZipWithNestedVpkAndFtpFolder() {
        val dir = Files.createTempDirectory("vc-test").toFile()
        try {
            val outer = File(dir, "Unit13.zip")
            writeZip(
                outer,
                listOf(
                    "UN1T 13/PCSF00034_install.vpk" to
                        buildInstallerArchive(buildSelf(0x200L)),
                    "UN1T 13/PCSF00034_ftp/run/data.bin" to ByteArray(512) { 2 },
                    "UN1T 13/PCSF00034_ftp/sce_module/steroid.suprx" to ByteArray(128),
                    "UN1T 13/PCSF00034_ftp/sce_module/libfios3.suprx" to ByteArray(256) { 1 },
                    "UN1T 13/PCSF00034.txt" to "meta".toByteArray(),
                    "__MACOSX/UN1T 13/._PCSF00034.txt" to byteArrayOf(1),
                ),
            )

            ZipArchive(outer).use { zf ->
                val items = ReleaseArchive.listItems(zf)
                val layout = ReleaseArchive.analyze(items.map { it.path })
                assertFalse(layout.direct)
                assertEquals("UN1T 13/PCSF00034_install.vpk", layout.nestedVpk)
                assertEquals("UN1T 13/PCSF00034_ftp/", layout.ftpDirPrefix)
                assertNull(layout.ftpZip)

                val nestedItem = items.first { it.path == layout.nestedVpk }
                val nestedFile = File(dir, "nested.vpk")
                zf.open(nestedItem.entry).use { ins ->
                    nestedFile.outputStream().use { out -> ins.copyTo(out) }
                }
                val companion = ReleaseArchive
                    .entriesUnder(items, layout.ftpDirPrefix!!)
                    .map { (item, rel) ->
                        CompanionFile(
                            rel,
                            item.entry.uncompressedSize,
                            open = { zf.open(item.entry) },
                        )
                    }
                assertEquals(
                    setOf("run/data.bin", "sce_module/steroid.suprx", "sce_module/libfios3.suprx"),
                    companion.map { it.path }.toSet(),
                )

                val outcome = VitaminCleaner.clean(
                    input = nestedFile.inputStream(),
                    workDir = dir,
                    onProgress = {},
                    isCancelled = { false },
                    companion = companion,
                )
                assertTrue(outcome is VitaminCleaner.Outcome.Cleaned)
                val result = (outcome as VitaminCleaner.Outcome.Cleaned).result
                assertEquals(1, result.removedEntries)
                assertEquals(2, result.mergedFiles)
                assertEquals(5, result.fileCount)

                ZipFile(result.file).use { out ->
                    val names = HashSet<String>()
                    val en = out.entries()
                    while (en.hasMoreElements()) names.add(en.nextElement().name)
                    assertTrue("run/data.bin" in names)
                    assertTrue("sce_module/libfios3.suprx" in names)
                    assertFalse(names.any { it.contains("steroid") })
                    assertFalse("UN1T 13/PCSF00034.txt" in names)
                    assertEquals(5, names.size)
                    val eboot = out.getInputStream(out.getEntry("eboot.bin")!!).use { it.readBytes() }
                    val info = SelfInfo(eboot, "eboot.bin")
                    assertEquals(entryModuleStart, info.moduleStart)
                    assertNull(info.findVitaminStub())
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun detectsFtpZipSiblingAndStripsItsRootFolder() {
        val dir = Files.createTempDirectory("vc-test").toFile()
        try {
            val companionZip = File(dir, "PCSF00034_ftp.zip")
            writeZip(
                companionZip,
                listOf(
                    "PCSF00034_ftp/run/data.bin" to ByteArray(64) { 2 },
                    "PCSF00034_ftp/sce_module/steroid.suprx" to ByteArray(32),
                ),
            )
            ZipArchive(companionZip).use { cz ->
                val pairs = ReleaseArchive.companionEntries(cz)
                assertEquals(
                    setOf("run/data.bin", "sce_module/steroid.suprx"),
                    pairs.map { it.second }.toSet(),
                )
            }

            val layout = ReleaseArchive.analyze(
                listOf(
                    "PCSF00034_install.vpk",
                    "PCSF00034_ftp.zip",
                    "PCSF00034.txt",
                )
            )
            assertFalse(layout.direct)
            assertEquals("PCSF00034_install.vpk", layout.nestedVpk)
            assertEquals("PCSF00034_ftp.zip", layout.ftpZip)
            assertNull(layout.ftpDirPrefix)

            assertEquals(
                "PCSF00034_ftp/",
                ReleaseArchive.commonRootToStrip(
                    listOf("PCSF00034_ftp/run/a", "PCSF00034_ftp/sce_module/b")
                ),
            )
            assertEquals(
                "",
                ReleaseArchive.commonRootToStrip(listOf("run/a", "sce_module/b")),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun detectsLooseSiblingGameDataAndRejectsWholeReleaseAsCompanionZip() {
        val layout = ReleaseArchive.analyze(
            listOf(
                "Game.vpk",
                "sce_module/libfios3.suprx",
                "run/data.bin",
                "readme.txt",
            )
        )
        assertFalse(layout.direct)
        assertEquals("Game.vpk", layout.nestedVpk)
        assertEquals("", layout.looseDirPrefix)
        assertNull(layout.ftpDirPrefix)

        val direct = ReleaseArchive.analyze(listOf("sce_sys/param.sfo", "eboot.bin"))
        assertTrue(direct.direct)

        val dir = Files.createTempDirectory("vc-test").toFile()
        try {
            val whole = File(dir, "Unit13.zip")
            writeZip(whole, listOf("PCSF00034_install.vpk" to ByteArray(16)))
            ZipArchive(whole).use { zf ->
                var threw = false
                try {
                    ReleaseArchive.companionEntries(zf)
                } catch (e: CleanerException) {
                    threw = true
                }
                assertTrue(threw)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun decryptsExternalEncryptedFixtures() {
        val fixtures = listOf(
            "encrypted-zipcrypto.zip",
            "encrypted-aes128-store.zip",
            "encrypted-aes192.zip",
            "encrypted-aes256.zip",
        )
        val dir = Files.createTempDirectory("vc-test").toFile()
        try {
            for (name in fixtures) {
                val file = copyResource(name, dir)
                ZipArchive(file, null, "the fixture").use { z ->
                    assertTrue(name, z.hasEncryptedEntries)
                    expectThrows<ZipPasswordRequiredException>(name) { z.validatePassword() }
                }
                ZipArchive(file, "wrong", "the fixture").use { z ->
                    expectThrows<ZipWrongPasswordException>(name) { z.validatePassword() }
                }
                ZipArchive(file, "secret", "the fixture").use { z ->
                    z.validatePassword()
                    val items = ReleaseArchive.listItems(z)
                    val layout = ReleaseArchive.analyze(items.map { it.path })
                    assertEquals(name, "Release/PCSF00034_install.vpk", layout.nestedVpk)
                    assertEquals(name, "Release/PCSF00034_ftp/", layout.ftpDirPrefix)

                    val meta = items.first { it.path == "Release/PCSF00034.txt" }
                    val metaText = z.open(meta.entry).use { it.readBytes().toString(Charsets.UTF_8) }
                    assertEquals(name, "meta\n", metaText)

                    val data = items
                        .first { it.path == "Release/PCSF00034_ftp/run/data.bin" }
                    val bytes = z.open(data.entry).use { it.readBytes() }
                    assertEquals(name, 512L, bytes.size.toLong())
                    for (i in bytes.indices) {
                        val expected = ((i * 7 + 3) % 256).toByte().toLong()
                        assertEquals(name, expected, bytes[i].toLong())
                    }
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun cleansEncryptedOuterZipForZipCryptoAndAes256() {
        val fixtures = listOf("encrypted-zipcrypto.zip", "encrypted-aes256.zip")
        val dir = Files.createTempDirectory("vc-test").toFile()
        try {
            for (name in fixtures) {
                val file = copyResource(name, dir)
                ZipArchive(file, "secret", "the fixture").use { z ->
                    z.validatePassword()
                    val items = ReleaseArchive.listItems(z)
                    val layout = ReleaseArchive.analyze(items.map { it.path })
                    val nestedItem = items.first { it.path == layout.nestedVpk }
                    val nestedFile = File(dir, "nested-$name.vpk")
                    z.open(nestedItem.entry).use { ins ->
                        nestedFile.outputStream().use { out -> ins.copyTo(out) }
                    }
                    val companion = ReleaseArchive
                        .entriesUnder(items, layout.ftpDirPrefix!!)
                        .map { (item, rel) ->
                            CompanionFile(
                                path = rel,
                                size = item.entry.uncompressedSize,
                                open = { z.open(item.entry) },
                            )
                        }
                    val work = File(dir, "work-$name").apply { mkdirs() }
                    val outcome = VitaminCleaner.clean(
                        input = nestedFile.inputStream(),
                        workDir = work,
                        onProgress = {},
                        isCancelled = { false },
                        companion = companion,
                    )
                    assertTrue(name, outcome is VitaminCleaner.Outcome.Cleaned)
                    val result = (outcome as VitaminCleaner.Outcome.Cleaned).result
                    assertEquals(name, 1, result.removedEntries)
                    assertEquals(name, 2, result.mergedFiles)
                    assertEquals(name, 5, result.fileCount)
                    ZipFile(result.file).use { out ->
                        val names = HashSet<String>()
                        val en = out.entries()
                        while (en.hasMoreElements()) names.add(en.nextElement().name)
                        assertTrue(name, "run/data.bin" in names)
                        assertTrue(name, "sce_module/libfios3.suprx" in names)
                        assertFalse(name, names.any { it.contains("steroid") })
                        assertEquals(name, 5, names.size)
                        val eboot = out.getInputStream(out.getEntry("eboot.bin")!!)
                            .use { it.readBytes() }
                        val info = SelfInfo(eboot, "eboot.bin")
                        assertEquals(name, entryModuleStart, info.moduleStart)
                        assertNull(name, info.findVitaminStub())
                    }
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun copyResource(name: String, dir: File): File {
        val out = File(dir, name)
        val ins = javaClass.getResourceAsStream("/$name")
            ?: throw AssertionError("missing test resource $name")
        ins.use { input ->
            out.outputStream().use { output -> input.copyTo(output) }
        }
        return out
    }

    private inline fun <reified T : Throwable> expectThrows(
        message: String,
        block: () -> Unit,
    ): T {
        try {
            block()
        } catch (e: Throwable) {
            if (e is T) return e
            throw AssertionError(
                "$message: expected ${T::class.simpleName}, got ${e.javaClass.simpleName}",
                e,
            )
        }
        throw AssertionError("$message: expected ${T::class.simpleName}")
    }

    private fun writeZip(file: File, entries: List<Pair<String, ByteArray>>) {
        ZipOutputStream(file.outputStream()).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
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

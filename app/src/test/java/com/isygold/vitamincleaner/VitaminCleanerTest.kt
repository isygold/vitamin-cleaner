package com.isygold.vitamincleaner

import org.junit.Assert.assertArrayEquals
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
    fun restoresHookedImportAndRepointsModuleStartExport() {
        val dir = Files.createTempDirectory("vc-test").toFile()
        try {
            val outcome = VitaminCleaner.clean(
                input = ByteArrayInputStream(buildArchive(buildHookedSelf(), true)),
                workDir = dir,
                onProgress = {},
                isCancelled = { false },
            )
            assertTrue(outcome is VitaminCleaner.Outcome.Cleaned)
            val result = (outcome as VitaminCleaner.Outcome.Cleaned).result
            assertEquals(1, result.removedEntries)
            assertEquals(entryVaddr, result.entryAddress)

            ZipFile(result.file).use { zf ->
                val bytes = zf.getInputStream(zf.getEntry("eboot.bin")!!).use { it.readBytes() }
                val info = SelfInfo(bytes, "eboot.bin")
                assertEquals(entryModuleStart, info.moduleStart)
                assertNull(info.findVitaminStub())

                val exports = info.moduleStartExports()
                assertEquals(1, exports.size)
                assertEquals(entryVaddr, exports[0].value)
                val allExports = info.exportEntries()
                assertEquals(2, allExports.size)
                assertTrue(allExports.all { it.value == entryVaddr })
                assertTrue(info.exportsPointingTo(0x81000200L).isEmpty())
                assertTrue(info.findHookRestorations().second.isEmpty())

                val table = info.readImportTables().single()
                assertEquals(
                    listOf(0x81000600L, 0x81000610L, 0x81000620L, 0x81000630L),
                    table.entries,
                )
                assertNull(info.hookThunkTarget(0x81000610L))
                for (slot in table.entries) {
                    val seg = info.segmentForVaddr(slot)!!
                    val off = info.vaddrToFile(seg, slot).toInt()
                    assertArrayEquals(
                        SelfInfo.DEFAULT_IMPORT_STUB,
                        bytes.copyOfRange(off, off + SelfInfo.IMPORT_STUB_SIZE),
                    )
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun repointsStubExportEvenWithoutNidModuleStart() {
        val dir = Files.createTempDirectory("vc-test").toFile()
        try {
            val input = buildHookedSelf(includeModuleStartExport = false)
            val before = SelfInfo(input, "eboot.bin")
            assertTrue(before.moduleStartExports().isEmpty())
            assertEquals(1, before.exportsPointingTo(0x81000200L).size)

            val outcome = VitaminCleaner.clean(
                input = ByteArrayInputStream(buildArchive(input, true)),
                workDir = dir,
                onProgress = {},
                isCancelled = { false },
            )
            assertTrue(outcome is VitaminCleaner.Outcome.Cleaned)
            val result = (outcome as VitaminCleaner.Outcome.Cleaned).result
            assertEquals(entryVaddr, result.entryAddress)

            ZipFile(result.file).use { zf ->
                val bytes = zf.getInputStream(zf.getEntry("eboot.bin")!!).use { it.readBytes() }
                val info = SelfInfo(bytes, "eboot.bin")
                assertEquals(entryModuleStart, info.moduleStart)
                assertTrue(info.moduleStartExports().isEmpty())
                assertTrue(info.exportsPointingTo(0x81000200L).isEmpty())
                val export = info.exportEntries().single()
                assertEquals(0xDEADBEEFL, export.nid)
                assertEquals(entryVaddr, export.value)
                assertTrue(info.findHookRestorations().second.isEmpty())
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

    private fun buildHookedSelf(includeModuleStartExport: Boolean = true): ByteArray {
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
        u32(e + 24, 0x100L)
        u32(e + 28, 0xE0L)
        u32(e + 36, 0x05000000L)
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

        val seg = headerLen + seg0Off
        fun at(segOff: Int): Int = seg + segOff

        // Module info
        val mi = at(0x100)
        u16(mi, 0)
        u16(mi + 2, 0x101)
        "TestGame".toByteArray(Charsets.ISO_8859_1).copyInto(data, mi + 4)
        data[mi + 31] = 6
        u32(mi + 32, 0L)
        u32(mi + 36, 0x5A0L)
        u32(mi + 40, if (includeModuleStartExport) 0x5E0L else 0x5C0L)
        u32(mi + 44, 0x500L)
        u32(mi + 48, 0x524L)
        u32(mi + 52, 0x11223344L)
        u32(mi + 56, 0L)
        u32(mi + 60, 0L)
        u32(mi + 64, 0L)
        u32(mi + 68, 0x200L)
        u32(mi + 72, 0xFFFFFFFFL)

        // Vitamin stub at 0x200
        val stub = at(0x200)
        u16(stub, 0x4801)
        u16(stub + 2, 0x4C02)
        u16(stub + 4, 0x4720)
        u32(stub + 8, 0x81000400L)
        u32(stub + 12, entryVaddr)

        u16(at(0x300), 0x4770)

        val path = "app0:sce_module/steroid.suprx\u0000".toByteArray(Charsets.ISO_8859_1)
        path.copyInto(data, at(0x400))

        // Short import record at 0x500 (0x24 bytes)
        val imp = at(0x500)
        u16(imp, 0x24)
        u16(imp + 2, 0)
        u16(imp + 4, 0)
        u16(imp + 6, 4)
        u32(imp + 0x08, 0L)
        u32(imp + 0x0C, 0L)
        u32(imp + 0x10, 0x81000540L)
        u32(imp + 0x14, 0x81000560L)
        u32(imp + 0x18, 0x81000580L)
        u32(imp + 0x1C, 0L)
        u32(imp + 0x20, 0L)

        "TestLib\u0000".toByteArray(Charsets.ISO_8859_1).copyInto(data, at(0x540))
        val nids = longArrayOf(0x11111111L, 0x22222222L, 0x33333333L, 0x44444444L)
        for (i in nids.indices) u32(at(0x560) + i * 4, nids[i])
        val entries = longArrayOf(0x81000600L, 0x81000630L, 0x81000620L, 0x81000630L)
        for (i in entries.indices) u32(at(0x580) + i * 4, entries[i])

        // Export records (0x20 bytes each). The wrapper repoints every export
        // aimed at its stub, including NID_MODULE_START and any extra export.
        fun exportRecord(segOff: Int, nidTable: Long, entryTable: Long) {
            val exp = at(segOff)
            u16(exp, 0x20)
            u16(exp + 4, 0x8000)
            u16(exp + 6, 1)
            u32(exp + 24, nidTable)
            u32(exp + 28, entryTable)
        }

        if (includeModuleStartExport) {
            exportRecord(0x5A0, 0x810005E0L, 0x810005F0L)
            exportRecord(0x5C0, 0x810005E8L, 0x810005F8L)
            u32(at(0x5E0), SelfInfo.NID_MODULE_START)
            u32(at(0x5E8), 0xDEADBEEFL)
            u32(at(0x5F0), 0x81000201L)
            u32(at(0x5F8), 0x81000201L)
        } else {
            exportRecord(0x5A0, 0x810005E0L, 0x810005F0L)
            u32(at(0x5E0), 0xDEADBEEFL)
            u32(at(0x5F0), 0x81000201L)
        }

        // Four contiguous 16-byte stub slots; index 1 is the hooked slot.
        for (off in intArrayOf(0x600, 0x620, 0x630)) {
            SelfInfo.DEFAULT_IMPORT_STUB.copyInto(data, at(off))
        }
        val thunk = byteArrayOf(
            0x00, 0xCF.toByte(), 0x00, 0xE3.toByte(),
            0x00, 0xC1.toByte(), 0x48, 0xE3.toByte(),
            0x00, 0xC0.toByte(), 0x9C.toByte(), 0xE5.toByte(),
            0x1C, 0xFF.toByte(), 0x2F, 0xE1.toByte(),
        )
        thunk.copyInto(data, at(0x610))
        u32(at(0xF00), 0x81000600L)

        return data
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

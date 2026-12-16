package com.isygold.vitamincleaner

import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class ZipPasswordRequiredException(val label: String) :
    Exception("$label is password protected")

class ZipWrongPasswordException(val label: String) :
    Exception("Incorrect password for $label")

/**
 * Random-access ZIP reader that can also decrypt password-protected entries.
 *
 * Supports traditional PKWARE ZipCrypto and WinZip AES (AE-1/AE-2,
 * AES-128/192/256), with stored and deflated entries. Zip64 central
 * directories are parsed too. Nothing is extracted to disk here: entries are
 * opened as streams.
 */
class ZipArchive(
    private val file: File,
    private val password: String? = null,
    val label: String = "the selected file",
) : Closeable {

    data class Entry(
        val name: String,
        val flags: Int,
        val method: Int,
        val actualMethod: Int,
        val aesVersion: Int,
        val aesStrength: Int,
        val crc32: Long,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val localHeaderOffset: Long,
        val dataOffset: Long,
        val dosTime: Int,
        val dosDate: Int,
    ) {
        val isDirectory: Boolean get() = name.endsWith("/")
        val isEncrypted: Boolean
            get() = (flags and ZIP_FLAG_ENCRYPTED) != 0 || method == ZIP_METHOD_AES
    }

    private class AesKeys(
        val encKey: ByteArray,
        val macKey: ByteArray,
        val verify: ByteArray,
    )

    private val raf = RandomAccessFile(file, "r")
    val entries: List<Entry>
    private val aesKeyCache = HashMap<Long, AesKeys>()

    init {
        entries = try {
            parseEntries()
        } catch (e: CleanerException) {
            runCatching { raf.close() }
            throw e
        } catch (e: Exception) {
            runCatching { raf.close() }
            throw CleanerException("$label is not a valid zip archive")
        }
    }

    val hasEncryptedEntries: Boolean
        get() = entries.any { it.isEncrypted && !it.isDirectory }

    /**
     * Checks that a password is present and matches the first encrypted file
     * entry. Throws [ZipPasswordRequiredException] or
     * [ZipWrongPasswordException] so the UI can prompt for a password.
     */
    fun validatePassword() {
        val first = entries.firstOrNull { it.isEncrypted && !it.isDirectory } ?: return
        val pwd = password?.toByteArray(StandardCharsets.UTF_8)
            ?: throw ZipPasswordRequiredException(label)
        if (first.method == ZIP_METHOD_AES) {
            val strength = first.aesStrength
            if (strength !in 1..3) {
                throw CleanerException("$label uses unsupported zip encryption")
            }
            val saltLen = aesSaltLength(strength)
            if (first.compressedSize < saltLen + 2 + AES_AUTH_LEN) {
                throw CleanerException("$label has a truncated encrypted entry")
            }
            val head = readAt(first.dataOffset, saltLen + 2)
            val salt = head.copyOfRange(0, saltLen)
            val verify = head.copyOfRange(saltLen, saltLen + 2)
            val keys = deriveAesKeys(first, pwd, salt, strength)
            if (!constantTimeEquals(verify, keys.verify)) {
                throw ZipWrongPasswordException(label)
            }
        } else {
            checkZipCryptoHeader(first, pwd)
        }
    }

    fun open(entry: Entry): InputStream {
        if (entry.isDirectory) return ByteArrayInputStream(ByteArray(0))
        if (entry.isEncrypted && password == null) {
            throw ZipPasswordRequiredException(label)
        }
        return try {
            when {
                entry.method == ZIP_METHOD_AES -> openAes(entry)
                entry.isEncrypted -> openZipCrypto(entry)
                else -> {
                    val raw = BoundedFileStream(file, entry.dataOffset, entry.compressedSize)
                    val inflated = decompress(raw, entry)
                    val verified = VerifyInputStream(
                        inflated,
                        entry.uncompressedSize,
                        entry.crc32,
                        checkCrc = true,
                    ) {
                        throw CleanerException(
                            "archive entry failed integrity check: ${entry.name}"
                        )
                    }
                    wrapReadErrors(entry, verified, encrypted = false)
                }
            }
        } catch (e: ZipPasswordRequiredException) {
            throw e
        } catch (e: ZipWrongPasswordException) {
            throw e
        } catch (e: CleanerException) {
            throw e
        } catch (e: Exception) {
            throw CleanerException(
                "could not read ${entry.name}: ${e.message ?: e.javaClass.simpleName}"
            )
        }
    }

    override fun close() {
        runCatching { raf.close() }
    }

    private fun checkZipCryptoHeader(entry: Entry, pwd: ByteArray) {
        if (entry.compressedSize < 12) {
            throw CleanerException("$label has a truncated encrypted entry")
        }
        val header = readAt(entry.dataOffset, 12)
        val decoder = ZipCryptoDecoder(pwd)
        val clear = ByteArray(12)
        for (i in 0 until 12) clear[i] = decoder.decryptByte(header[i])
        if ((clear[11].toInt() and 0xff) != zipCryptoCheckByte(entry)) {
            throw ZipWrongPasswordException(label)
        }
    }

    private fun zipCryptoCheckByte(entry: Entry): Int =
        if ((entry.flags and ZIP_FLAG_DATA_DESCRIPTOR) != 0) {
            (entry.dosTime ushr 8) and 0xff
        } else {
            ((entry.crc32 ushr 24) and 0xff).toInt()
        }

    private fun openZipCrypto(entry: Entry): InputStream {
        val pwd = password?.toByteArray(StandardCharsets.UTF_8)
            ?: throw ZipPasswordRequiredException(label)
        val raw = BoundedFileStream(file, entry.dataOffset, entry.compressedSize)
        try {
            val decoder = ZipCryptoDecoder(pwd)
            val header = ByteArray(12)
            readFully(raw, header)
            val clear = ByteArray(12)
            for (i in 0 until 12) clear[i] = decoder.decryptByte(header[i])
            if ((clear[11].toInt() and 0xff) != zipCryptoCheckByte(entry)) {
                throw ZipWrongPasswordException(label)
            }
            val payload = ZipCryptoInputStream(raw, decoder, entry.compressedSize - 12)
            val inflated = decompress(payload, entry)
            val verified = VerifyInputStream(
                inflated,
                entry.uncompressedSize,
                entry.crc32,
                checkCrc = true,
            ) {
                throw ZipWrongPasswordException(label)
            }
            return wrapReadErrors(entry, verified, encrypted = true)
        } catch (e: Exception) {
            runCatching { raw.close() }
            throw e
        }
    }

    private fun openAes(entry: Entry): InputStream {
        val pwd = password?.toByteArray(StandardCharsets.UTF_8)
            ?: throw ZipPasswordRequiredException(label)
        val strength = entry.aesStrength
        if (strength !in 1..3) {
            throw CleanerException("$label uses unsupported zip encryption")
        }
        val saltLen = aesSaltLength(strength)
        if (entry.compressedSize < saltLen + 2 + AES_AUTH_LEN) {
            throw CleanerException("$label has a truncated encrypted entry")
        }
        val headStream = BoundedFileStream(file, entry.dataOffset, (saltLen + 2).toLong())
        val head: ByteArray
        try {
            head = ByteArray(saltLen + 2)
            readFully(headStream, head)
        } finally {
            runCatching { headStream.close() }
        }
        val salt = head.copyOfRange(0, saltLen)
        val verify = head.copyOfRange(saltLen, saltLen + 2)
        val keys = deriveAesKeys(entry, pwd, salt, strength)
        if (!constantTimeEquals(verify, keys.verify)) {
            throw ZipWrongPasswordException(label)
        }

        val cipherLen = entry.compressedSize - saltLen - 2 - AES_AUTH_LEN
        val authOffset = entry.dataOffset + saltLen + 2 + cipherLen
        val expectedAuth = readAt(authOffset, AES_AUTH_LEN)
        val cipherStream = BoundedFileStream(
            file,
            entry.dataOffset + saltLen + 2,
            cipherLen,
        )
        try {
            val ctr = AesCtrInputStream(
                raw = cipherStream,
                cipherLength = cipherLen,
                encKey = keys.encKey,
                macKey = keys.macKey,
                expectedAuth = expectedAuth,
                label = label,
            )
            val inflated = decompress(ctr, entry)
            val verified = VerifyInputStream(
                inflated,
                entry.uncompressedSize,
                0L,
                checkCrc = false,
            ) {
                throw CleanerException("archive entry failed integrity check: ${entry.name}")
            }
            return wrapReadErrors(entry, verified, encrypted = true)
        } catch (e: Exception) {
            runCatching { cipherStream.close() }
            throw e
        }
    }

    private fun deriveAesKeys(
        entry: Entry,
        pwd: ByteArray,
        salt: ByteArray,
        strength: Int,
    ): AesKeys {
        val keyLen = when (strength) {
            1 -> 16
            2 -> 24
            3 -> 32
            else -> throw CleanerException("$label uses unsupported zip encryption")
        }
        synchronized(aesKeyCache) {
            aesKeyCache[entry.localHeaderOffset]?.let { return it }
        }
        val dk = pbkdf2HmacSha1(pwd, salt, 1000, keyLen * 2 + 2)
        val keys = AesKeys(
            encKey = dk.copyOfRange(0, keyLen),
            macKey = dk.copyOfRange(keyLen, keyLen * 2),
            verify = dk.copyOfRange(keyLen * 2, keyLen * 2 + 2),
        )
        synchronized(aesKeyCache) {
            aesKeyCache[entry.localHeaderOffset] = keys
        }
        return keys
    }

    private fun pbkdf2HmacSha1(
        passwordBytes: ByteArray,
        salt: ByteArray,
        iterations: Int,
        dkLen: Int,
    ): ByteArray {
        if (passwordBytes.isEmpty()) {
            throw CleanerException("empty zip passwords are not supported")
        }
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(passwordBytes, "HmacSHA1"))
        val out = ByteArray(dkLen)
        var outPos = 0
        var block = 1
        val intBuf = ByteArray(4)
        while (outPos < dkLen) {
            intBuf[0] = (block ushr 24).toByte()
            intBuf[1] = (block ushr 16).toByte()
            intBuf[2] = (block ushr 8).toByte()
            intBuf[3] = block.toByte()
            mac.reset()
            mac.update(salt)
            mac.update(intBuf)
            var u = mac.doFinal()
            val t = u.copyOf()
            for (i in 1 until iterations) {
                u = mac.doFinal(u)
                for (j in t.indices) {
                    t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
                }
            }
            val take = minOf(t.size, dkLen - outPos)
            System.arraycopy(t, 0, out, outPos, take)
            outPos += take
            block++
        }
        return out
    }

    private fun decompress(input: InputStream, entry: Entry): InputStream {
        return when (entry.actualMethod) {
            0 -> input
            8 -> InflaterInputStream(input, Inflater(true), 64 * 1024)
            else -> {
                runCatching { input.close() }
                throw CleanerException(
                    "${entry.name} uses unsupported compression method ${entry.actualMethod}"
                )
            }
        }
    }

    private fun wrapReadErrors(
        entry: Entry,
        inner: InputStream,
        encrypted: Boolean,
    ): InputStream {
        return object : FilterInputStream(inner) {
            private fun fail(): Nothing {
                if (encrypted) throw ZipWrongPasswordException(label)
                throw CleanerException("archive entry is corrupt: ${entry.name}")
            }

            override fun read(): Int {
                return try {
                    super.read()
                } catch (e: ZipException) {
                    fail()
                } catch (e: EOFException) {
                    fail()
                }
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                return try {
                    super.read(b, off, len)
                } catch (e: ZipException) {
                    fail()
                } catch (e: EOFException) {
                    fail()
                }
            }
        }
    }

    private fun parseEntries(): List<Entry> {
        val fileLen = raf.length()
        if (fileLen < 22) throw CleanerException("$label is not a valid zip archive")
        val scanLen = minOf(fileLen, 22L + 65535L).toInt()
        val scanStart = fileLen - scanLen
        val scan = readAt(scanStart, scanLen)
        var eocdPos = -1L
        for (i in scanLen - 22 downTo 0) {
            if (readInt(scan, i) == SIG_EOCD) {
                val commentLen = readShort(scan, i + 20)
                if (i + 22 + commentLen <= scanLen) {
                    eocdPos = scanStart + i
                    break
                }
            }
        }
        if (eocdPos < 0) throw CleanerException("$label is not a valid zip archive")

        val eocd = readAt(eocdPos, 22)
        var totalEntries = readShort(eocd, 10).toLong()
        var cdSize = readUnsignedInt(eocd, 12)
        var cdOffset = readUnsignedInt(eocd, 16)
        var cdEndRef = eocdPos
        if (totalEntries == 0xFFFFL || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) {
            if (eocdPos >= 20) {
                val locator = readAt(eocdPos - 20, 20)
                if (readInt(locator, 0) == SIG_ZIP64_LOCATOR) {
                    val zip64Pos = readLong(locator, 8)
                    if (zip64Pos >= 0 && zip64Pos + 56 <= fileLen) {
                        val zip64 = readAt(zip64Pos, 56)
                        if (readInt(zip64, 0) == SIG_ZIP64_EOCD) {
                            totalEntries = readLong(zip64, 32)
                            cdSize = readLong(zip64, 40)
                            cdOffset = readLong(zip64, 48)
                            cdEndRef = zip64Pos
                        }
                    }
                }
            }
        }
        if (totalEntries < 0 || cdSize < 0 || cdOffset < 0) {
            throw CleanerException("$label is not a valid zip archive")
        }
        if (totalEntries > 2_000_000L) {
            throw CleanerException("$label has too many entries")
        }
        var shift = cdEndRef - cdSize - cdOffset
        if (shift < 0) shift = 0
        val cdStart = cdOffset + shift
        if (cdStart < 0 || cdSize > fileLen || cdStart > fileLen - cdSize) {
            throw CleanerException("$label is not a valid zip archive")
        }
        val cdEnd = cdStart + cdSize
        val result = ArrayList<Entry>()
        var pos = cdStart
        val count = totalEntries.toInt()
        for (i in 0 until count) {
            if (pos + 46 > cdEnd) throw CleanerException("$label is not a valid zip archive")
            val fixed = readAt(pos, 46)
            if (readInt(fixed, 0) != SIG_CENTRAL) {
                throw CleanerException("$label is not a valid zip archive")
            }
            val flags = readShort(fixed, 8)
            val method = readShort(fixed, 10)
            val dosTime = readShort(fixed, 12)
            val dosDate = readShort(fixed, 14)
            val crc = readUnsignedInt(fixed, 16)
            var compSize = readUnsignedInt(fixed, 20)
            var uncompSize = readUnsignedInt(fixed, 24)
            val nameLen = readShort(fixed, 28)
            val extraLen = readShort(fixed, 30)
            val commentLen = readShort(fixed, 32)
            var localOffset = readUnsignedInt(fixed, 42)
            val recordLen = 46L + nameLen + extraLen + commentLen
            if (pos + recordLen > cdEnd) {
                throw CleanerException("$label is not a valid zip archive")
            }
            val nameBytes = readAt(pos + 46, nameLen)
            val extra = readAt(pos + 46 + nameLen, extraLen)
            pos += recordLen

            val charset = if ((flags and ZIP_FLAG_UTF8) != 0) {
                StandardCharsets.UTF_8
            } else {
                ZIP_NAME_CHARSET
            }
            val name = String(nameBytes, charset)

            var hasAes = false
            var aesVersion = 0
            var aesStrength = 0
            var aesMethod = 0
            var vendorOk = false
            var ep = 0
            while (ep + 4 <= extra.size) {
                val id = readShort(extra, ep)
                val size = readShort(extra, ep + 2)
                ep += 4
                if (ep + size > extra.size) break
                if (id == 0x0001) {
                    var zp = ep
                    val zEnd = ep + size
                    if (uncompSize == 0xFFFFFFFFL && zp + 8 <= zEnd) {
                        uncompSize = readLong(extra, zp)
                        zp += 8
                    }
                    if (compSize == 0xFFFFFFFFL && zp + 8 <= zEnd) {
                        compSize = readLong(extra, zp)
                        zp += 8
                    }
                    if (localOffset == 0xFFFFFFFFL && zp + 8 <= zEnd) {
                        localOffset = readLong(extra, zp)
                        zp += 8
                    }
                } else if (id == 0x9901 && size >= 7) {
                    hasAes = true
                    aesVersion = readShort(extra, ep)
                    vendorOk = extra[ep + 2].toInt() == 'A'.code &&
                        extra[ep + 3].toInt() == 'E'.code
                    aesStrength = extra[ep + 4].toInt() and 0xff
                    aesMethod = readShort(extra, ep + 5)
                }
                ep += size
            }
            if ((flags and ZIP_FLAG_STRONG_ENCRYPTION) != 0) {
                throw CleanerException("$label uses unsupported zip encryption")
            }
            if (method == ZIP_METHOD_AES) {
                if (!hasAes || !vendorOk || aesStrength !in 1..3) {
                    throw CleanerException("$label uses unsupported zip encryption")
                }
            }

            val actualMethod = if (method == ZIP_METHOD_AES) aesMethod else method
            val localPos = localOffset + shift
            if (localPos < 0 || localPos + 30 > fileLen) {
                throw CleanerException("$label is not a valid zip archive")
            }
            val local = readAt(localPos, 30)
            if (readInt(local, 0) != SIG_LOCAL) {
                throw CleanerException("$label is not a valid zip archive")
            }
            val localNameLen = readShort(local, 26)
            val localExtraLen = readShort(local, 28)
            val dataOffset = localPos + 30 + localNameLen + localExtraLen
            if (compSize < 0 || uncompSize < 0 || dataOffset < 0 || dataOffset > fileLen) {
                throw CleanerException("$label is not a valid zip archive")
            }
            if (compSize > fileLen - dataOffset) {
                throw CleanerException("$label is not a valid zip archive")
            }
            result.add(
                Entry(
                    name = name,
                    flags = flags,
                    method = method,
                    actualMethod = actualMethod,
                    aesVersion = if (hasAes) aesVersion else 0,
                    aesStrength = if (method == ZIP_METHOD_AES) aesStrength else 0,
                    crc32 = crc,
                    compressedSize = compSize,
                    uncompressedSize = uncompSize,
                    localHeaderOffset = localOffset,
                    dataOffset = dataOffset,
                    dosTime = dosTime,
                    dosDate = dosDate,
                )
            )
        }
        return result
    }

    private fun readAt(offset: Long, len: Int): ByteArray {
        val out = ByteArray(len)
        synchronized(raf) {
            raf.seek(offset)
            raf.readFully(out)
        }
        return out
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n <= 0) throw EOFException("unexpected end of zip data")
            off += n
        }
    }

    private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].toInt() xor b[i].toInt())
        }
        return diff == 0
    }

    private class BoundedFileStream(
        file: File,
        offset: Long,
        private val length: Long,
    ) : InputStream() {
        private val input = FileInputStream(file)
        private var remaining = length

        init {
            input.channel.position(offset)
        }

        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = input.read()
            if (b < 0) throw EOFException("unexpected end of zip data")
            remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (remaining <= 0) return -1
            val want = minOf(len.toLong(), remaining).toInt()
            val n = input.read(b, off, want)
            if (n < 0) throw EOFException("unexpected end of zip data")
            remaining -= n
            return n
        }

        override fun available(): Int = minOf(remaining, Int.MAX_VALUE.toLong()).toInt()

        override fun close() {
            input.close()
        }
    }

    private class ZipCryptoInputStream(
        private val raw: InputStream,
        private val decoder: ZipCryptoDecoder,
        private var remaining: Long,
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = raw.read()
            if (b < 0) throw EOFException("unexpected end of encrypted zip data")
            remaining--
            return decoder.decryptByte(b.toByte()).toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (remaining <= 0) return -1
            val want = minOf(len.toLong(), remaining).toInt()
            val n = raw.read(b, off, want)
            if (n < 0) throw EOFException("unexpected end of encrypted zip data")
            for (i in off until off + n) {
                b[i] = decoder.decryptByte(b[i])
            }
            remaining -= n
            return n
        }

        override fun close() {
            raw.close()
        }
    }

    private class ZipCryptoDecoder(password: ByteArray) {
        private var key0 = 0x12345678
        private var key1 = 0x23456789
        private var key2 = 0x34567890

        init {
            for (b in password) updateKeys(b.toInt() and 0xff)
        }

        fun decryptByte(cipher: Byte): Byte {
            val temp = (key2 or 2) and 0xffff
            val k = ((temp * (temp xor 1)) ushr 8) and 0xff
            val plain = (cipher.toInt() and 0xff) xor k
            updateKeys(plain)
            return plain.toByte()
        }

        private fun updateKeys(c: Int) {
            key0 = (key0 ushr 8) xor ZIP_CRC_TABLE[(key0 xor c) and 0xff]
            key1 = key1 + (key0 and 0xff)
            key1 = key1 * 134775813 + 1
            key2 = (key2 ushr 8) xor ZIP_CRC_TABLE[(key2 xor (key1 ushr 24)) and 0xff]
        }
    }

    private class AesCtrInputStream(
        private val raw: InputStream,
        private val cipherLength: Long,
        encKey: ByteArray,
        macKey: ByteArray,
        private val expectedAuth: ByteArray,
        private val label: String,
    ) : InputStream() {
        private val cipher = Cipher.getInstance("AES/ECB/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(encKey, "AES"))
        }
        private val mac = Mac.getInstance("HmacSHA1").apply {
            init(SecretKeySpec(macKey, "HmacSHA1"))
        }
        private val counter = ByteArray(16).apply { this[0] = 1 }
        private var keystream = ByteArray(0)
        private var keyPos = 0
        private var consumed = 0L
        private var verified = false

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n <= 0) -1 else (one[0].toInt() and 0xff)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (consumed >= cipherLength) {
                verifyIfDone()
                return -1
            }
            val want = minOf(len.toLong(), cipherLength - consumed).toInt()
            val n = raw.read(b, off, want)
            if (n <= 0) throw EOFException("unexpected end of encrypted zip data")
            mac.update(b, off, n)
            var i = off
            val end = off + n
            while (i < end) {
                if (keyPos >= keystream.size) refillKeystream()
                val take = minOf(end - i, keystream.size - keyPos)
                for (j in 0 until take) {
                    b[i + j] = (b[i + j].toInt() xor keystream[keyPos + j].toInt()).toByte()
                }
                i += take
                keyPos += take
            }
            consumed += n
            if (consumed >= cipherLength) verifyIfDone()
            return n
        }

        private fun refillKeystream() {
            val blocks = 256
            val counterBlocks = ByteArray(blocks * 16)
            for (i in 0 until blocks) {
                System.arraycopy(counter, 0, counterBlocks, i * 16, 16)
                incrementLittleEndian(counter)
            }
            keystream = cipher.doFinal(counterBlocks)
            keyPos = 0
        }

        private fun verifyIfDone() {
            if (verified) return
            verified = true
            val auth = mac.doFinal()
            var diff = 0
            val n = minOf(auth.size, expectedAuth.size)
            for (i in 0 until n) {
                diff = diff or (auth[i].toInt() xor expectedAuth[i].toInt())
            }
            if (n != expectedAuth.size || diff != 0) {
                throw ZipWrongPasswordException(label)
            }
        }

        override fun close() {
            raw.close()
        }
    }

    private class VerifyInputStream(
        input: InputStream,
        private val expectedSize: Long,
        private val expectedCrc: Long,
        private val checkCrc: Boolean,
        private val onMismatch: () -> Nothing,
    ) : FilterInputStream(input) {
        private val crc = CRC32()
        private var count = 0L
        private var checked = false

        override fun read(): Int {
            val v = super.read()
            if (v < 0) {
                finish()
                return -1
            }
            crc.update(v)
            count++
            return v
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n < 0) {
                finish()
                return -1
            }
            if (n > 0) {
                crc.update(b, off, n)
                count += n
            }
            return n
        }

        private fun finish() {
            if (checked) return
            checked = true
            if (count != expectedSize || (checkCrc && crc.value != expectedCrc)) {
                onMismatch()
            }
        }
    }
}

private const val SIG_LOCAL = 0x04034b50
private const val SIG_CENTRAL = 0x02014b50
private const val SIG_EOCD = 0x06054b50
private const val SIG_ZIP64_EOCD = 0x06064b50
private const val SIG_ZIP64_LOCATOR = 0x07064b50

private const val ZIP_FLAG_ENCRYPTED = 0x0001
private const val ZIP_FLAG_DATA_DESCRIPTOR = 0x0008
private const val ZIP_FLAG_STRONG_ENCRYPTION = 0x0040
private const val ZIP_FLAG_UTF8 = 0x0800
private const val ZIP_METHOD_AES = 99
private const val AES_AUTH_LEN = 10

private val ZIP_NAME_CHARSET: Charset =
    runCatching { Charset.forName("IBM437") }.getOrDefault(StandardCharsets.ISO_8859_1)

private val ZIP_CRC_TABLE = IntArray(256) { n ->
    var c = n
    for (i in 0 until 8) {
        c = if ((c and 1) != 0) (c ushr 1) xor 0xEDB88320.toInt() else c ushr 1
    }
    c
}

private fun aesSaltLength(strength: Int): Int = when (strength) {
    1 -> 8
    2 -> 12
    3 -> 16
    else -> throw CleanerException("unsupported AES encryption strength")
}

private fun incrementLittleEndian(counter: ByteArray) {
    for (i in counter.indices) {
        val v = (counter[i].toInt() and 0xff) + 1
        counter[i] = v.toByte()
        if (v <= 0xff) return
    }
}

private fun readShort(b: ByteArray, off: Int): Int =
    (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8)

private fun readUnsignedInt(b: ByteArray, off: Int): Long =
    readShort(b, off).toLong() or (readShort(b, off + 2).toLong() shl 16)

private fun readInt(b: ByteArray, off: Int): Int =
    readShort(b, off) or (readShort(b, off + 2) shl 16)

private fun readLong(b: ByteArray, off: Int): Long =
    readUnsignedInt(b, off) or (readUnsignedInt(b, off + 4) shl 32)

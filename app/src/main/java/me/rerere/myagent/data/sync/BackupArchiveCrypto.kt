package me.rerere.myagent.data.sync

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Thrown when an encrypted backup cannot be opened with the configured password. */
class BackupPasswordException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Encrypts a finished backup archive with a user password.
 *
 * Why: the archive contains `settings.json` (every provider API key), `datastore/` and the
 * database — all in clear text. Uploading that to WebDAV/S3 means one leaked bucket equals every
 * credential the user configured. Encrypting the archive keeps the transport and the storage
 * mutually insufficient.
 *
 * Format (v2, chunked AEAD):
 * ```
 * "MABK2" | salt(16) | iv0(12) |
 * repeat: len(4, big-endian plaintext length) | AES-256-GCM(block, tag=16)
 * ```
 * Per block: nonce = iv0 with its last 4 bytes replaced by the big-endian block index, and that
 * same index is the additional authenticated data, so blocks cannot be reordered, dropped or
 * duplicated without the GCM tag failing.
 *
 * Why chunks instead of one GCM stream: on Android, `AES/GCM/NoPadding` runs through Conscrypt's
 * EVP_AEAD, which buffers the *entire* message before emitting anything. A real 500 MB archive
 * died with `OutOfMemoryError: Failed to allocate a 536870928 byte allocation` on device
 * (2026-11-11), with `CipherOutputStream` and with a hand-rolled `Cipher.update` loop alike.
 * Chunking keeps peak memory at ~3 blocks.
 *
 * PBKDF2-HMAC-SHA256, 120k iterations, 256-bit key.
 */
object BackupArchiveCrypto {
    private val MAGIC = "MABK2".toByteArray(Charsets.US_ASCII)
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val KEY_BITS = 256
    private const val PBKDF2_ITERATIONS = 120_000
    private const val TAG_BITS = 128
    private const val TAG_BYTES = TAG_BITS / 8

    /** 4 MiB: small enough that three live copies stay harmless, large enough to keep AEAD cheap. */
    private const val BLOCK_BYTES = 4 * 1024 * 1024

    /** True when [file] starts with this module's magic; plain (legacy) zips start with "PK". */
    fun isEncrypted(file: File): Boolean {
        if (!file.isFile || file.length() < MAGIC.size) return false
        val head = ByteArray(MAGIC.size)
        FileInputStream(file).use { input ->
            var read = 0
            while (read < head.size) {
                val n = input.read(head, read, head.size - read)
                if (n < 0) return false
                read += n
            }
        }
        return head.contentEquals(MAGIC)
    }

    /**
     * Encrypts [source] into [target]. [password] is charred so the caller can wipe it afterwards;
     * this function does not keep a reference.
     */
    fun encrypt(source: File, target: File, password: CharArray) {
        require(password.isNotEmpty()) { "Backup password must not be empty" }
        val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        val iv0 = ByteArray(IV_BYTES).also { SecureRandom().nextBytes(it) }
        val key = deriveKey(password, salt)
        try {
            FileOutputStream(target).use { out ->
                out.write(MAGIC)
                out.write(salt)
                out.write(iv0)
                val cipher = newCipher()
                val plain = ByteArray(BLOCK_BYTES)
                var index = 0
                FileInputStream(source).use { input ->
                    while (true) {
                        val n = readBlock(input, plain)
                        if (n == 0) break
                        val (nonce, aad) = blockParams(iv0, index)
                        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
                        cipher.updateAAD(aad)
                        val cipherText = cipher.doFinal(plain, 0, n)
                        out.writeIntBigEndian(n)
                        out.write(cipherText)
                        index++
                    }
                }
            }
        } finally {
            key.fill(0)
        }
    }

    /**
     * Decrypts [source] into [target]. Throws [BackupPasswordException] when the password is wrong
     * or the file was tampered with. The partial [target] is removed on failure, so a wrong
     * password never leaves a half-written archive behind for the restore step to trip over.
     */
    fun decrypt(source: File, target: File, password: CharArray) {
        val header = ByteArray(MAGIC.size + SALT_BYTES + IV_BYTES)
        FileInputStream(source).use { input -> readFully(input, header) }
        if (!header.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
            throw BackupPasswordException("Not an encrypted My Agent backup")
        }
        val salt = header.copyOfRange(MAGIC.size, MAGIC.size + SALT_BYTES)
        val iv0 = header.copyOfRange(MAGIC.size + SALT_BYTES, header.size)
        val key = deriveKey(password, salt)
        try {
            var ok = false
            try {
                FileOutputStream(target).use { out ->
                    FileInputStream(source).use { input ->
                        skipFully(input, header.size.toLong())
                        val cipher = newCipher()
                        var index = 0
                        while (true) {
                            val sizeBytes = ByteArray(4)
                            val first = input.read(sizeBytes, 0, 4)
                            if (first < 0) break // clean EOF: no more blocks
                            if (first != 4) readFully(input, sizeBytes, first)
                            val plainLength = sizeBytes.intBigEndian()
                            if (plainLength <= 0 || plainLength > BLOCK_BYTES) {
                                throw BackupPasswordException("Backup file is corrupt (bad block length)")
                            }
                            val cipherText = ByteArray(plainLength + TAG_BYTES)
                            readFully(input, cipherText)
                            val (nonce, aad) = blockParams(iv0, index)
                            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
                            cipher.updateAAD(aad)
                            val plain = try {
                                cipher.doFinal(cipherText)
                            } catch (e: AEADBadTagException) {
                                throw BackupPasswordException("Wrong backup password", e)
                            }
                            out.write(plain)
                            index++
                        }
                    }
                }
                ok = true
            } finally {
                if (!ok) target.delete()
            }
        } finally {
            key.fill(0)
        }
    }

    private fun newCipher() = Cipher.getInstance("AES/GCM/NoPadding")

    /** Returns (nonce, aad) for block [index]: nonce = iv0 with the trailing 4 bytes = index. */
    private fun blockParams(iv0: ByteArray, index: Int): Pair<ByteArray, ByteArray> {
        val nonce = iv0.copyOf()
        val aad = ByteArray(4)
        for (i in 0 until 4) {
            val shift = (3 - i) * 8
            nonce[IV_BYTES - 4 + i] = ((index ushr shift) and 0xFF).toByte()
            aad[i] = nonce[IV_BYTES - 4 + i]
        }
        return nonce to aad
    }

    /** Reads up to [target]'s size; returns 0 at end of stream. */
    private fun readBlock(input: FileInputStream, target: ByteArray): Int {
        var read = 0
        while (read < target.size) {
            val n = input.read(target, read, target.size - read)
            if (n < 0) break
            read += n
        }
        return read
    }

    private fun readFully(input: FileInputStream, target: ByteArray, offset: Int = 0) {
        var read = offset
        while (read < target.size) {
            val n = input.read(target, read, target.size - read)
            if (n < 0) throw BackupPasswordException("Backup file is truncated")
            read += n
        }
    }

    private fun skipFully(input: FileInputStream, count: Long) {
        var skipped = 0L
        while (skipped < count) {
            val n = input.skip(count - skipped)
            if (n <= 0) {
                // skip() may legally return 0; read instead of spinning.
                if (input.read() < 0) throw BackupPasswordException("Backup file is truncated")
                skipped++
            } else {
                skipped += n
            }
        }
    }

    private fun java.io.OutputStream.writeIntBigEndian(value: Int) {
        write(byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte()))
    }

    private fun ByteArray.intBigEndian(): Int =
        ((this[0].toInt() and 0xFF) shl 24) or ((this[1].toInt() and 0xFF) shl 16) or
            ((this[2].toInt() and 0xFF) shl 8) or (this[3].toInt() and 0xFF)

    private fun deriveKey(password: CharArray, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password, salt, PBKDF2_ITERATIONS, KEY_BITS)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }
}

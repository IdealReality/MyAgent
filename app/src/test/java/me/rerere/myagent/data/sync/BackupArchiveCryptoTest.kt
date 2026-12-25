package me.rerere.myagent.data.sync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The backup archive carries `settings.json` (every provider API key), the Datastore files and the
 * database. These tests pin the contract that makes an uploaded copy useless without the password.
 */
class BackupArchiveCryptoTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun payload(bytes: ByteArray = ByteArray(4096) { (it % 251).toByte() }): File =
        tmp.newFile("payload.zip").apply { writeBytes(bytes) }

    @Test
    fun `round trip restores the exact bytes`() {
        val source = payload()
        val expected = source.readBytes()
        val encrypted = tmp.newFile("payload.enc")

        BackupArchiveCrypto.encrypt(source, encrypted, "correct horse battery staple".toCharArray())
        assertTrue(BackupArchiveCrypto.isEncrypted(encrypted))
        assertNotEquals(expected.size.toLong(), encrypted.length())

        val decrypted = tmp.newFile("payload.out")
        BackupArchiveCrypto.decrypt(encrypted, decrypted, "correct horse battery staple".toCharArray())
        assertArrayEquals(expected, decrypted.readBytes())
    }

    @Test
    fun `a plain zip is not reported as encrypted`() {
        assertFalse(BackupArchiveCrypto.isEncrypted(payload()))
    }

    @Test
    fun `wrong password is reported as such, not as a corrupt archive`() {
        val source = payload()
        val encrypted = tmp.newFile("payload.enc")
        BackupArchiveCrypto.encrypt(source, encrypted, "right".toCharArray())

        val out = tmp.newFile("payload.out")
        val failure = runCatching {
            BackupArchiveCrypto.decrypt(encrypted, out, "wrong".toCharArray())
        }.exceptionOrNull()

        assertTrue("expected BackupPasswordException, got $failure", failure is BackupPasswordException)
    }

    @Test
    fun `payload larger than one chunk round trips byte for byte`() {
        // 16 MiB forces the hand-rolled chunked cipher path (64 KiB chunks) instead of a single
        // update, which is what a real archive of several hundred MB does.
        val random = java.util.Random(7)
        val bytes = ByteArray(16 shl 20).also { random.nextBytes(it) }
        val source = tmp.newFile("big.zip").apply { writeBytes(bytes) }
        val encrypted = tmp.newFile("big.enc")

        BackupArchiveCrypto.encrypt(source, encrypted, "pw".toCharArray())
        val decrypted = tmp.newFile("big.out")
        BackupArchiveCrypto.decrypt(encrypted, decrypted, "pw".toCharArray())

        assertArrayEquals(bytes, decrypted.readBytes())
    }

    @Test
    fun `wrong password does not leave a partial archive behind`() {
        val source = payload()
        val encrypted = tmp.newFile("payload.enc")
        BackupArchiveCrypto.encrypt(source, encrypted, "right".toCharArray())
        val out = File(tmp.root, "partial.out")

        runCatching { BackupArchiveCrypto.decrypt(encrypted, out, "wrong".toCharArray()) }

        assertFalse("partial output must be deleted", out.exists())
    }

    @Test
    fun `empty password is rejected up front`() {
        val source = payload()
        val out = tmp.newFile("payload.enc")
        val failure = runCatching { BackupArchiveCrypto.encrypt(source, out, CharArray(0)) }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $failure", failure is IllegalArgumentException)
    }
}

package dev.leocode.core.secrets

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Gate 9: the Keystore path can only fail on a device, not on the JVM (Task 20's
 * `CALLER_NONCE_PROHIBITED` defect was invisible to every unit test). These
 * tests run against the real `AndroidKeyStore` on hardware.
 */
@RunWith(AndroidJUnit4::class)
class SecretStoreInstrumentedTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun keystore_cipher_round_trips_and_uses_a_random_iv() {
        val cipher = AndroidSecretCipher(log = {})
        val plaintext = "correct horse battery staple".toByteArray()

        val first = cipher.seal(plaintext)
        val second = cipher.seal(plaintext)

        assertArrayEquals(plaintext, cipher.open(first))
        assertArrayEquals("a fresh IV per seal", plaintext, cipher.open(second))
        assertFalse("two seals must not be identical", first.contentEquals(second))
        assertTrue("LCS1 header", String(first.copyOfRange(0, 4), Charsets.US_ASCII) == "LCS1")
    }

    @Test
    fun corrupt_and_foreign_blobs_are_rejected() {
        val cipher = AndroidSecretCipher(log = {})

        val corrupt = cipher.seal("secret".toByteArray()).also {
            it[it.size - 1] = (it[it.size - 1].toInt() xor 0x01).toByte()
        }
        try {
            cipher.open(corrupt)
            fail("a tampered blob must not open")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("corrupt"))
        }

        try {
            cipher.open("not a leocode blob at all, definitely long enough!".toByteArray())
            fail("a foreign blob must not open")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("not a LeoCode secret blob"))
        }
    }

    @Test
    fun file_store_keeps_only_ciphertext_on_disk() {
        val root = File(context.cacheDir, "secretstore-${UUID.randomUUID()}")
        val store = FileSecretStore(root, AndroidSecretCipher(log = {}))
        try {
            val secret = "token-abc123".toByteArray()
            store.put("token:example.com", secret)

            assertTrue(store.has("token:example.com"))
            assertArrayEquals(secret, store.get("token:example.com"))
            assertTrue(store.ids().contains("token:example.com"))
            assertFalse("no plaintext on disk", store.ids().isEmpty())

            val blob = root.listFiles()!!.single().readBytes()
            assertFalse(
                "ciphertext must not contain the plaintext",
                String(blob, Charsets.ISO_8859_1).contains("token-abc123")
            )

            assertTrue(store.delete("token:example.com"))
            assertNull(store.get("token:example.com"))
        } finally {
            root.deleteRecursively()
        }
    }
}

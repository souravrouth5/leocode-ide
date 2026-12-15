package dev.leocode.ssh

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Gate 9: Android 12+ ships a stub `BC` provider without SHA-256, which broke
 * keygen and every SSH connection on D2. Only a device can prove the bundled
 * BouncyCastle replaces that stub (Task 23).
 */
@RunWith(AndroidJUnit4::class)
class SshCryptoInstrumentedTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun bouncy_castle_provider_has_sha256() {
        Crypto.ensureProviders(File(context.filesDir, "crypto-test-home"))

        // The platform "BC" is a stub on Android 12+; assert which provider won,
        // because on Android 9 the stub already has SHA-256 (that alone proves
        // nothing about the fix).
        val provider = MessageDigest.getInstance("SHA-256", "BC").provider
        assertEquals(
            "org.bouncycastle.jce.provider.BouncyCastleProvider",
            provider.javaClass.name
        )
        assertEquals(32, MessageDigest.getInstance("SHA-256", "BC").digest("leocode".toByteArray()).size)
    }

    @Test
    fun ed25519_keys_encode_and_fingerprint_with_sha256() {
        Crypto.ensureProviders(File(context.filesDir, "crypto-test-home"))

        val pair = Crypto.generateEd25519()
        val line = Crypto.encodePublic(pair.public)
        assertTrue("OpenSSH line", line.startsWith("ssh-ed25519 "))

        val fingerprint = Crypto.fingerprintOfLine(line)
        assertTrue("SHA-256 fingerprint, got $fingerprint", fingerprint.startsWith("SHA256:"))

        val pkcs8 = Crypto.encodePrivate(pair)
        val restored = Crypto.decodePrivate("ed25519", pkcs8)
        assertArrayEquals(pkcs8, restored.encoded)
    }

    @Test
    fun passphrase_blob_round_trips_and_rejects_the_wrong_passphrase() {
        Crypto.ensureProviders(File(context.filesDir, "crypto-test-home"))
        val key = Crypto.encodePrivate(Crypto.generateEd25519())

        val blob = Crypto.sealWithPassphrase(key, "hunter2".toCharArray())
        assertArrayEquals(key, Crypto.openWithPassphrase(blob, "hunter2".toCharArray()))

        try {
            Crypto.openWithPassphrase(blob, "wrong".toCharArray())
            fail("a wrong passphrase must not open the key")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("wrong passphrase"))
        }
    }
}

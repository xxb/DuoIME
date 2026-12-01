// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.runtime.voice

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AndroidKeystoreSecretStoreTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private class SoftwareAesGcmCipher : VoiceSecretCipher {
        private val random = SecureRandom()
        var resetCount: Int = 0
        var failNextEncryptOnce: Boolean = false
        var failNextDecryptWith: Throwable? = null
        private var key: SecretKey = generateKey()

        private fun generateKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

        override fun encrypt(plaintext: ByteArray): ByteArray {
            if (failNextEncryptOnce) {
                failNextEncryptOnce = false
                throw GeneralSecurityException("Simulated invalidated keystore key")
            }
            val iv = ByteArray(12).also(random::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            val ct = cipher.doFinal(plaintext)
            return ByteArray(iv.size + ct.size).apply {
                System.arraycopy(iv, 0, this, 0, iv.size)
                System.arraycopy(ct, 0, this, iv.size, ct.size)
            }
        }

        override fun decrypt(blob: ByteArray): ByteArray {
            failNextDecryptWith?.let { err ->
                failNextDecryptWith = null
                throw err
            }
            if (blob.size <= 28) throw GeneralSecurityException("Truncated")
            val iv = blob.copyOfRange(0, 12)
            val ct = blob.copyOfRange(12, blob.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            return cipher.doFinal(ct)
        }

        override fun resetKey() {
            resetCount++
            key = generateKey()
        }
    }

    @Test
    fun roundTripEncryptsSecretsWith0600PermissionsAndDeletesFileWhenCleared() {
        val secretFile = File(tempFolder.root, "duoime/voice/secrets.enc")
        val cipher = SoftwareAesGcmCipher()
        val store: DuoImeVoiceSecretStore = AndroidKeystoreSecretStore(secretFile, cipher)

        assertFalse(store.hasSttApiKey())
        assertFalse(store.hasPolishApiKey())
        assertEquals(VoiceSecretReadResult.Loaded(VoiceOnlineSecrets()), store.readSecretsResult())

        assertTrue(store.saveSttApiKey("  sk-stt-secret-123  "))
        assertTrue(store.savePolishApiKey("sk-polish-secret-456"))
        assertTrue(secretFile.isFile)

        val diskText = secretFile.readText(Charsets.UTF_8)
        assertFalse(diskText.contains("sk-stt-secret-123"))
        assertFalse(diskText.contains("sk-polish-secret-456"))

        val perms = Files.getPosixFilePermissions(secretFile.toPath())
        assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), perms)

        // Fresh store instance decrypts the same file cleanly
        val reloaded = AndroidKeystoreSecretStore(secretFile, cipher)
        val secrets = (reloaded.readSecretsResult() as VoiceSecretReadResult.Loaded).secrets
        assertEquals("sk-stt-secret-123", secrets.sttApiKey)
        assertEquals("sk-polish-secret-456", secrets.polishApiKey)

        assertTrue(store.clearSttApiKey())
        assertFalse(store.hasSttApiKey())
        assertTrue(store.hasPolishApiKey())
        assertTrue(secretFile.isFile)

        assertTrue(store.clearPolishApiKey())
        assertFalse(store.hasPolishApiKey())
        assertFalse(secretFile.exists())
    }

    @Test
    fun transientFaultsPreserveSecretsWhileCorruptionAndKeyInvalidationRecover() {
        val secretFile = File(tempFolder.root, "duoime/voice/secrets.enc")
        val cipher = SoftwareAesGcmCipher()
        val store = AndroidKeystoreSecretStore(secretFile, cipher)

        // Control chars fail closed
        assertFalse(store.saveSttApiKey("sk-bad\r\nHeader: 1"))
        assertFalse(store.savePolishApiKey("sk-bad\u0000key"))
        assertTrue(store.saveSttApiKey("sk-initial"))

        // Transient ProviderException and IOException must NOT delete secrets or reset key
        cipher.failNextDecryptWith = ProviderException("Transient daemon fault")
        val fresh1 = AndroidKeystoreSecretStore(secretFile, cipher)
        assertEquals(VoiceSecretReadResult.TransientUnavailable, fresh1.readSecretsResult())
        assertTrue(secretFile.isFile)
        assertEquals(0, cipher.resetCount)

        cipher.failNextDecryptWith = IOException("Transient read IO error")
        val fresh2 = AndroidKeystoreSecretStore(secretFile, cipher)
        assertEquals(VoiceSecretReadResult.TransientUnavailable, fresh2.readSecretsResult())
        assertTrue(secretFile.isFile)
        assertEquals(0, cipher.resetCount)

        val recovered = fresh2.readSecretsResult()
        assertEquals("sk-initial", (recovered as VoiceSecretReadResult.Loaded).secrets.sttApiKey)

        // Tampered ciphertext wipes file and resets key
        secretFile.writeText("not-valid-base64-or-aead!!!", Charsets.UTF_8)
        val corrupt = AndroidKeystoreSecretStore(secretFile, cipher)
        assertEquals(VoiceSecretReadResult.Loaded(VoiceOnlineSecrets()), corrupt.readSecretsResult())
        assertFalse(secretFile.exists())
        assertEquals(1, cipher.resetCount)

        // Invalidated key on encrypt retries once after resetKey()
        cipher.failNextEncryptOnce = true
        assertTrue(corrupt.saveSttApiKey("sk-recovered"))
        assertEquals(2, cipher.resetCount)
        assertEquals("sk-recovered", (corrupt.readSecretsResult() as VoiceSecretReadResult.Loaded).secrets.sttApiKey)
    }
}

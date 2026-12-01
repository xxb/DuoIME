// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.voice

import dev.duoime.runtime.voice.AndroidKeystoreSecretStore
import dev.duoime.runtime.voice.VoiceOnlineSecrets
import dev.duoime.runtime.voice.VoiceSecretCipher
import dev.duoime.runtime.voice.VoiceSecretReadResult
import java.io.File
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

    private class SoftwareAesGcmTestCipher : VoiceSecretCipher {
        private val random = SecureRandom()
        var resetCount: Int = 0
        var failNextEncryptOnce: Boolean = false
        var failNextDecryptTransientOnce: Boolean = false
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
            if (failNextDecryptTransientOnce) {
                failNextDecryptTransientOnce = false
                throw ProviderException("Simulated transient keystore daemon fault")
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
    fun roundTripEncryptsSecretsWithOwnerOnlyPermissionsAndDeletesFileWhenCleared() {
        val secretFile = File(tempFolder.root, "duoime/voice/secrets.enc")
        val cipher = SoftwareAesGcmTestCipher()
        val store = AndroidKeystoreSecretStore(secretFile, cipher)

        assertFalse(store.hasSttApiKey())
        assertFalse(store.hasPolishApiKey())
        assertEquals(VoiceSecretReadResult.Loaded(VoiceOnlineSecrets()), store.readSecretsResult())

        assertTrue(store.saveSttApiKey("  sk-stt-secret-123  "))
        assertTrue(store.savePolishApiKey("sk-polish-secret-456"))
        assertTrue(secretFile.isFile)

        // Ciphertext on disk must never contain plaintext keys
        val diskText = secretFile.readText(Charsets.UTF_8)
        assertFalse(diskText.contains("sk-stt-secret-123"))
        assertFalse(diskText.contains("sk-polish-secret-456"))

        // POSIX permissions must be owner-only (0600)
        val perms = Files.getPosixFilePermissions(secretFile.toPath())
        assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), perms)

        val read = (store.readSecretsResult() as VoiceSecretReadResult.Loaded).secrets
        assertEquals("sk-stt-secret-123", read.sttApiKey)
        assertEquals("sk-polish-secret-456", read.polishApiKey)
        assertTrue(store.hasSttApiKey())
        assertTrue(store.hasPolishApiKey())

        // Clearing one key preserves the other; clearing both deletes secrets.enc
        assertTrue(store.clearSttApiKey())
        assertFalse(store.hasSttApiKey())
        assertEquals(
            "sk-polish-secret-456",
            (store.readSecretsResult() as VoiceSecretReadResult.Loaded).secrets.polishApiKey
        )
        assertTrue(secretFile.isFile)

        assertTrue(store.clearPolishApiKey())
        assertFalse(store.hasPolishApiKey())
        assertFalse("Clearing all secrets must remove secrets.enc", secretFile.exists())
    }

    @Test
    fun corruptedFileAndInvalidatedKeyRecoverGracefullyWithoutCrashing() {
        val secretFile = File(tempFolder.root, "duoime/voice/secrets.enc")
        val cipher = SoftwareAesGcmTestCipher()
        val store = AndroidKeystoreSecretStore(secretFile, cipher)

        // Control characters in API keys are rejected fail-closed
        assertFalse(store.saveSttApiKey("sk-bad\r\nX-Injected: 1"))
        assertFalse(store.savePolishApiKey("sk-bad\u0000key"))

        assertTrue(store.saveSttApiKey("sk-initial"))
        // Transient ProviderException on fresh store surfaces TransientUnavailable (never downgrades
        // silently to unauthenticated empty secrets, and does NOT wipe secrets.enc or reset key)
        cipher.failNextDecryptTransientOnce = true
        val freshStore = AndroidKeystoreSecretStore(secretFile, cipher)
        assertEquals(VoiceSecretReadResult.TransientUnavailable, freshStore.readSecretsResult())
        assertTrue("Transient ProviderException must NOT delete secrets.enc", secretFile.isFile)
        assertEquals("Transient ProviderException must NOT reset key", 0, cipher.resetCount)
        val recoveredRead = freshStore.readSecretsResult()
        assertTrue(recoveredRead is VoiceSecretReadResult.Loaded)
        assertEquals("sk-initial", (recoveredRead as VoiceSecretReadResult.Loaded).secrets.sttApiKey)

        // Tamper with ciphertext -> AEADBadTagException -> graceful wipe + resetKey
        secretFile.writeText("not-valid-base64-or-aead!!!", Charsets.UTF_8)
        val corruptStore = AndroidKeystoreSecretStore(secretFile, cipher)
        assertEquals(VoiceSecretReadResult.Loaded(VoiceOnlineSecrets()), corruptStore.readSecretsResult())
        assertFalse("Corrupted secrets file must be wiped on recovery", secretFile.exists())
        assertEquals(1, cipher.resetCount)

        // Key invalidation on encrypt retries once after resetKey() and succeeds
        cipher.failNextEncryptOnce = true
        assertTrue(corruptStore.saveSttApiKey("sk-recovered"))
        assertEquals(2, cipher.resetCount)
        assertEquals(
            "sk-recovered",
            (corruptStore.readSecretsResult() as VoiceSecretReadResult.Loaded).secrets.sttApiKey
        )
    }
}

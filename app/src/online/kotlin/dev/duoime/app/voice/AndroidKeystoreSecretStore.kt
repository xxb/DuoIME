// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.app.voice

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Decrypted in-memory snapshot of optional API keys for the `online` flavor.
 * Never persisted in `SharedPreferences`, logs, backups, or `DuoImeSettings`.
 */
internal data class VoiceOnlineSecrets(
    val sttApiKey: String = "",
    val polishApiKey: String = ""
) {
    val hasSttApiKey: Boolean
        get() = sttApiKey.isNotEmpty()

    val hasPolishApiKey: Boolean
        get() = polishApiKey.isNotEmpty()
}

/**
 * Distinguishes a genuinely empty/loaded secret snapshot from a transient Keystore or storage
 * fault so callers fail closed instead of downgrading to unauthenticated requests.
 */
internal sealed interface VoiceSecretReadResult {
    data class Loaded(val secrets: VoiceOnlineSecrets) : VoiceSecretReadResult

    data object TransientUnavailable : VoiceSecretReadResult
}

/**
 * Pure-JVM testable AEAD cipher seam for [AndroidKeystoreSecretStore].
 */
internal interface VoiceSecretCipher {
    fun encrypt(plaintext: ByteArray): ByteArray

    fun decrypt(blob: ByteArray): ByteArray

    fun resetKey()
}

/**
 * Zero-dependency AES-256-GCM cipher backed directly by platform `AndroidKeyStore` (API 26+).
 */
internal class AndroidKeystoreAesGcmCipher(
    private val keyAlias: String = DEFAULT_KEY_ALIAS
) : VoiceSecretCipher {
    override fun encrypt(plaintext: ByteArray): ByteArray {
        val secretKey = getOrCreateSecretKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        require(iv.size == GCM_IV_BYTES) { "Unexpected GCM IV length: ${iv.size}" }
        val ciphertext = cipher.doFinal(plaintext)
        return ByteArray(iv.size + ciphertext.size).apply {
            System.arraycopy(iv, 0, this, 0, iv.size)
            System.arraycopy(ciphertext, 0, this, iv.size, ciphertext.size)
        }
    }

    override fun decrypt(blob: ByteArray): ByteArray {
        if (blob.size <= GCM_IV_BYTES + GCM_TAG_BYTES) {
            throw GeneralSecurityException("Encrypted secret payload is truncated")
        }
        val secretKey = getExistingSecretKey()
            ?: throw GeneralSecurityException("AndroidKeyStore secret key is unavailable")
        val iv = blob.copyOfRange(0, GCM_IV_BYTES)
        val ciphertext = blob.copyOfRange(GCM_IV_BYTES, blob.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(ciphertext)
    }

    override fun resetKey() {
        runCatching {
            val ks = loadKeyStore()
            if (ks.containsAlias(keyAlias)) {
                ks.deleteEntry(keyAlias)
            }
        }
    }

    private fun getExistingSecretKey(): SecretKey? {
        val ks = loadKeyStore()
        return ks.getKey(keyAlias, null) as? SecretKey
    }

    private fun getOrCreateSecretKey(): SecretKey {
        getExistingSecretKey()?.let { return it }
        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(KEY_SIZE_BITS)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun loadKeyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER).apply {
        load(null)
    }

    companion object {
        private const val ANDROID_KEYSTORE_PROVIDER: String = "AndroidKeyStore"
        private const val TRANSFORMATION: String = "AES/GCM/NoPadding"
        private const val KEY_SIZE_BITS: Int = 256
        internal const val GCM_IV_BYTES: Int = 12
        internal const val GCM_TAG_BITS: Int = 128
        internal const val GCM_TAG_BYTES: Int = GCM_TAG_BITS / 8
        internal const val DEFAULT_KEY_ALIAS: String = "duoime_voice_secrets_v1"
    }
}

@Serializable
private data class SecretStorePayload(
    val sttApiKey: String = "",
    val polishApiKey: String = ""
)

/**
 * Hardware/OS-backed encrypted store for optional online STT / LLM API keys.
 *
 * Writes `Base64(12B IV || AES-256-GCM ciphertext)` atomically into
 * `noBackupFilesDir/duoime/voice/secrets.enc` with owner-only (`0600`) file permissions set before
 * writing secret bytes. Recovers cleanly from permanent crypto/format corruption while preserving
 * stored keys across transient I/O or keystore daemon faults.
 */
internal class AndroidKeystoreSecretStore internal constructor(
    private val secretFile: File,
    private val cipher: VoiceSecretCipher
) {
    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true }
    private var cachedSecrets: VoiceOnlineSecrets? = null

    fun readSecretsResult(): VoiceSecretReadResult = synchronized(lock) {
        cachedSecrets?.let { return@synchronized VoiceSecretReadResult.Loaded(it) }
        readSecretsUnlocked()
    }

    fun readSecrets(): VoiceOnlineSecrets = when (val res = readSecretsResult()) {
        is VoiceSecretReadResult.Loaded -> res.secrets
        VoiceSecretReadResult.TransientUnavailable -> VoiceOnlineSecrets()
    }

    fun hasSttApiKey(): Boolean = readSecrets().hasSttApiKey

    fun hasPolishApiKey(): Boolean = readSecrets().hasPolishApiKey

    fun saveSttApiKey(apiKey: String): Boolean {
        val trimmed = apiKey.trim()
        if (hasDisallowedControlChars(trimmed)) return false
        return updateSecrets { current -> current.copy(sttApiKey = trimmed) }
    }

    fun clearSttApiKey(): Boolean = updateSecrets { current -> current.copy(sttApiKey = "") }

    fun savePolishApiKey(apiKey: String): Boolean {
        val trimmed = apiKey.trim()
        if (hasDisallowedControlChars(trimmed)) return false
        return updateSecrets { current -> current.copy(polishApiKey = trimmed) }
    }

    fun clearPolishApiKey(): Boolean = updateSecrets { current -> current.copy(polishApiKey = "") }

    @Suppress("TooGenericExceptionCaught")
    private fun updateSecrets(transform: (VoiceOnlineSecrets) -> VoiceOnlineSecrets): Boolean = synchronized(lock) {
        val current = cachedSecrets ?: when (val res = readSecretsUnlocked()) {
            is VoiceSecretReadResult.Loaded -> res.secrets
            VoiceSecretReadResult.TransientUnavailable -> return@synchronized false
        }
        val updated = transform(current)
        if (!updated.hasSttApiKey && !updated.hasPolishApiKey) {
            val deleted = deleteSecretFileLocked()
            if (deleted) cachedSecrets = VoiceOnlineSecrets()
            return@synchronized deleted
        }
        try {
            writeSecretsLocked(updated)
            cachedSecrets = updated
            true
        } catch (_: GeneralSecurityException) {
            // If Keystore key was permanently invalidated (e.g. lockscreen reset), regenerate once.
            cipher.resetKey()
            runCatching {
                writeSecretsLocked(updated)
                cachedSecrets = updated
                true
            }.getOrDefault(false)
        } catch (_: IOException) {
            false
        } catch (_: ProviderException) {
            false
        }
    }

    private fun readSecretsUnlocked(): VoiceSecretReadResult {
        if (!secretFile.isFile) {
            val empty = VoiceOnlineSecrets()
            cachedSecrets = empty
            return VoiceSecretReadResult.Loaded(empty)
        }
        return try {
            val encoded = secretFile.readText(Charsets.UTF_8).trim()
            if (encoded.isEmpty()) {
                val empty = VoiceOnlineSecrets()
                cachedSecrets = empty
                return VoiceSecretReadResult.Loaded(empty)
            }
            val plaintext = cipher.decrypt(Base64.getDecoder().decode(encoded))
            val parsed = try {
                val payload = json.decodeFromString<SecretStorePayload>(plaintext.toString(Charsets.UTF_8))
                VoiceOnlineSecrets(
                    sttApiKey = payload.sttApiKey.trim(),
                    polishApiKey = payload.polishApiKey.trim()
                )
            } finally {
                plaintext.fill(0)
            }
            cachedSecrets = parsed
            VoiceSecretReadResult.Loaded(parsed)
        } catch (_: GeneralSecurityException) {
            recoverCorruptStoreLocked()
            VoiceSecretReadResult.Loaded(VoiceOnlineSecrets())
        } catch (_: IllegalArgumentException) {
            recoverCorruptStoreLocked()
            VoiceSecretReadResult.Loaded(VoiceOnlineSecrets())
        } catch (_: SerializationException) {
            recoverCorruptStoreLocked()
            VoiceSecretReadResult.Loaded(VoiceOnlineSecrets())
        } catch (_: IOException) {
            // Transient storage error: do NOT delete secrets.enc or reset key.
            VoiceSecretReadResult.TransientUnavailable
        } catch (_: ProviderException) {
            // Transient Keystore daemon error: do NOT delete secrets.enc or reset key.
            VoiceSecretReadResult.TransientUnavailable
        }
    }

    private fun writeSecretsLocked(secrets: VoiceOnlineSecrets) {
        val parent = secretFile.parentFile
        if (parent != null) {
            parent.mkdirs()
            applyOwnerOnlyDirPerms(parent)
        }
        val payload = SecretStorePayload(
            sttApiKey = secrets.sttApiKey,
            polishApiKey = secrets.polishApiKey
        )
        val plaintext = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
        val encoded = try {
            Base64.getEncoder().encodeToString(cipher.encrypt(plaintext))
        } finally {
            plaintext.fill(0)
        }
        val tmp = File(secretFile.parentFile, "${secretFile.name}.tmp")
        try {
            if (tmp.exists()) tmp.delete()
            tmp.createNewFile()
            applyOwnerOnlyFilePerms(tmp)
            tmp.writeText(encoded, Charsets.UTF_8)
            moveAtomicOrReplace(tmp, secretFile)
            applyOwnerOnlyFilePerms(secretFile)
        } finally {
            if (tmp.exists()) {
                runCatching { tmp.delete() }
            }
        }
    }

    private fun recoverCorruptStoreLocked() {
        deleteSecretFileLocked()
        cipher.resetKey()
        cachedSecrets = VoiceOnlineSecrets()
    }

    private fun deleteSecretFileLocked(): Boolean = !secretFile.exists() || secretFile.delete()

    private fun hasDisallowedControlChars(value: String): Boolean =
        value.any { ch -> ch.code < 0x20 || ch.code == 0x7F }

    private fun applyOwnerOnlyFilePerms(file: File) {
        file.setReadable(false, false)
        file.setReadable(true, true)
        file.setWritable(false, false)
        file.setWritable(true, true)
        file.setExecutable(false, false)
    }

    private fun applyOwnerOnlyDirPerms(dir: File) {
        dir.setReadable(false, false)
        dir.setReadable(true, true)
        dir.setWritable(false, false)
        dir.setWritable(true, true)
        dir.setExecutable(false, false)
        dir.setExecutable(true, true)
    }

    private fun moveAtomicOrReplace(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: Throwable) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        private const val SECRET_RELATIVE_PATH: String = "duoime/voice/secrets.enc"

        @Volatile
        private var instance: AndroidKeystoreSecretStore? = null

        fun get(context: Context): AndroidKeystoreSecretStore = instance ?: synchronized(this) {
            instance ?: AndroidKeystoreSecretStore(
                secretFile = File(context.applicationContext.noBackupFilesDir, SECRET_RELATIVE_PATH),
                cipher = AndroidKeystoreAesGcmCipher()
            ).also { instance = it }
        }
    }
}

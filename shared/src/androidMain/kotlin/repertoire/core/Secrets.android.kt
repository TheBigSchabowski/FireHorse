package repertoire.core

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
private const val KEY_ALIAS = "firehorse_ssh_secrets"
private const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
private const val GCM_TAG_BITS = 128
private const val PREFIX_V1 = "enc1:"

/**
 * Encrypts SSH credentials with an AES-256-GCM key held inside the Android KeyStore so passwords
 * and private keys never sit in plaintext in app-private storage.
 */
actual fun sealSecret(plain: String): String {
    if (plain.isEmpty()) return ""
    val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
    val iv = cipher.iv
    val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
    // Frame as [1-byte IV length][IV][ciphertext+tag] so decoding stays self-describing.
    val payload = ByteArray(1 + iv.size + ciphertext.size)
    payload[0] = iv.size.toByte()
    iv.copyInto(payload, destinationOffset = 1)
    ciphertext.copyInto(payload, destinationOffset = 1 + iv.size)
    return PREFIX_V1 + Base64.getEncoder().encodeToString(payload)
}

/**
 * Decrypts payloads produced by [sealSecret]; falls back to returning plain JSON if a file is not
 * prefixed (e.g. during tests or legacy migration).
 */
actual fun unsealSecret(stored: String): String {
    if (!stored.startsWith(PREFIX_V1)) return stored
    val payload = Base64.getDecoder().decode(stored.removePrefix(PREFIX_V1))
    val ivLen = payload[0].toInt() and 0xFF
    val iv = payload.copyOfRange(1, 1 + ivLen)
    val ciphertext = payload.copyOfRange(1 + ivLen, payload.size)
    val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
    cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
    return cipher.doFinal(ciphertext).decodeToString()
}

private fun getOrCreateKey(): SecretKey {
    val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
    (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
    val spec = KeyGenParameterSpec.Builder(
        KEY_ALIAS,
        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
    )
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .build()
    generator.init(spec)
    return generator.generateKey()
}

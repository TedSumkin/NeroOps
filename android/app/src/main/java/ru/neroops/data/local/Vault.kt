package ru.neroops.data.local

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The room row contains only an IV and authenticated ciphertext. */
object Vault {
    private const val PROVIDER = "AndroidKeyStore"
    private const val MODE = "AES/GCM/NoPadding"

    private fun alias(profile: String) = "neroops.login.$profile"

    private fun keys() = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun existing(profile: String) = keys().getKey(alias(profile), null) as? SecretKey

    @Synchronized
    fun seal(profile: String, password: String): String {
        val key =
            existing(profile)
                ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
                    init(
                        KeyGenParameterSpec.Builder(
                                alias(profile),
                                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                            )
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(256)
                            .build()
                    )
                    generateKey()
                }
        val cipher = Cipher.getInstance(MODE)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(profile.toByteArray())
        return Base64.encodeToString(
            cipher.iv + cipher.doFinal(password.toByteArray()),
            Base64.NO_WRAP,
        )
    }

    fun open(profile: String, sealed: String): String {
        val bytes = Base64.decode(sealed, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(MODE)
        cipher.init(
            Cipher.DECRYPT_MODE,
            checkNotNull(existing(profile)),
            GCMParameterSpec(128, bytes, 0, 12),
        )
        cipher.updateAAD(profile.toByteArray())
        return cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString()
    }

    @Synchronized
    fun forget(profile: String) {
        keys().deleteEntry(alias(profile))
    }
}

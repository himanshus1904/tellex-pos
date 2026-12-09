package com.tellex.pos.data.db

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.tellex.pos.core.Crypto
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Generates a random 32-byte SQLCipher passphrase once, and stores it wrapped (AES-GCM) by a
 * non-exportable Android Keystore key. The plain passphrase only ever lives in memory.
 */
class DbKeyStore(private val context: Context) {
    private val alias = "tellex_db_wrap_key"
    private val file: File get() = File(context.noBackupFilesDir, "dbkey.bin")

    @Synchronized
    fun getOrCreatePassphrase(): ByteArray {
        val f = file
        if (f.exists()) {
            val blob = f.readBytes()
            return unwrap(blob)
        }
        val pass = Crypto.randomBytes(32)
        val tmp = File(f.parentFile, "dbkey.bin.tmp")
        tmp.writeBytes(wrap(pass))
        if (!tmp.renameTo(f)) error("Could not store database key")
        return pass
    }

    private fun keystoreKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun wrap(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, keystoreKey())
        return c.iv + c.doFinal(plain)
    }

    private fun unwrap(blob: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, blob, 0, 12))
        return c.doFinal(blob, 12, blob.size - 12)
    }
}

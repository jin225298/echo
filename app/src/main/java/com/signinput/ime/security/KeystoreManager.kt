package com.signinput.ime.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore 密钥管理
 *
 * 架构说明（ARCH §4.1）：
 * - 使用 Android Keystore 存储 SQLCipher 数据库加密密钥
 * - AndroidKeyStore 保护的密钥 key.encoded 返回 null（硬件安全芯片不暴露原始密钥材料）
 * - 正确做法：生成随机 passphrase，用 Keystore 密钥加密后存入 SharedPreferences
 * - 每次需要时用 Keystore 密钥解密，将 passphrase 传给 SQLCipher
 * - AES-256-GCM 算法
 */
object KeystoreManager {

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS_DB = "signinput_db_key"
    private const val KEY_SIZE = 256

    private const val PREFS_NAME = "keystore_prefs"
    private const val KEY_ENCRYPTED_PASSPHRASE = "encrypted_db_passphrase"
    private const val KEY_ENCRYPTED_IV = "encrypted_db_iv"

    /** SQLCipher passphrase 长度（字节） */
    private const val PASSPHRASE_SIZE = 32

    /**
     * 获取或创建数据库加密 passphrase
     *
     * 修复 BUG-003：AndroidKeyStore 硬件保护密钥的 key.encoded 返回 null，
     * 无法直接作为 passphrase 传给 SQLCipher。
     *
     * 正确方案（密钥包装模式）：
     * 1. 首次调用：生成随机 passphrase → 用 Keystore 密钥加密 → 存入 SharedPreferences
     * 2. 后续调用：从 SharedPreferences 读取加密 passphrase → 用 Keystore 密钥解密 → 返回
     *
     * @return 32 字节 passphrase，可直接传给 SQLCipher
     */
    fun getOrCreateDatabasePassphrase(context: Context): ByteArray {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val encryptedPassphrase = prefs.getString(KEY_ENCRYPTED_PASSPHRASE, null)
        val encryptedIv = prefs.getString(KEY_ENCRYPTED_IV, null)

        val keystoreKey = getOrCreateKeystoreKey()

        return if (encryptedPassphrase != null && encryptedIv != null) {
            // 已有加密 passphrase，用 Keystore 密钥解密后返回
            decryptPassphrase(
                keystoreKey = keystoreKey,
                encryptedData = Base64.decode(encryptedPassphrase, Base64.DEFAULT),
                iv = Base64.decode(encryptedIv, Base64.DEFAULT)
            )
        } else {
            // 首次使用：生成随机 passphrase 并加密存储
            val passphrase = ByteArray(PASSPHRASE_SIZE).also { SecureRandom().nextBytes(it) }
            val (encrypted, iv) = encryptPassphrase(keystoreKey, passphrase)

            prefs.edit()
                .putString(KEY_ENCRYPTED_PASSPHRASE, Base64.encodeToString(encrypted, Base64.DEFAULT))
                .putString(KEY_ENCRYPTED_IV, Base64.encodeToString(iv, Base64.DEFAULT))
                .apply()

            passphrase
        }
    }

    /**
     * 使用 Keystore 密钥加密 passphrase（AES-GCM）
     *
     * @return Pair<加密数据, IV>
     */
    private fun encryptPassphrase(key: SecretKey, passphrase: ByteArray): Pair<ByteArray, ByteArray> {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val encrypted = cipher.doFinal(passphrase)
        return Pair(encrypted, cipher.iv)
    }

    /**
     * 使用 Keystore 密钥解密 passphrase（AES-GCM）
     */
    private fun decryptPassphrase(key: SecretKey, encryptedData: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val spec = GCMParameterSpec(128, iv)
        cipher.init(Cipher.DECRYPT_MODE, key, spec)
        return cipher.doFinal(encryptedData)
    }

    /**
     * 获取或生成 AndroidKeyStore 中的 AES 密钥
     * 此密钥仅用于包装（加密/解密）数据库 passphrase，原始密钥材料不可导出
     */
    private fun getOrCreateKeystoreKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

        // 已存在则直接返回
        if (keyStore.containsAlias(KEY_ALIAS_DB)) {
            return (keyStore.getEntry(KEY_ALIAS_DB, null) as KeyStore.SecretKeyEntry).secretKey
        }

        // 首次生成
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            .apply {
                init(
                    KeyGenParameterSpec.Builder(
                        KEY_ALIAS_DB,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                    )
                        .setKeySize(KEY_SIZE)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        // 需要用户解锁设备才能使用密钥
                        .setUserAuthenticationRequired(false)  // MVP：不强制生物认证，v2 评估
                        .build()
                )
            }
            .generateKey()
    }
}

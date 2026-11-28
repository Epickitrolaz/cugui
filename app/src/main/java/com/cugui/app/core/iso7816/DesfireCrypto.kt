package com.cugui.app.core.iso7816

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** AES-CBC / 3DES-CBC helpers used by the DESFire authentication exchange. */
object DesfireCrypto {

    fun aesEncrypt(key: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ByteArray(16)))
        return cipher.doFinal(data)
    }

    fun aesDecrypt(key: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ByteArray(16)))
        return cipher.doFinal(data)
    }

    /** Expands a 16-byte DESFire 3DES key (K1||K2) to the 24-byte K1||K2||K1 form Java expects. */
    private fun des3Key(key: ByteArray): ByteArray {
        require(key.size == 16) { "3DES key must be 16 bytes" }
        return key + key.copyOfRange(0, 8)
    }

    fun des3Encrypt(key: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("DESede/CBC/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(des3Key(key), "DESede"), IvParameterSpec(ByteArray(8)))
        return cipher.doFinal(data)
    }

    fun des3Decrypt(key: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("DESede/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(des3Key(key), "DESede"), IvParameterSpec(ByteArray(8)))
        return cipher.doFinal(data)
    }

    /** Rotates left by [n] bytes (DESFire "RndB'" is rotate-left by one byte). */
    fun rotateLeft(data: ByteArray, n: Int): ByteArray {
        if (data.isEmpty()) return data
        val shift = ((n % data.size) + data.size) % data.size
        return ByteArray(data.size) { data[(it + shift) % data.size] }
    }
}

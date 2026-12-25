package com.sonora.car.data.provider

import android.util.Base64
import java.math.BigInteger
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-Kotlin Netease Cloud Music `weapi` encryption (two-layer AES-128-CBC + RSA-1024).
 */
object NeteaseCrypto {
    private const val PRESET_KEY = "0CoJUm6Qyw8W8jud"
    private const val IV = "0102030405060708"
    private const val PUB_MODULUS =
        "00e0b509f6259df8642dbc35662901477df22677ec152b5ff68ace615bb7b725" +
            "152b3ab17a876aea8a5aa76d2e417629ec4ee341f56135fccf695280104e0312" +
            "ecbda92557c93870114af6c9d05c4f7f0c3685b7a46bee255932575cce10b424" +
            "d813cfe4875d3e82047b97ddef52741d546b8e289dc6935b3ece0462db0a22b8e7"
    private const val PUB_EXPONENT = "010001"
    private const val CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"

    private val random = SecureRandom()

    fun weapiEncrypt(jsonText: String): Pair<String, String> {
        val secretKey = CharArray(16) { CHARS[random.nextInt(CHARS.length)] }.concatToString()
        val firstEnc = aesEncrypt(jsonText, PRESET_KEY)
        val params = aesEncrypt(firstEnc, secretKey)
        val encSecKey = rsaEncrypt(secretKey.reversed())
        return params to encSecKey
    }

    private fun aesEncrypt(text: String, key: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        val keySpec = SecretKeySpec(key.toByteArray(Charsets.UTF_8), "AES")
        val ivSpec = IvParameterSpec(IV.toByteArray(Charsets.UTF_8))
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, ivSpec)
        val encrypted = cipher.doFinal(text.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(encrypted, Base64.NO_WRAP)
    }

    private fun rsaEncrypt(text: String): String {
        val hex = text.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
        val biText = BigInteger(hex, 16)
        val biEx = BigInteger(PUB_EXPONENT, 16)
        val biMod = BigInteger(PUB_MODULUS, 16)
        val result = biText.modPow(biEx, biMod).toString(16)
        return result.padStart(256, '0')
    }
}

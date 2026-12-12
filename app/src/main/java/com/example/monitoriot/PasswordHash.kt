package com.example.monitoriot

import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import java.security.NoSuchAlgorithmException

/** Preserves the existing PBKDF2-SHA256 salt, iteration count and hex format. */
internal object PasswordHash {
    private const val ITERATIONS = 120_000
    private const val ALGORITHM = "PBKDF2WithHmacSHA256"

    fun derive(password: String, salt: ByteArray): String {
        val factory = try { SecretKeyFactory.getInstance(ALGORITHM) }
        catch (_: NoSuchAlgorithmException) { null }
        val bytes = if (factory != null) {
            val spec = PBEKeySpec(password.toCharArray(), salt, ITERATIONS, 256)
            try { factory.generateSecret(spec).encoded } finally { spec.clearPassword() }
        } else deriveLegacy(password, salt)
        return bytes.joinToString("") { "%02x".format(it) }.also { bytes.fill(0) }
    }

    // API 24–25: PBKDF2, RFC 8018, one 32-byte block using platform HMAC-SHA256.
    // This keeps old password hashes readable without substituting a weaker digest.
    internal fun deriveLegacy(password: String, salt: ByteArray): ByteArray {
        val key = password.toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256")
        try {
            mac.init(SecretKeySpec(if (key.isEmpty()) byteArrayOf(0) else key, "HmacSHA256"))
            var u = mac.doFinal(salt + byteArrayOf(0, 0, 0, 1))
            val result = u.copyOf()
            repeat(ITERATIONS - 1) {
                val previous = u
                u = mac.doFinal(previous)
                previous.fill(0)
                for (i in result.indices) result[i] = (result[i].toInt() xor u[i].toInt()).toByte()
            }
            u.fill(0)
            return result
        } finally { key.fill(0) }
    }
}

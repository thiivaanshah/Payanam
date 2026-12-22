//  SPDX-FileCopyrightText: 2026 Aravinth-Earth
//  SPDX-License-Identifier: AGPL-3.0-or-later
package io.payanam.sync

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end encryption of row payloads. Must match web/js/crypto.js byte for byte:
 * key = PBKDF2-HMAC-SHA256(passphrase, salt (UTF-8), 310 000, 256 bit);
 * blob = base64(iv 12 bytes ‖ AES-256-GCM ciphertext+tag), AAD = "table|key" so the server
 * cannot move a blob onto another row.
 */
object SyncCrypto {
    const val ITERATIONS = 310_000
    private val random = SecureRandom()

    fun deriveKey(passphrase: String, salt: String): ByteArray {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt.toByteArray(Charsets.UTF_8), ITERATIONS, 256)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    fun seal(key: ByteArray, table: String, k: String, plaintext: String): String {
        val iv = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD("$table|$k".toByteArray(Charsets.UTF_8))
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(iv + ct)
    }

    /** Throws [javax.crypto.AEADBadTagException] on a wrong key or a tampered blob. */
    fun open(key: ByteArray, table: String, k: String, blob: String): String {
        val raw = Base64.getDecoder().decode(blob)
        require(raw.size > 12 + 16) { "blob too short" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, raw, 0, 12))
        cipher.updateAAD("$table|$k".toByteArray(Charsets.UTF_8))
        return String(cipher.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
    }
}

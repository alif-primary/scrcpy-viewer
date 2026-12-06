package com.example.scrcpyviewer.adb

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.interfaces.RSAPublicKey
import java.util.Base64

/**
 * Encoder for the "Android public key" format used by ADB host authentication.
 *
 * adbd stores the key sent with `AUTH RSAPUBLICKEY` and later decodes it with
 * `android_pubkey_decode()` (system/core/libcrypto_utils/android_pubkey.c),
 * which expects a fixed 524-byte blob:
 *
 *     uint32 modulus_size_words   (64 for RSA-2048)
 *     uint32 n0inv                (-1 / n[0] mod 2^32)
 *     uint8  modulus[256]         (little-endian)
 *     uint8  rr[256]              (R^2 mod n, little-endian, R = 2^2048)
 *     uint32 exponent
 *
 * This is NOT the OpenSSH `ssh-rsa` format; sending OpenSSH makes adbd reject
 * the key forever ("Invalid base64 key"), even after the user taps Allow.
 */
object AdbKeyEncoder {

    const val MODULUS_SIZE_WORDS = 64
    const val ENCODED_SIZE = 524

    fun androidPubkeyBlob(pub: RSAPublicKey): ByteArray {
        val modulus = pub.modulus
        require(modulus.bitLength() <= 2048) { "ADB requires a 2048-bit RSA key" }

        val two32 = BigInteger.ONE.shiftLeft(32)
        val n0 = modulus.mod(two32)
        // n0inv = -(n^-1) mod 2^32
        val n0inv = two32.subtract(n0.modInverse(two32)).mod(two32)

        // rr = R^2 mod n, with R = 2^(8*256)
        val rr = BigInteger.ONE.shiftLeft(4096).mod(modulus)

        val buffer = ByteBuffer.allocate(ENCODED_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(MODULUS_SIZE_WORDS)
        buffer.putInt(n0inv.toInt())
        buffer.put(fixedLittleEndian(modulus, 256))
        buffer.put(fixedLittleEndian(rr, 256))
        buffer.putInt(pub.publicExponent.toInt())
        return buffer.array()
    }

    /**
     * The exact text adbd writes to its `adb_keys` file / shows as a device
     * name: base64(blob) + " " + comment.
     */
    fun androidPubkeyString(pub: RSAPublicKey, comment: String = "scrcpy-viewer@android"): String {
        val b64 = Base64.getEncoder().encodeToString(androidPubkeyBlob(pub))
        return "$b64 $comment"
    }

    /** Two's-complement-free little-endian encoding padded/truncated to [size]. */
    fun fixedLittleEndian(value: BigInteger, size: Int): ByteArray {
        val bigEndian = value.toByteArray()
        val significant = if (bigEndian.size > size) {
            bigEndian.copyOfRange(bigEndian.size - size, bigEndian.size)
        } else {
            bigEndian
        }
        val out = ByteArray(size)
        for (i in significant.indices) {
            out[i] = significant[significant.size - 1 - i]
        }
        return out
    }
}

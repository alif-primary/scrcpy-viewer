package com.example.scrcpyviewer.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.util.Base64

/**
 * Verifies the ADB "android_pubkey" encoding against the layout adbd expects
 * (`system/core/libcrypto_utils/android_pubkey.c`).
 */
class AdbKeyEncoderTest {

    private fun keyPair(): RSAPublicKey {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        return kpg.generateKeyPair().public as RSAPublicKey
    }

    private fun ByteArray.leUInt(offset: Int): Long {
        var value = 0L
        for (i in 3 downTo 0) {
            value = (value shl 8) or (this[offset + i].toLong() and 0xFF)
        }
        return value
    }

    @Test
    fun blobHasExpectedFixedLayout() {
        val pub = keyPair()
        val blob = AdbKeyEncoder.androidPubkeyBlob(pub)

        assertEquals(AdbKeyEncoder.ENCODED_SIZE, blob.size)

        val buffer = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(AdbKeyEncoder.MODULUS_SIZE_WORDS, buffer.int)
        buffer.int // n0inv
        val modulus = ByteArray(256)
        buffer.get(modulus)
        val rr = ByteArray(256)
        buffer.get(rr)
        assertEquals(65537, buffer.int)

        // Modulus runs little-endian, so reverse to compare as a number.
        val decodedModulus = BigInteger(1, modulus.reversedArray())
        assertEquals(pub.modulus, decodedModulus)

        // rr must equal R^2 mod n, with R = 2^2048.
        val expectedRr = BigInteger.ONE.shiftLeft(4096).mod(pub.modulus)
        assertEquals(expectedRr, BigInteger(1, rr.reversedArray()))
    }

    @Test
    fun n0invIsNegativeInverseMod2Pow32() {
        val pub = keyPair()
        val blob = AdbKeyEncoder.androidPubkeyBlob(pub)

        val n0 = pub.modulus.mod(BigInteger.ONE.shiftLeft(32))
        // unsigned 32-bit n0inv as stored
        val n0inv = BigInteger.valueOf(blob.leUInt(4))

        val product = n0.multiply(n0inv).mod(BigInteger.ONE.shiftLeft(32))
        assertEquals(BigInteger.ONE.shiftLeft(32).subtract(BigInteger.ONE), product)
    }

    @Test
    fun stringIsBase64BlobFollowedByComment() {
        val pub = keyPair()
        val encoded = AdbKeyEncoder.androidPubkeyString(pub, "unit-test")

        val parts = encoded.split(" ")
        assertEquals(2, parts.size)
        assertEquals("unit-test", parts[1])

        val decoded = Base64.getDecoder().decode(parts[0])
        assertEquals(AdbKeyEncoder.ENCODED_SIZE, decoded.size)
        assertTrue(decoded.contentEquals(AdbKeyEncoder.androidPubkeyBlob(pub)))
    }
}

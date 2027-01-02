package com.samourai.sentinel.ui.fragments

import com.sparrowwallet.hummingbird.ResultType
import com.sparrowwallet.hummingbird.UR
import com.sparrowwallet.hummingbird.URDecoder
import com.sparrowwallet.hummingbird.UREncoder
import com.sparrowwallet.hummingbird.registry.RegistryType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.InvocationTargetException

/**
 * #913: the add-key scanner decodes UR frames from untrusted QR codes.
 * A malformed CBOR payload used to escape decodeFromRegistry uncaught
 * and close the sheet. A failed decode must return the empty account
 * that makes the sheet show its error dialog.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AddNewPubKeyUrDecodeTest {

    private fun cborBytes(payload: ByteArray): ByteArray = when {
        payload.size < 24 -> byteArrayOf((0x40 + payload.size).toByte()) + payload
        payload.size < 256 -> byteArrayOf(0x58, payload.size.toByte()) + payload
        else -> error("test payload too long")
    }

    private fun result(registry: RegistryType, cbor: ByteArray): URDecoder.Result {
        val decoder = URDecoder()
        decoder.receivePart(UREncoder.encode(UR(registry, cbor)))
        return decoder.result!!
    }

    private fun decode(result: URDecoder.Result): URAccountDecode {
        val method = ScanPubKeyFragment::class.java
            .getDeclaredMethod("getXpubFromUR", URDecoder.Result::class.java)
            .apply { isAccessible = true }
        return try {
            method.invoke(ScanPubKeyFragment(), result) as URAccountDecode
        } catch (e: InvocationTargetException) {
            throw e.cause ?: e
        }
    }

    private fun libraryFailure(result: URDecoder.Result): Throwable? =
        try {
            result.ur.decodeFromRegistry()
            null
        } catch (e: Throwable) {
            e
        }

    private fun assertRefused(result: URDecoder.Result) {
        val decoded = decode(result)
        assertTrue("keys should be empty: ${decoded.keys}", decoded.keys.isEmpty())
        assertTrue("skipped should be empty: ${decoded.skipped}", decoded.skipped.isEmpty())
        assertNull("no descriptor expected: ${decoded.descriptor}", decoded.descriptor)
        assertNull("no refusal expected: ${decoded.refusal}", decoded.refusal)
    }

    private fun resultOf(ur: UR): URDecoder.Result =
        URDecoder.Result(ResultType.SUCCESS, ur, null)

    private class FailingUr(cbor: ByteArray, private val failure: Throwable) :
        UR(RegistryType.BYTES, cbor) {
        override fun decodeFromRegistry(): Any? = throw failure
    }

    @Test
    fun `library runtime failures are refused, not thrown`() {
        for (failure in listOf(IndexOutOfBoundsException("empty"), ClassCastException("wrong"))) {
            assertRefused(resultOf(FailingUr(byteArrayOf(0x41, 0x00), failure)))
        }
    }

    @Test
    fun `a wrong registry item type is refused`() {
        val ur = object : UR(RegistryType.BYTES, byteArrayOf(0x41, 0x00)) {
            override fun decodeFromRegistry(): Any = "not bytes"
        }
        assertRefused(resultOf(ur))
    }

    @Test
    fun `deeply nested cbor is refused by the depth limit`() {
        val cbor = ByteArray(70) { 0x81.toByte() } + byteArrayOf(0x00)
        val result = result(RegistryType.CRYPTO_ACCOUNT, cbor)
        assertTrue(
            "library threw ${libraryFailure(result)}",
            libraryFailure(result) is UR.InvalidCBORException
        )
        assertRefused(result)
    }

    @Test
    fun `malformed json leg shapes are named skips, not thrown`() {
        val notAnObject = "{\"bip84\":\"not-an-object\"}"
        val decoded = decode(
            result(RegistryType.BYTES, cborBytes(notAnObject.toByteArray()))
        )
        assertTrue("keys should be empty: ${decoded.keys}", decoded.keys.isEmpty())
        assertTrue(
            "skip should name bip84: ${decoded.skipped}",
            decoded.skipped.any { it.startsWith("bip84") }
        )

        val nonString = "{\"bip84\":{\"_pub\":123}}"
        val decodedNonString = decode(
            result(RegistryType.BYTES, cborBytes(nonString.toByteArray()))
        )
        assertTrue(decodedNonString.keys.isEmpty())
        assertTrue(decodedNonString.skipped.any { it.startsWith("bip84") })
    }

    @Test
    fun `malformed crypto-account cbor is refused, not thrown`() {
        val result = result(RegistryType.CRYPTO_ACCOUNT, byteArrayOf(0x01))
        assertTrue(
            "library threw ${libraryFailure(result)}",
            libraryFailure(result) is UR.InvalidCBORException
        )
        assertRefused(result)
    }

    @Test
    fun `malformed crypto-output cbor is refused, not thrown`() {
        val result = result(RegistryType.CRYPTO_OUTPUT, byteArrayOf(0x58, 0x05, 0x01))
        assertTrue(
            "library threw ${libraryFailure(result)}",
            libraryFailure(result) is UR.InvalidCBORException
        )
        assertRefused(result)
    }

    @Test
    fun `malformed bytes cbor is refused, not thrown`() {
        val result = result(RegistryType.BYTES, byteArrayOf(0x58, 0x05, 0x01))
        assertTrue(
            "library threw ${libraryFailure(result)}",
            libraryFailure(result) is UR.InvalidCBORException
        )
        assertRefused(result)
    }

    @Test
    fun `empty bytes cbor is refused, not thrown`() {
        assertRefused(result(RegistryType.BYTES, ByteArray(0)))
    }

    @Test
    fun `bytes that are not utf-8 are refused, not thrown`() {
        assertRefused(result(RegistryType.BYTES, cborBytes(byteArrayOf(0xff.toByte()))))
    }

    @Test
    fun `a malformed cbor corpus is refused, not thrown`() {
        val corpus = listOf(
            ByteArray(0),
            byteArrayOf(0x00),
            byteArrayOf(0x01),
            byteArrayOf(0x18),
            byteArrayOf(0x40),
            byteArrayOf(0x58),
            byteArrayOf(0x58, 0x20),
            byteArrayOf(0x58, 0x05, 0x01),
            byteArrayOf(0x5f, 0xff.toByte()),
            byteArrayOf(0x80.toByte()),
            byteArrayOf(0x81.toByte(), 0x00),
            byteArrayOf(0xa0.toByte()),
            byteArrayOf(0xf6.toByte()),
            byteArrayOf(0xf7.toByte()),
            byteArrayOf(0xff.toByte()),
            byteArrayOf(0xc0.toByte()),
        )
        for (registry in listOf(
            RegistryType.CRYPTO_ACCOUNT,
            RegistryType.CRYPTO_OUTPUT,
            RegistryType.BYTES,
        )) {
            for (cbor in corpus) {
                val decoded = try {
                    decode(result(registry, cbor))
                } catch (t: Throwable) {
                    throw AssertionError(
                        "$registry ${cbor.joinToString(" ") { "%02x".format(it) }} threw $t",
                        t
                    )
                }
                assertTrue(
                    "$registry ${cbor.joinToString(" ") { "%02x".format(it) }} imported keys",
                    decoded.keys.isEmpty()
                )
                assertNull(decoded.descriptor)
            }
        }
    }

    @Test
    fun `a well-formed bytes xpub export still decodes`() {
        val json = "{\"xfp\":\"deadbeef\",\"bip84\":{\"_pub\":\"zpubA\"}}"
        val decoded = decode(result(RegistryType.BYTES, cborBytes(json.toByteArray())))
        assertEquals(1, decoded.keys.size)
        assertEquals("zpubA", decoded.keys.first().xpub)
    }
}

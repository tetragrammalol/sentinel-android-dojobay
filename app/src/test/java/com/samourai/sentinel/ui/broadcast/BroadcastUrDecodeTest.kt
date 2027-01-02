package com.samourai.sentinel.ui.broadcast

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.sparrowwallet.hummingbird.UR
import com.sparrowwallet.hummingbird.URDecoder
import com.sparrowwallet.hummingbird.UREncoder
import com.sparrowwallet.hummingbird.registry.RegistryType
import org.bitcoinj.core.Transaction
import org.bitcoinj.params.MainNetParams
import org.bouncycastle.util.encoders.Hex
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #913: the broadcast scanner decodes UR frames from untrusted QR codes.
 * A malformed CBOR payload used to escape decodeFromRegistry uncaught
 * and close the screen. Every failure must yield a rejected result with
 * a message instead.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BroadcastUrDecodeTest {

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { PrefsUtil(app) }
                    single { CollectionRepository() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                }
            )
        }
    }

    @After
    fun tearDown() {
        if (GlobalContext.getOrNull() != null) stopKoin()
    }

    /** CBOR byte string wrapping [payload]. */
    private fun cborBytes(payload: ByteArray): ByteArray = when {
        payload.size < 24 -> byteArrayOf((0x40 + payload.size).toByte()) + payload
        payload.size < 256 -> byteArrayOf(0x58, payload.size.toByte()) + payload
        else -> error("test payload too long")
    }

    private fun frame(registry: RegistryType, cbor: ByteArray): UR {
        val decoder = URDecoder()
        decoder.receivePart(UREncoder.encode(UR(registry, cbor)))
        return decoder.result!!.ur
    }

    private fun libraryFailure(ur: UR): Throwable? =
        try {
            ur.decodeFromRegistry()
            null
        } catch (e: Throwable) {
            e
        }

    @Test
    fun `malformed crypto-psbt cbor is rejected, not thrown`() {
        val ur = frame(RegistryType.CRYPTO_PSBT, byteArrayOf(0x58, 0x05, 0x01))
        assertTrue(
            "library threw ${libraryFailure(ur)}",
            libraryFailure(ur) is UR.InvalidCBORException
        )
        val decoded = decodeScannedTxUr(ur)
        assertTrue("expected Rejected, got $decoded", decoded is ScannedTxUr.Rejected)
    }

    @Test
    fun `malformed bytes cbor is rejected, not thrown`() {
        val ur = frame(RegistryType.BYTES, byteArrayOf(0x01))
        assertTrue(
            "library threw ${libraryFailure(ur)}",
            libraryFailure(ur) is UR.InvalidCBORException
        )
        val decoded = decodeScannedTxUr(ur)
        assertTrue("expected Rejected, got $decoded", decoded is ScannedTxUr.Rejected)
    }

    @Test
    fun `empty bytes cbor is rejected, not thrown`() {
        val ur = frame(RegistryType.BYTES, ByteArray(0))
        val decoded = decodeScannedTxUr(ur)
        assertTrue("expected Rejected, got $decoded", decoded is ScannedTxUr.Rejected)
    }

    @Test
    fun `bytes that are not a transaction are rejected`() {
        val ur = frame(RegistryType.BYTES, cborBytes("not a signed transaction".toByteArray()))
        val decoded = decodeScannedTxUr(ur)
        assertTrue("expected Rejected, got $decoded", decoded is ScannedTxUr.Rejected)
    }

    @Test
    fun `a valid crypto-psbt still delivers its hex`() {
        val psbt = byteArrayOf(0x70, 0x73, 0x62, 0x74, 0xff.toByte())
        val ur = frame(RegistryType.CRYPTO_PSBT, cborBytes(psbt))
        val decoded = decodeScannedTxUr(ur)
        assertEquals(ScannedTxUr.Text(String(Hex.encode(psbt))), decoded)
    }

    @Test
    fun `a rejected decode shows the error and never delivers`() {
        val delivered = mutableListOf<String>()
        val errors = mutableListOf<String?>()
        dispatchScannedTxUr(
            ScannedTxUr.Rejected("bad payload"),
            { delivered += it },
            { errors += it },
        )
        assertTrue("rejected payload was delivered: $delivered", delivered.isEmpty())
        assertEquals(listOf<String?>("bad payload"), errors)
    }

    @Test
    fun `a decoded payload is delivered without an error`() {
        val delivered = mutableListOf<String>()
        val errors = mutableListOf<String?>()
        dispatchScannedTxUr(
            ScannedTxUr.Text("cafebabe"),
            { delivered += it },
            { errors += it },
        )
        assertEquals(listOf("cafebabe"), delivered)
        assertTrue("unexpected error: $errors", errors.isEmpty())
    }

    private class FailingUr(cbor: ByteArray, private val failure: Throwable) :
        UR(RegistryType.BYTES, cbor) {
        override fun decodeFromRegistry(): Any? = throw failure
    }

    @Test
    fun `library runtime failures are rejected, not thrown`() {
        for (failure in listOf(IndexOutOfBoundsException("empty"), ClassCastException("wrong"))) {
            val decoded = decodeScannedTxUr(FailingUr(byteArrayOf(0x41, 0x00), failure))
            assertTrue("$failure -> $decoded", decoded is ScannedTxUr.Rejected)
        }
    }

    @Test
    fun `a wrong registry item type is rejected`() {
        val ur = object : UR(RegistryType.BYTES, byteArrayOf(0x41, 0x00)) {
            override fun decodeFromRegistry(): Any = "not bytes"
        }
        assertTrue(decodeScannedTxUr(ur) is ScannedTxUr.Rejected)
    }

    @Test
    fun `deeply nested cbor is rejected by the depth limit`() {
        val cbor = ByteArray(70) { 0x81.toByte() } + byteArrayOf(0x00)
        val ur = frame(RegistryType.CRYPTO_PSBT, cbor)
        assertTrue(
            "library threw ${libraryFailure(ur)}",
            libraryFailure(ur) is UR.InvalidCBORException
        )
        assertTrue(decodeScannedTxUr(ur) is ScannedTxUr.Rejected)
    }

    @Test
    fun `a malformed cbor corpus never escapes as a throw`() {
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
        for (registry in listOf(RegistryType.BYTES, RegistryType.CRYPTO_PSBT)) {
            for (cbor in corpus) {
                val decoded = try {
                    decodeScannedTxUr(frame(registry, cbor))
                } catch (t: Throwable) {
                    throw AssertionError(
                        "$registry ${cbor.joinToString(" ") { "%02x".format(it) }} threw $t",
                        t
                    )
                }
                if (decoded is ScannedTxUr.Rejected) {
                    assertTrue("empty rejection message for $registry", decoded.message.isNotBlank())
                }
            }
        }
    }

    @Test
    fun `a valid raw transaction still delivers its hex`() {
        val tx = Transaction(MainNetParams.get())
        val raw = tx.bitcoinSerialize()
        val ur = frame(RegistryType.BYTES, cborBytes(raw))
        val decoded = decodeScannedTxUr(ur)
        assertEquals(ScannedTxUr.Text(String(Hex.encode(raw))), decoded)
    }
}

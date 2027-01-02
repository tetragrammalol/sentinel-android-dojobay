package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.core.segwit.P2SH_P2WPKH
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.send.FeeUtil
import com.samourai.sentinel.send.SuggestedFee
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.wallet.bipFormat.BIP_FORMAT
import com.samourai.wallet.psbt.PSBT
import com.samourai.wallet.segwit.SegwitAddress
import com.samourai.wallet.segwit.bech32.Bech32UtilGeneric
import com.samourai.wallet.util.XPUB
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.bitcoinj.core.Coin
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.core.Address
import org.bitcoinj.params.MainNetParams
import org.bitcoinj.params.TestNet3Params
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.TransactionInput
import org.bitcoinj.core.TransactionOutput
import org.bitcoinj.crypto.ChildNumber
import org.bitcoinj.script.ScriptBuilder
import org.bitcoinj.crypto.HDKeyDerivation
import org.bouncycastle.util.encoders.Hex
import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.math.BigInteger
import java.net.InetAddress

/**
 * #722 step 2: the composer takes a list of payments. The single-payment
 * Send screen path ([TransactionComposer.compose]) now builds one
 * [TransactionComposer.Payment] and goes through the same list model.
 *
 * The golden fingerprints below were captured from master before the list
 * model existed (fc313e75): for each scenario, the inputs in order, every
 * output as script and value, the fee, the composed amount and the PSBT
 * output maps keyed by output script. Outputs are shuffled at compose, so
 * the fingerprint sorts them by script; nothing else is normalized.
 *
 * Same fixture as [OutputTypeFeeTest]: a P2WPKH coin at 1 sat/vB, so the fee
 * in sats is the estimated size in vB (#797: one P2WPKH input is 68 + 1,
 * plus 10 of overhead; the input terms are the shared estimator's).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MultiOutputComposeTest {

    private lateinit var wallet: Wallet
    private lateinit var postmix: Wallet

    @Before
    fun setUp() {
        ensureRuntime(serverUrl())
        val suggested = SuggestedFee()
        suggested.defaultPerKB = BigInteger.valueOf(1000L)
        FeeUtil.getInstance().suggestedFee = suggested
        wallet = Wallet(SentinelState.getNetworkParam()!!)
        postmix = Wallet(SentinelState.getNetworkParam()!!, account = 2147483646)
    }

    // ---- single payment: unchanged from master ----

    private fun interface Entry {
        fun run(
            destination: String,
            amountSats: Long,
            pool: List<FundedUtxo>,
            explicit: Boolean,
            spendAll: Boolean,
            from: Wallet,
        ): String
    }

    private val legacyEntry = Entry { d, a, p, e, s, from -> legacy(d, a, p, e, s, from) }

    private val listEntry = Entry { d, a, p, e, s, from ->
        batch(listOf(TransactionComposer.Payment(d, a, s)), p, e, from = from)
    }

    private fun singleScenarios(entry: Entry): List<Pair<String, () -> String>> {
        fun go(
            d: String,
            a: Long,
            p: List<FundedUtxo>,
            e: Boolean = false,
            s: Boolean = false,
            from: Wallet = wallet,
        ) = entry.run(d, a, p, e, s, from)
        return listOf(
            "p2wpkh with change" to { go(P2WPKH, 50_000L, listOf(wallet.funded(1_000_000L, 0))) },
            "p2tr with change" to { go(P2TR, 50_000L, listOf(wallet.funded(1_000_000L, 0))) },
            "p2wsh with change" to { go(P2WSH, 50_000L, listOf(wallet.funded(1_000_000L, 0))) },
            "p2sh with change" to { go(P2SH, 50_000L, listOf(wallet.funded(1_000_000L, 0))) },
            "p2pkh with change" to { go(P2PKH, 50_000L, listOf(wallet.funded(1_000_000L, 0))) },
            "single coin picked from three" to {
                go(
                    P2TR, 50_000L,
                    listOf(wallet.funded(50_704L, 0), wallet.funded(1_000_000L, 1), wallet.funded(70_000L, 2))
                )
            },
            "three coins by the multi-coin loop" to {
                go(
                    P2WPKH, 50_000L,
                    listOf(wallet.funded(25_390L, 0), wallet.funded(25_390L, 1), wallet.funded(200L, 2))
                )
            },
            "typed amount equals the coin" to { go(P2SH, 1_000_000L, listOf(wallet.funded(1_000_000L, 0))) },
            "spend all of two coins" to {
                go(P2TR, 0L, listOf(wallet.funded(300_000L, 0), wallet.funded(200_000L, 1)), s = true)
            },
            "spend all of pinned coins" to {
                go(P2PKH, 0L, listOf(wallet.funded(300_000L, 0), wallet.funded(200_000L, 1)), e = true, s = true)
            },
            "pinned pair with change" to {
                go(P2WSH, 30_000L, listOf(wallet.funded(20_000L, 0), wallet.funded(40_000L, 1)), e = true)
            },
            "fractional rate" to {
                FeeUtil.getInstance().suggestedFee = SuggestedFee().apply { defaultPerKB = BigInteger.valueOf(1060L) }
                go(P2TR, 50_000L, listOf(wallet.funded(1_000_000L, 0)))
            },
            // #797: 79 + 31 + 31 = 141 vB fee on one P2WPKH coin
            "change would be dust" to { go(P2WPKH, 1_000_000L - 141L - 100L, listOf(wallet.funded(1_000_000L, 0))) },
            "change is the destination" to { go(wallet.changeAddress, 50_000L, listOf(wallet.funded(1_000_000L, 0))) },
            "pinned coins short of the fee" to {
                go(P2WPKH, 40_000L, listOf(wallet.funded(40_100L, 0)), e = true)
            },
            "a dust payment" to { go(P2WPKH, 300L, listOf(wallet.funded(1_000_000L, 0))) },
            "more than the coins hold" to { go(P2WPKH, 2_000_000L, listOf(wallet.funded(1_000_000L, 0))) },
            "amount after fee is dust" to { go(P2WPKH, 0L, listOf(wallet.funded(600L, 0)), s = true) },
            "postmix p2pkh payment with p2pkh change" to {
                go(P2PKH, 50_000L, listOf(postmix.funded(1_000_000L, 0)), from = postmix)
            },
            "postmix p2wpkh payment with bech32 change" to {
                go(P2WPKH, 50_000L, listOf(postmix.funded(1_000_000L, 0)), from = postmix)
            },
        )
    }

    /** name -> outcome, as captured from master (fc313e75) before the list model. */
    private fun golden(): Map<String, String> {
        val text = javaClass.classLoader!!
            .getResourceAsStream("dojobay/compose-single-payment-golden.txt")!!
            .bufferedReader().readText()
        return text.lines().filter { it.isNotBlank() }.associate {
            val (name, value) = it.split('\t', limit = 2)
            name to value
        }
    }

    private fun assertMatchesGolden(entry: Entry) {
        val golden = golden()
        val scenarios = singleScenarios(entry)
        assertEquals(golden.keys, scenarios.map { it.first }.toSet())
        for ((name, run) in scenarios) {
            setUp()
            val actual = run()
            if (name == "a dust payment") {
                // A payment under the dust limit is refused before
                // selection instead of inside SendFactory. Same exception
                // type, so the Send screen shows the same cannot-compose
                // blocker (and it refuses an empty amount before composing).
                assertEquals(name, "refused ComposeException: Unable to create tx", golden[name])
                assertEquals(name, "refused ComposeException: Payment 1 is dust", actual)
                continue
            }
            if (name == "change is the destination") {
                // Paying the wallet's current change address now advances change to the next index instead of refusing.
                assertEquals(name, "refused ChangeIsDestinationException: Change address is the destination", golden[name])
                assertTrue(name, actual.startsWith("in="))
                continue
            }
            if (name == "more than the coins hold") {
                // The reason text only: a total the coins cannot cover used
                // to say "Change is dust 2". It now says "Not enough funds".
                // Same ComposeException, so the screen still shows the
                // cannot-compose blocker.
                assertEquals(name, "refused ComposeException: Change is dust 2", golden[name])
                assertEquals(name, "refused ComposeException: Not enough funds", actual)
                continue
            }
            assertEquals(name, golden[name], actual)
        }
    }

    @Test
    fun theSendScreenEntryPointBuildsWhatMasterBuilt() = assertMatchesGolden(legacyEntry)

    @Test
    fun aBatchOfOneBuildsWhatMasterBuilt() = assertMatchesGolden(listEntry)

    @Test
    fun theGoldenCoversTheShapesThatMatter() {
        // A guard on the fixture itself: the golden holds change and
        // no-change PSBTs, each output type, a multi-input tx, and the
        // change derivation, so the comparison above is not vacuous.
        val golden = golden()
        assertTrue(golden.getValue("p2wpkh with change").contains("a1b2c3d4540000800000008000000080010000000400000"))
        assertTrue(golden.getValue("three coins by the multi-coin loop").startsWith("in=d6762d04"))
        assertTrue(golden.getValue("spend all of two coins").contains("fee=191"))
        assertEquals(14, golden.values.count { it.startsWith("in=") })
        // A Postmix P2PKH payment must produce P2PKH change (76a914...),
        // not the bech32 change a deposit BIP84 account would use.
        val postmix = golden.getValue("postmix p2pkh payment with p2pkh change")
        assertTrue(postmix.contains("76a914"))
        assertTrue(postmix.startsWith("in="))
        assertTrue(golden.getValue("postmix p2wpkh payment with bech32 change").startsWith("in="))
    }

    // ---- batches ----

    private fun pay(address: String, sats: Long) = TransactionComposer.Payment(address, sats)

    private fun payRest(address: String) = TransactionComposer.Payment(address, 0L, spendAll = true)

    @Test
    fun aBatchCountsEveryPaymentByItsOwnType() {
        val composer = composer()
        val done = composeBatch(
            composer,
            listOf(pay(P2WPKH, 50_000L), pay(P2TR, 60_000L), pay(P2SH, 70_000L)),
            listOf(wallet.funded(1_000_000L, 0))
        )
        // #797: 79 + 31 + 43 + 32 + 31 change
        assertEquals(216L, done.fee)
        assertEquals(4, done.tx.outputs.size)
        assertEquals(50_000L, valueTo(done, P2WPKH))
        assertEquals(60_000L, valueTo(done, P2TR))
        assertEquals(70_000L, valueTo(done, P2SH))
        val change = done.tx.outputs.single { it.scriptBytes.contentEquals(wallet.changeScript) }
        assertEquals(1_000_000L - 180_000L - 216L, change.value.value)
        assertEquals("inputs minus outputs is the fee", 1_000_000L - done.tx.outputs.sumOf { it.value.value }, done.fee)
        assertEquals(180_000L, composer.getComposedAmountSats())
        assertEquals(
            listOf(pay(P2WPKH, 50_000L), pay(P2TR, 60_000L), pay(P2SH, 70_000L)),
            composer.getComposedPayments()
        )
    }

    @Test
    fun onlyTheChangeOutputOfABatchCarriesTheDerivation() {
        val done = composeBatch(
            composer(),
            listOf(pay(P2PKH, 50_000L), pay(P2WSH, 60_000L), pay(wallet.receiveAddress(7), 70_000L)),
            listOf(wallet.funded(1_000_000L, 0))
        )
        // #797: 79 + 34 + 43 + 31 + 31 change
        assertEquals(218L, done.fee)
        for ((i, out) in done.tx.outputs.withIndex()) {
            val derivations = done.outputMaps[i].filter { it.keyType == PSBT.PSBT_OUT_BIP32_DERIVATION.toInt() }
            if (out.scriptBytes.contentEquals(wallet.changeScript)) {
                assertEquals(1, derivations.size)
                assertArrayEquals(wallet.changePubKey, derivations[0].keyData)
            } else {
                assertTrue("a payment carries no derivation", derivations.isEmpty())
            }
        }
    }

    @Test
    fun aFourOutputBatchIsShuffledAndDerivationStaysOnChange() {
        // Three payments plus change is four outputs and four positions.
        // 90 independent shuffles through composePayments. For any one
        // output and position, the chance it never lands there is
        // (3/4)^90. The union bound over the 16 pairs is 16 times that,
        // which is under 1.1e-10, so a fair shuffle fails this test with
        // probability below 1e-9. A stuck order fails every time.
        val payments = listOf(pay(P2WPKH, 50_000L), pay(P2TR, 60_000L), pay(P2SH, 70_000L))
        val pool = listOf(wallet.funded(1_000_000L, 0))
        val scripts = listOf(scriptOf(P2WPKH), scriptOf(P2TR), scriptOf(P2SH), wallet.changeScript)
        val seen = Array(4) { BooleanArray(4) }
        repeat(90) {
            val done = composeBatch(composer(), payments, pool)
            assertEquals(4, done.tx.outputs.size)
            for ((pos, out) in done.tx.outputs.withIndex()) {
                val which = scripts.indexOfFirst { it.contentEquals(out.scriptBytes) }
                assertTrue("an unexpected output script at $pos", which >= 0)
                seen[which][pos] = true
                val derivations = done.outputMaps[pos].filter {
                    it.keyType == PSBT.PSBT_OUT_BIP32_DERIVATION.toInt()
                }
                if (out.scriptBytes.contentEquals(wallet.changeScript)) {
                    assertEquals("derivation must stay on change at $pos", 1, derivations.size)
                    assertArrayEquals(wallet.changePubKey, derivations[0].keyData)
                } else {
                    assertTrue("a payment carries no derivation at $pos", derivations.isEmpty())
                }
            }
        }
        for (output in 0 until 4) {
            for (pos in 0 until 4) {
                assertTrue("output $output never appeared at position $pos", seen[output][pos])
            }
        }
    }

    @Test
    fun aHardwareSignerCanVerifyChangeOnEveryAccountType() {
        // BIP86 is not an AddressTypes value, and change is never a
        // Taproot output, so there is no taproot derivation field to set.
        val params = SentinelState.getNetworkParam()!!
        val bip44 = Wallet(params, purpose = 44).also { it.pub.fingerPrint = it.masterFingerprint }
        val bip49 = Wallet(params, purpose = 49).also { it.pub.fingerPrint = it.masterFingerprint }
        val bip84 = Wallet(params, purpose = 84).also { it.pub.fingerPrint = it.masterFingerprint }
        val postmix = Wallet(params, account = 2147483646, purpose = 84)
            .also { it.pub.fingerPrint = it.masterFingerprint }
        // Premix, Bad Bank, and Ricochet are BIP84 accounts the
        // composer can spend from; their change path uses the same
        // accountIdx1 value as Postmix (the xpub child, not 0).
        val premix = Wallet(params, account = 2147483645, purpose = 84)
            .also { it.pub.fingerPrint = it.masterFingerprint }
        val badBank = Wallet(params, account = 2147483644, purpose = 84)
            .also { it.pub.fingerPrint = it.masterFingerprint }
        val ricochet = Wallet(params, account = 2147483647, purpose = 84)
            .also { it.pub.fingerPrint = it.masterFingerprint }

        // Single payments, including one to the wallet's own receive path.
        assertChangeVerification(bip44, listOf(pay(bip44.receiveAddress(3), 50_000L)), expectChangeType = "P2PKH")
        assertChangeVerification(bip49, listOf(pay(P2WPKH, 50_000L)), expectChangeType = "P2SH")
        assertChangeVerification(bip84, listOf(pay(P2TR, 50_000L)), expectChangeType = "P2WPKH")
        // Postmix change follows the payment: P2PKH payment, P2PKH change.
        assertChangeVerification(postmix, listOf(pay(P2PKH, 50_000L)), expectChangeType = "P2PKH")
        assertChangeVerification(postmix, listOf(pay(P2WPKH, 50_000L)), expectChangeType = "P2WPKH")
        assertChangeVerification(premix, listOf(pay(P2TR, 50_000L)), expectChangeType = "P2WPKH")
        assertChangeVerification(badBank, listOf(pay(P2WPKH, 50_000L)), expectChangeType = "P2WPKH")
        assertChangeVerification(ricochet, listOf(pay(P2SH, 50_000L)), expectChangeType = "P2WPKH")

        // A 3-payment batch plus change, one payment to a receive address
        // of the same account. After the shuffle, only change is labelled.
        assertChangeVerification(
            bip84,
            listOf(pay(bip84.receiveAddress(5), 40_000L), pay(P2TR, 50_000L), pay(P2SH, 60_000L)),
            expectChangeType = "P2WPKH"
        )
        assertChangeVerification(
            bip44,
            listOf(pay(bip44.receiveAddress(5), 40_000L), pay(P2SH, 50_000L), pay(P2WPKH, 60_000L)),
            expectChangeType = "P2PKH"
        )
        assertChangeVerification(
            postmix,
            listOf(pay(postmix.receiveAddress(5), 40_000L), pay(P2TR, 50_000L), pay(P2WPKH, 60_000L)),
            expectChangeType = "P2WPKH"
        )

        // (d) no change: spend-all, and an exact fill, on BIP84, BIP44,
        // and Postmix.
        assertNoOutputCarriesDerivation(bip84, listOf(payRest(P2TR)), spendAll = true)
        assertNoOutputCarriesDerivation(bip44, listOf(payRest(P2PKH)), spendAll = true)
        assertNoOutputCarriesDerivation(postmix, listOf(payRest(P2WPKH)), spendAll = true)
        val exactP2wpkh = 50_000L
        // #797: 79 + 31 = 110 vB, no change output
        val exactFee = 110L
        assertNoOutputCarriesDerivation(
            bip84,
            listOf(pay(P2WPKH, exactP2wpkh)),
            coin = exactP2wpkh + exactFee
        )
        assertNoOutputCarriesDerivation(
            postmix,
            listOf(pay(P2WPKH, exactP2wpkh)),
            coin = exactP2wpkh + exactFee
        )

        // Testnet (coin type 1'): a BIP84 spend must write 1' in the
        // change path, not 0'. The network pref is restored after.
        withTestnet {
            val testnetParams = SentinelState.getNetworkParam()!!
            val testnet = Wallet(testnetParams, purpose = 84, coin = 1)
                .also { it.pub.fingerPrint = it.masterFingerprint }
            assertChangeVerification(
                testnet,
                listOf(pay(TESTNET_P2WPKH, 50_000L)),
                expectChangeType = "P2WPKH"
            )
        }
    }

    @Test
    fun anEmptyFingerprintIsWrittenAsUnknownRatherThanAShiftedPath() {
        // A blank or empty fingerprint must become 00000000, the same
        // as null. An empty array would shift the BIP32 path so a
        // hardware signer could not verify change.
        val params = SentinelState.getNetworkParam()!!
        for (fp in listOf(null, "", "   ")) {
            assertUnknownFingerprint(Wallet(params).also { it.pub.fingerPrint = fp }, fp)
        }
    }

    @Test
    fun aMalformedFingerprintIsWrittenAsUnknownAndUppercaseIsAccepted() {
        // Non-hex, or hex of the wrong length, must become 00000000
        // so the path is not shifted and compose does not fail with
        // a generic decode error. Exactly eight hex digits, any case,
        // are written as those four bytes.
        val params = SentinelState.getNetworkParam()!!
        for (fp in listOf("zzzzzzzz", "a1b2c3", "a1b2c3d4ff")) {
            assertUnknownFingerprint(Wallet(params).also { it.pub.fingerPrint = fp }, fp)
        }
        val from = Wallet(params).also { it.pub.fingerPrint = "A1B2C3D4" }
        val path = changePath(from)
        assertArrayEquals(
            "uppercase 8-digit hex is accepted",
            Hex.decode("a1b2c3d4"),
            path.fingerprint
        )
        assertEquals(84, path.purpose)
        assertEquals(0, path.coin)
        assertEquals(0, path.account)
        assertEquals(1, path.chain)
        assertEquals(CHANGE_INDEX, path.index)
    }

    private fun assertUnknownFingerprint(from: Wallet, fp: String?) {
        val path = changePath(from)
        assertArrayEquals(
            "fingerprint=$fp should be written as 00000000",
            ByteArray(4),
            path.fingerprint
        )
        assertEquals("purpose stays at offset 4, fingerprint=$fp", 84, path.purpose)
        assertEquals(0, path.coin)
        assertEquals(0, path.account)
        assertEquals(1, path.chain)
        assertEquals(CHANGE_INDEX, path.index)
    }

    private fun changePath(from: Wallet): Bip32Path {
        val done = composeBatch(
            composer(from),
            listOf(pay(P2WPKH, 50_000L)),
            listOf(from.funded(1_000_000L, 0))
        )
        val changeAt = done.tx.outputs.indexOfFirst {
            it.scriptBytes.contentEquals(from.changeScript)
        }
        assertTrue("fingerprint=${from.pub.fingerPrint} should still produce change", changeAt >= 0)
        return parseBip32Derivation(derivationEntries(done.outputMaps[changeAt])[0].value)
    }

    @Test
    fun aLeftoverJustBelowTheNoChangeFeeIsNotEnoughFunds() {
        // #797: 1 sat/vB, one P2WPKH payment, no-change fee 110 (79 + 31).
        // A leftover of 108 or 109 cannot cover the fee, so the refusal is
        // "Not enough funds", not "Change is dust 1".
        val poolFor = { leftover: Long -> listOf(wallet.funded(50_000L + leftover, 0)) }
        for (leftover in listOf(108L, 109L)) {
            assertEquals(
                "leftover $leftover",
                "refused ComposeException: Not enough funds",
                batch(listOf(pay(P2WPKH, 50_000L)), poolFor(leftover))
            )
        }
    }

    private fun withTestnet(block: () -> Unit) {
        try {
            setNetworkParamsForTest(true)
            check(SentinelState.isTestNet()) { "expected testnet network params" }
            block()
        } finally {
            setNetworkParamsForTest(false)
            check(!SentinelState.isTestNet()) { "network params were not restored" }
        }
    }

    private fun assertChangeVerification(
        from: Wallet,
        payments: List<TransactionComposer.Payment>,
        expectChangeType: String,
    ) {
        val done = composeBatch(composer(from), payments, listOf(from.funded(1_000_000L, 0)))
        assertTrue("expected a change output", done.tx.outputs.size == payments.size + 1)
        val expectedScript = scriptFromXpub(from, chain = 1, index = CHANGE_INDEX, changeType = expectChangeType)
        val expectedPub = pubFromXpub(from, chain = 1, index = CHANGE_INDEX)
        var changeAt = -1
        for ((pos, out) in done.tx.outputs.withIndex()) {
            val derivations = derivationEntries(done.outputMaps[pos])
            val taprootDerivations = done.outputMaps[pos].filter { it.keyType == 0x07 || it.keyType == 0x05 }
            assertTrue("no taproot derivation on a non-taproot change path", taprootDerivations.isEmpty())
            if (out.scriptBytes.contentEquals(expectedScript)) {
                changeAt = pos
                assertEquals("change must carry exactly one BIP32 derivation", 1, derivations.size)
                assertArrayEquals("derivation key is the change pubkey", expectedPub, derivations[0].keyData)
                val path = parseBip32Derivation(derivations[0].value)
                assertArrayEquals(
                    "master fingerprint",
                    Hex.decode(from.masterFingerprint),
                    path.fingerprint
                )
                assertEquals("purpose", from.purpose, path.purpose)
                assertEquals("coin type", from.coin, path.coin)
                assertEquals("account", from.account, path.account)
                assertEquals("change chain", 1, path.chain)
                assertEquals("change index", CHANGE_INDEX, path.index)
            } else {
                assertTrue(
                    "a payment must not carry derivation (position $pos)",
                    derivations.isEmpty()
                )
            }
        }
        assertTrue("change output was not in the transaction", changeAt >= 0)
        assertArrayEquals(
            "re-derived script matches the change output",
            expectedScript,
            done.tx.outputs[changeAt].scriptBytes
        )
    }

    private fun assertNoOutputCarriesDerivation(
        from: Wallet,
        payments: List<TransactionComposer.Payment>,
        spendAll: Boolean = false,
        coin: Long = 1_000_000L,
    ) {
        val done = composeBatch(composer(from), payments, listOf(from.funded(coin, 0)))
        assertTrue("no change output", done.tx.outputs.size == payments.size)
        for ((pos, _) in done.tx.outputs.withIndex()) {
            assertTrue(
                "no derivation when there is no change, output $pos",
                derivationEntries(done.outputMaps[pos]).isEmpty()
            )
        }
    }

    private fun derivationEntries(map: List<Kv>) =
        map.filter { it.keyType == PSBT.PSBT_OUT_BIP32_DERIVATION.toInt() and 0xff }

    private fun pubFromXpub(from: Wallet, chain: Int, index: Int): ByteArray {
        val hd = HD_Account(from.params, from.zpub, "", 0)
        return hd.getChain(chain).getAddressAt(index).ecKey.pubKey
    }

    private fun scriptFromXpub(from: Wallet, chain: Int, index: Int, changeType: String): ByteArray {
        val hd = HD_Account(from.params, from.zpub, "", 0)
        val key = hd.getChain(chain).getAddressAt(index).ecKey
        return when (changeType) {
            "P2PKH" -> {
                val addr = key.toAddress(from.params).toString()
                ScriptBuilder.createOutputScript(Address.fromBase58(from.params, addr)).program
            }
            "P2SH" -> {
                val addr = P2SH_P2WPKH(key.pubKey, from.params).addressAsString
                ScriptBuilder.createOutputScript(Address.fromBase58(from.params, addr)).program
            }
            else -> {
                val addr = SegwitAddress(key.pubKey, from.params).bech32AsString
                Bech32UtilGeneric.getInstance().computeScriptPubKey(addr, from.params)
            }
        }
    }

    private class Bip32Path(
        val fingerprint: ByteArray,
        val purpose: Int,
        val coin: Int,
        val account: Int,
        val chain: Int,
        val index: Int,
    )

    private fun parseBip32Derivation(value: ByteArray): Bip32Path {
        assertEquals("BIP32 derivation is fingerprint plus 5 uint32s", 24, value.size)
        fun u32le(off: Int): Long {
            var v = 0L
            for (k in 0..3) v = v or ((value[off + k].toLong() and 0xffL) shl (8 * k))
            return v
        }
        val hardened = 0x80000000L
        fun unharden(off: Int, label: String): Int {
            val raw = u32le(off)
            assertTrue("$label should be hardened", raw and hardened != 0L)
            return (raw - hardened).toInt()
        }
        return Bip32Path(
            fingerprint = value.copyOfRange(0, 4),
            purpose = unharden(4, "purpose"),
            coin = unharden(8, "coin"),
            account = unharden(12, "account"),
            chain = u32le(16).toInt(),
            index = u32le(20).toInt(),
        )
    }


    @Test
    fun aSpendAllPaymentTakesTheRestOfABatch() {
        val composer = composer()
        val done = composeBatch(
            composer,
            listOf(pay(P2TR, 100_000L), payRest(P2WPKH)),
            listOf(wallet.funded(300_000L, 0), wallet.funded(200_000L, 1))
        )
        // #797: two inputs 2 * (68 + 1) + 10, then 43 + 31, no change
        assertEquals(222L, done.fee)
        assertEquals(2, done.tx.inputs.size)
        assertEquals(2, done.tx.outputs.size)
        assertEquals(100_000L, valueTo(done, P2TR))
        assertEquals(500_000L - 100_000L - 222L, valueTo(done, P2WPKH))
        assertTrue(done.tx.outputs.none { it.scriptBytes.contentEquals(wallet.changeScript) })
        assertTrue(done.outputMaps.all { m -> m.none { it.keyType == PSBT.PSBT_OUT_BIP32_DERIVATION.toInt() } })
        assertEquals(500_000L - 222L, composer.getComposedAmountSats())
        assertEquals(
            listOf(pay(P2TR, 100_000L), payRest(P2WPKH).copy(amountSats = 399_778L)),
            composer.getComposedPayments()
        )
    }

    @Test
    fun aSpendAllWhoseRestIsDustIsRefused() {
        val pool = listOf(wallet.funded(100_000L, 0))
        // #797: 79 + 43 + 31 = 153; the rest is 100_000 - 99_500 - 153 = 347
        assertEquals(
            "refused ComposeException: Amount after fee is dust",
            batch(listOf(pay(P2TR, 99_500L), payRest(P2WPKH)), pool)
        )
        // a fixed total above the coins is not dust
        assertEquals(
            "refused ComposeException: Not enough funds",
            batch(listOf(pay(P2TR, 200_000L), payRest(P2WPKH)), pool)
        )
    }

    @Test
    fun theSameDestinationTwiceProducesSeparateOutputs() {
        val pool = listOf(wallet.funded(1_000_000L, 0))
        val two = composeBatch(composer(), listOf(pay(P2WPKH, 50_000L), pay(P2WPKH, 60_000L)), pool)
        assertEquals(3, two.tx.outputs.size) // 2 separate payments + change
        assertEquals(listOf(50_000L, 60_000L), two.tx.outputs.filter { it.scriptBytes.contentEquals(scriptOf(P2WPKH)) }.map { it.value.value }.sorted())

        // The same script in another casing produces two separate outputs.
        val mixedCase = composeBatch(composer(), listOf(pay(P2TR, 50_000L), pay(P2TR.uppercase(), 60_000L)), pool)
        assertEquals(3, mixedCase.tx.outputs.size)

        // A spend-all to a destination already paid produces two separate outputs and no change.
        val withMax = composeBatch(composer(), listOf(pay(P2SH, 50_000L), payRest(P2SH)), pool)
        assertEquals(2, withMax.tx.outputs.size)
        assertTrue(withMax.tx.outputs.all { it.scriptBytes.contentEquals(scriptOf(P2SH)) })
    }

    @Test
    fun theSameDestinationTwiceWithTheSameAmountProducesSeparateOutputs() {
        val payments = listOf(pay(P2WPKH, 50_000L), pay(P2WPKH, 50_000L))
        val composer = composer()
        val two = composeBatch(composer, payments, listOf(wallet.funded(1_000_000L, 0)))
        assertEquals(3, two.tx.outputs.size) // two identical payments + change
        assertEquals(
            listOf(50_000L, 50_000L),
            two.tx.outputs.filter { it.scriptBytes.contentEquals(scriptOf(P2WPKH)) }.map { it.value.value },
        )
        assertEquals(100_000L, composer.getComposedAmountSats())
        assertEquals(payments, composer.getComposedPayments())
        assertEquals(1_000_000L, two.tx.outputs.sumOf { it.value.value } + two.fee)
    }

    @Test
    fun changeEqualToAnyDestinationAdvancesChangeAddress() {
        val pool = listOf(wallet.funded(1_000_000L, 0))
        val a = composeBatch(composer(), listOf(pay(P2WPKH, 50_000L), pay(wallet.changeAddress, 60_000L)), pool)
        assertEquals(3, a.tx.outputs.size)
        val b = composeBatch(composer(), listOf(pay(wallet.changeAddress.uppercase(), 50_000L), pay(P2TR, 60_000L)), pool)
        assertEquals(3, b.tx.outputs.size)
        val c = composeBatch(composer(), listOf(pay(P2TR, 60_000L), payRest(wallet.changeAddress)), pool)
        assertEquals(2, c.tx.outputs.size)
    }

    @Test
    fun everyFixedPaymentIsCheckedForDust() {
        val pool = listOf(wallet.funded(1_000_000L, 0))
        assertEquals(
            "refused ComposeException: Payment 2 is dust",
            batch(listOf(pay(P2WPKH, 50_000L), pay(P2TR, 545L), pay(P2SH, 50_000L)), pool)
        )
        assertEquals(
            "refused ComposeException: Payment 1 is dust",
            batch(listOf(pay(P2TR, -1L), payRest(P2WPKH)), pool)
        )
        // the dust limit itself is a valid payment
        assertTrue(batch(listOf(pay(P2WPKH, 50_000L), pay(P2TR, 546L)), pool).startsWith("in="))
    }

    @Test
    fun theShapeOfTheListIsChecked() {
        val pool = listOf(wallet.funded(1_000_000L, 0))
        assertEquals("refused ComposeException: No payments", batch(emptyList(), pool))
        assertEquals(
            "refused ComposeException: Only one payment can spend the rest",
            batch(listOf(payRest(P2WPKH), payRest(P2TR)), pool)
        )
    }

    @Test
    fun aTotalBeyondTheMoneySupplyIsRefused() {
        val pool = listOf(wallet.funded(1_000_000L, 0))
        val refused = "refused ComposeException: Total payment is too large"
        assertEquals(refused, batch(listOf(pay(P2WPKH, Long.MAX_VALUE), pay(P2TR, 1_000L)), pool))
        assertEquals(
            refused,
            batch(listOf(pay(P2WPKH, 2_100_000_000_000_000L), pay(P2TR, 546L)), pool)
        )
    }

    @Test
    fun aBatchAboveTheCoinsIsRefused() {
        assertEquals(
            "refused ComposeException: Not enough funds",
            batch(listOf(pay(P2WPKH, 600_000L), pay(P2TR, 600_000L)), listOf(wallet.funded(1_000_000L, 0)))
        )
        // a pinned set says the selection is short, with the fee in the figure:
        // #797: 79 + 31 + 43 + 31 = 184
        assertEquals(
            "refused InsufficientSelectionException: Selected coins (100000 sats) do not cover amount + fee (100184 sats)",
            batch(listOf(pay(P2WPKH, 40_000L), pay(P2TR, 60_000L)), listOf(wallet.funded(100_000L, 0)), explicit = true)
        )
    }

    @Test
    fun leftoverChangeThatIsDustStillSaysSo() {
        // Pre-fee change is above dust, so this is not "Change is dust 1".
        // #797: after the 141 vB fee the leftover is 545, under the 546
        // dust limit: that is still "Change is dust 2".
        val amount = 1_000_000L - 686L
        assertEquals(
            "refused ComposeException: Change is dust 2",
            legacy(P2WPKH, amount, listOf(wallet.funded(1_000_000L, 0)))
        )
        // a batch whose leftover after a larger fee is also dust
        // #797: 79 + 31 + 43 + 31 = 184, leftover 516
        assertEquals(
            "refused ComposeException: Change is dust 2",
            batch(
                listOf(pay(P2WPKH, 500_000L), pay(P2TR, 499_300L)),
                listOf(wallet.funded(1_000_000L, 0))
            )
        )
    }

    @Test
    fun theChangeTypeFollowsTheMostCommonPaymentScriptType() {
        fun type(vararg addresses: String) =
            TransactionComposer.changeTypeForPayments(addresses.toList())

        // A single payment of every type is the type it always was.
        for (address in listOf(P2WPKH, P2TR, P2WSH, P2SH, P2PKH)) {
            assertEquals(address, TransactionComposer.changeTypeFor(address), type(address))
        }
        assertEquals("P2WPKH", type(P2WPKH))
        assertEquals("P2WPKH", type(P2TR))
        assertEquals("P2WPKH", type(P2WSH))
        assertEquals("P2SH", type(P2SH))
        assertEquals("P2PKH", type(P2PKH))

        // The majority wins, including when it is not the first payment.
        assertEquals("P2SH", type(P2WPKH, P2SH, P2SH))
        assertEquals("P2PKH", type(P2TR, P2PKH, P2PKH))
        // Two P2TR payments beat one P2SH; P2TR change is bech32 P2WPKH.
        assertEquals("P2WPKH", type(P2SH, P2TR, P2TR))

        // A tie goes to the earliest payment among the tied types.
        assertEquals("P2SH", type(P2SH, P2PKH))
        assertEquals("P2PKH", type(P2PKH, P2SH))
        // P2TR counts as P2WPKH change, so it ties two P2SH; P2WPKH is first.
        assertEquals("P2WPKH", type(P2WPKH, P2SH, P2TR, P2SH))
        // Two P2WPKH and two P2SH: the first of those types is P2WPKH.
        assertEquals("P2WPKH", type(P2WPKH, P2SH, P2WPKH, P2SH))
        // Same counts, but P2SH appears first.
        assertEquals("P2SH", type(P2SH, P2WPKH, P2SH, P2WPKH))

        // Three bech32 types and two P2PKH: after mapping, P2WPKH wins 3-2.
        assertEquals("P2WPKH", type(P2TR, P2WSH, P2WPKH, P2PKH, P2PKH))
    }

    @Test
    fun theSpendAllRestIsAcceptedAboveTheDustLimitAndRefusedAtOrBelowIt() {
        // The absorbed leftover must be above 546, so 547 is a
        // valid rest and 546 is refused, on both the batch and the
        // single-payment absorb path.
        val noChangeP2wpkh = 110L // #797: 79 + 31
        val acceptedCoin = 547L + noChangeP2wpkh
        val refusedCoin = 546L + noChangeP2wpkh
        assertTrue(
            legacy(P2WPKH, 0L, listOf(wallet.funded(acceptedCoin, 0)), spendAll = true).startsWith("in=")
        )
        assertEquals(
            "refused ComposeException: Amount after fee is dust",
            legacy(P2WPKH, 0L, listOf(wallet.funded(refusedCoin, 0)), spendAll = true)
        )
        // the same numbers when the typed amount equals the coin
        assertTrue(
            legacy(P2WPKH, acceptedCoin, listOf(wallet.funded(acceptedCoin, 1))).startsWith("in=")
        )
        assertEquals(
            "refused ComposeException: Amount after fee is dust",
            legacy(P2WPKH, refusedCoin, listOf(wallet.funded(refusedCoin, 1)))
        )

        // batch: no-change fee for P2TR + P2WPKH is 79 + 43 + 31 = 153
        val noChangeBatch = 153L
        val coin = 100_000L
        assertTrue(
            batch(
                listOf(pay(P2TR, coin - 547L - noChangeBatch), payRest(P2WPKH)),
                listOf(wallet.funded(coin, 2))
            ).startsWith("in=")
        )
        assertEquals(
            "refused ComposeException: Amount after fee is dust",
            batch(
                listOf(pay(P2TR, coin - 546L - noChangeBatch), payRest(P2WPKH)),
                listOf(wallet.funded(coin, 4))
            )
        )
        assertEquals(
            "refused ComposeException: Amount after fee is dust",
            batch(
                listOf(pay(P2TR, coin - 545L - noChangeBatch), payRest(P2WPKH)),
                listOf(wallet.funded(coin, 3))
            )
        )
    }

    @Test
    fun aSpendAllBatchShortOfItsFixedTotalSaysNotEnoughFunds() {
        val pool = listOf(wallet.funded(100_000L, 0))
        // fixed payments already exceed the coins
        assertEquals(
            "refused ComposeException: Not enough funds",
            batch(listOf(pay(P2TR, 200_000L), payRest(P2WPKH)), pool)
        )
        // the coins cover the fixed payments but not the fee
        // 96 + 43 + 31 = 170, so 99_900 + 170 > 100_000
        assertEquals(
            "refused ComposeException: Not enough funds",
            batch(listOf(pay(P2TR, 99_900L), payRest(P2WPKH)), pool)
        )
    }

    @Test
    fun paymentAddressesAreNormalisedOrRefusedClearly() {
        val pool = listOf(wallet.funded(1_000_000L, 0))
        val plain = batch(listOf(pay(P2TR, 50_000L), pay(P2WPKH, 60_000L)), pool)
        assertTrue(plain.startsWith("in="))
        assertEquals(plain, batch(listOf(pay(" $P2TR", 50_000L), pay(P2WPKH, 60_000L)), pool))
        assertEquals(plain, batch(listOf(pay(P2TR, 50_000L), pay("\t$P2WPKH  ", 60_000L)), pool))
        assertEquals(plain, batch(listOf(pay(P2TR.uppercase(), 50_000L), pay(P2WPKH, 60_000L)), pool))
        val base58 = batch(listOf(pay(P2PKH, 50_000L), pay(P2WPKH, 60_000L)), pool)
        assertEquals(base58, batch(listOf(pay("$P2PKH ", 50_000L), pay(P2WPKH, 60_000L)), pool))

        val invalid = "refused ComposeException: Payment 1 is not a valid address"
        assertEquals(
            invalid,
            batch(
                listOf(
                    pay("bc1P0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0", 50_000L),
                    pay(P2WPKH, 60_000L)
                ),
                pool
            )
        )
        assertEquals(invalid, batch(listOf(pay("not-an-address", 50_000L), pay(P2WPKH, 60_000L)), pool))
        assertEquals(invalid, batch(listOf(pay("   ", 50_000L), pay(P2WPKH, 60_000L)), pool))
        // The Kelvin sign (U+212A) lowercases to ASCII k. It must be
        // refused before case folding, not silently accepted as the
        // checksum-valid ASCII address.
        val kelvin = P2TR.uppercase().replace("K", "\u212A")
        assertEquals(invalid, batch(listOf(pay(kelvin, 50_000L), pay(P2WPKH, 60_000L)), pool))
        assertEquals(
            "refused ComposeException: Payment 2 is not a valid address",
            batch(
                listOf(pay(P2WPKH, 50_000L), pay("bc1Qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4", 60_000L)),
                pool
            )
        )
        assertEquals(
            "refused ComposeException: Payment 1 is on the wrong network",
            batch(
                listOf(pay("tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx", 50_000L), pay(P2WPKH, 60_000L)),
                pool
            )
        )
        val testnetP2pkh = ECKey.fromPrivate(ByteArray(32) { 1 })
            .toAddress(TestNet3Params.get()).toString()
        assertEquals(
            "refused ComposeException: Payment 1 is on the wrong network",
            batch(
                listOf(pay(testnetP2pkh, 50_000L), pay(P2WPKH, 60_000L)),
                pool
            )
        )
    }

    @Test
    fun aBatchThatFitsExactlyHasNoChangeAndTheFeeCoversTheSignedSize() {
        // I3: coins == payments + the no-change fee. Payments stay at
        // the amounts given; there is no change output.
        // #797: 79 + 31 + 43 = 153
        val feeNoChange = 153L
        val payments = listOf(pay(P2WPKH, 50_000L), pay(P2TR, 40_000L))
        val coin = 90_000L + feeNoChange
        val funded = wallet.funded(coin, 0)
        val composer = composer()
        val done = composeBatch(composer, payments, listOf(funded))
        assertEquals(2, done.tx.outputs.size)
        assertEquals(50_000L, valueTo(done, P2WPKH))
        assertEquals(40_000L, valueTo(done, P2TR))
        assertEquals(feeNoChange, done.fee)
        assertEquals(coin - 90_000L, done.fee)
        assertTrue(done.tx.outputs.none { it.scriptBytes.contentEquals(wallet.changeScript) })
        assertEquals(90_000L, composer.getComposedAmountSats())

        val signed = signNative(done.tx, funded.hex, wallet.privateKey(0))
        val real = signed.virtualTransactionSize
        assertTrue(
            "estimate $feeNoChange vB must cover the signed size $real vB",
            feeNoChange >= real
        )
        assertEquals(coin - signed.outputs.sumOf { it.value.value }, done.fee)

        // the same exact fill on the single-payment path
        val singleFee = 110L // #797: 79 + 31
        val singleCoin = 50_000L + singleFee
        val singleFunded = wallet.funded(singleCoin, 1)
        val single = composeBatch(composer(), listOf(pay(P2WPKH, 50_000L)), listOf(singleFunded))
        assertEquals(1, single.tx.outputs.size)
        assertEquals(50_000L, valueTo(single, P2WPKH))
        assertEquals(singleFee, single.fee)
        val signedSingle = signNative(single.tx, singleFunded.hex, wallet.privateKey(1))
        val realSingle = signedSingle.virtualTransactionSize
        assertTrue(
            "single estimate $singleFee vB must cover the signed size $realSingle vB",
            singleFee >= realSingle
        )
    }


    @Test
    fun aBatchDoesNotTakeTheFeeOutOfAFixedPayment() {
        // A single payment equal to the coin pays the fee out of itself;
        // a batch whose total equals the coin does not touch either payment.
        assertTrue(batch(listOf(pay(P2WPKH, 1_000_000L)), listOf(wallet.funded(1_000_000L, 0))).startsWith("in="))
        assertEquals(
            "refused InsufficientSelectionException: Selected coins (1000000 sats) do not cover amount + fee (1000184 sats)",
            batch(
                listOf(pay(P2WPKH, 400_000L), pay(P2TR, 600_000L)),
                listOf(wallet.funded(1_000_000L, 0)),
                explicit = true
            )
        )
    }

    @Test
    fun selectionCountsEveryOutputOfTheBatch() {
        // A coin that covers the total + dust + a two-output fee (79 + 31 +
        // 31 = 141) but not the three-output one (79 + 31 + 43 + 31 = 184)
        // must be passed over for one that does.
        val total = 50_000L + 20_000L
        val tight = wallet.funded(total + 546L + 141L, 0)
        val roomy = wallet.funded(1_000_000L, 1)
        val done = composeBatch(composer(), listOf(pay(P2WPKH, 50_000L), pay(P2TR, 20_000L)), listOf(tight, roomy))
        assertEquals(1, done.tx.inputs.size)
        assertEquals(roomy.utxo.txHash, done.tx.inputs[0].outpoint.hash.toString())
        assertEquals(184L, done.fee)
    }

    @Test
    fun outputScriptsForFeeListsEveryPaymentThenChange() {
        val a = byteArrayOf(1)
        val b = byteArrayOf(2)
        val c = byteArrayOf(3)
        assertEquals(listOf(a, b, c), TransactionComposer.outputScriptsForFee(listOf(a, b), c, withChange = true))
        assertEquals(listOf(a, b), TransactionComposer.outputScriptsForFee(listOf(a, b), c, withChange = false))
        // a change script that could not be built counts as the largest output
        val unknown = TransactionComposer.outputScriptsForFee(listOf(a), null, withChange = true)
        assertEquals(2, unknown.size)
        assertEquals(0, unknown[1].size)
    }

    // ---- #722 step 3: change and output-shuffle rules ----

    private fun changeTypeOf(done: Composed, from: Wallet): String {
        for (type in listOf("P2PKH", "P2SH", "P2WPKH")) {
            val script = scriptFromXpub(from, chain = 1, index = CHANGE_INDEX, changeType = type)
            if (done.tx.outputs.any { it.scriptBytes.contentEquals(script) }) return type
        }
        return "none"
    }

    @Test
    fun changeAlwaysUsesTheSendingCollectionsOwnAddressType() {
        val params = SentinelState.getNetworkParam()!!
        val bip44 = Wallet(params, purpose = 44)
        val bip49 = Wallet(params, purpose = 49)
        val bip84 = Wallet(params, purpose = 84)
        val pool = { from: Wallet -> listOf(from.funded(2_000_000L, 0)) }
        // Every payee type, alone and mixed in a batch.
        val mixes = listOf(
            listOf(P2PKH), listOf(P2SH), listOf(P2WPKH), listOf(P2WSH), listOf(P2TR),
            listOf(P2PKH, P2SH, P2TR), listOf(P2TR, P2WSH, P2PKH, P2SH),
        )
        for ((from, own) in listOf(bip44 to "P2PKH", bip49 to "P2SH", bip84 to "P2WPKH")) {
            for (mix in mixes) {
                val payments = mix.mapIndexed { i, a -> pay(a, 20_000L + i) }
                val done = composeBatch(composer(from), payments, pool(from))
                assertEquals("$own collection paying $mix", payments.size + 1, done.tx.outputs.size)
                assertEquals("$own collection paying $mix", own, changeTypeOf(done, from))
            }
        }
    }

    @Test
    fun aSinglePostmixPaymentStillSendsChangeInThePaymentType() {
        val pool = listOf(postmix.funded(1_000_000L, 0))
        for ((address, own) in listOf(P2PKH to "P2PKH", P2SH to "P2SH", P2WPKH to "P2WPKH", P2TR to "P2WPKH")) {
            val done = composeBatch(composer(postmix), listOf(pay(address, 50_000L)), pool)
            assertEquals(address, own, changeTypeOf(done, postmix))
        }
    }

    @Test
    fun changeIsRederivableFromTheAccountKeyAfterTheShuffle() {
        val params = SentinelState.getNetworkParam()!!
        val bip49 = Wallet(params, purpose = 49).also { it.pub.fingerPrint = it.masterFingerprint }
        val payments = listOf(pay(bip49.receiveAddress(2), 30_000L), pay(P2TR, 40_000L), pay(P2PKH, 50_000L))
        val positions = HashSet<Int>()
        repeat(40) {
            val done = composeBatch(composer(bip49), payments, listOf(bip49.funded(1_000_000L, 0)))
            // Find the one output that carries a derivation, then re-derive
            // the key from the account xpub at the path written there.
            val labelled = done.outputMaps.indices.filter { derivationEntries(done.outputMaps[it]).isNotEmpty() }
            assertEquals(1, labelled.size)
            val pos = labelled.single()
            positions.add(pos)
            val entry = derivationEntries(done.outputMaps[pos]).single()
            val path = parseBip32Derivation(entry.value)
            assertEquals(1, path.chain)
            assertEquals(CHANGE_INDEX, path.index)
            assertEquals(49, path.purpose)
            assertArrayEquals(Hex.decode(bip49.masterFingerprint), path.fingerprint)
            val rederived = scriptFromXpub(bip49, chain = path.chain, index = path.index, changeType = "P2SH")
            assertArrayEquals("change script re-derived at the written path", rederived, done.tx.outputs[pos].scriptBytes)
            assertArrayEquals(pubFromXpub(bip49, path.chain, path.index), entry.keyData)
            // The own receive address payment is not the change.
            val ownScript = scriptOf(bip49.receiveAddress(2))
            assertFalse(ownScript.contentEquals(rederived))
        }
        assertTrue("change landed in more than one position", positions.size > 1)
    }

    @Test
    fun aPaymentToOurOwnChangeAddressAdvancesChangeIndexRatherThanMarkingPaymentAsChange() {
        val params = SentinelState.getNetworkParam()!!
        val hd = HD_Account(params, wallet.zpub, "", 0)
        val ownChange0 = SegwitAddress(hd.getChain(1).getAddressAt(CHANGE_INDEX).ecKey.pubKey, params).bech32AsString
        val ownChange1 = SegwitAddress(hd.getChain(1).getAddressAt(CHANGE_INDEX + 1).ecKey.pubKey, params).bech32AsString
        val pool = listOf(wallet.funded(1_000_000L, 0))
        val res = composeBatch(composer(), listOf(pay(P2TR, 30_000L), pay(ownChange0, 40_000L)), pool)
        assertEquals(3, res.tx.outputs.size)
        val changeOut = res.tx.outputs.single { it.scriptBytes.contentEquals(scriptOf(ownChange1)) }
        assertEquals(1_000_000L - 70_000L - res.fee, changeOut.value.value)
    }

    @Test
    fun aBatchIsCappedAtTenOutputsCountingChange() {
        val pool = listOf(wallet.funded(5_000_000L, 0))
        val tooMany = "refused ComposeException: A transaction can have at most 10 outputs, counting change"
        fun pays(n: Int) = (0 until n).map { pay(wallet.receiveAddress(10 + it), 20_000L + it) }

        // Nine payments plus change: ten outputs, allowed.
        val nine = composeBatch(composer(), pays(9), pool)
        assertEquals(10, nine.tx.outputs.size)
        // Ten payments plus change: eleven outputs, refused.
        assertEquals(tooMany, batch(pays(10), pool))
        // Eleven payments: refused whatever the change.
        assertEquals(tooMany, batch(pays(11), pool))
        assertEquals(tooMany, batch(pays(10) + listOf(payRest(wallet.receiveAddress(40))), pool))

        // Ten payments with no change: ten outputs, allowed. A spend-all
        // tenth payment, and an exact fill.
        val tenRest = composeBatch(composer(), pays(9) + listOf(payRest(wallet.receiveAddress(40))), pool)
        assertEquals(10, tenRest.tx.outputs.size)
        assertTrue(tenRest.tx.outputs.none { it.scriptBytes.contentEquals(wallet.changeScript) })
        // #797: one P2WPKH input, ten P2WPKH outputs, no change: 79 + 310 = 389 vB
        val exactPool = listOf(wallet.funded(pays(10).sumOf { it.amountSats } + 389L, 0))
        val exact = composeBatch(composer(), pays(10), exactPool)
        assertEquals(10, exact.tx.outputs.size)
        assertEquals(389L, exact.fee)
        // One sat more leaves change, which would be the eleventh output.
        assertEquals(tooMany, batch(pays(10), listOf(wallet.funded(pays(10).sumOf { it.amountSats } + 100_000L, 0))))
    }

    @Test
    fun aPostmixBatchRefusesLegacyAndNestedPayees() {
        val pool = listOf(postmix.funded(2_000_000L, 0))
        val refused =
            "refused ComposeException: A Postmix batch cannot pay a legacy (1...) or nested SegWit (3...) address"
        assertEquals(refused, batch(listOf(pay(P2WPKH, 30_000L), pay(P2PKH, 40_000L)), pool, from = postmix))
        assertEquals(refused, batch(listOf(pay(P2SH, 30_000L), pay(P2TR, 40_000L)), pool, from = postmix))
        assertEquals(refused, batch(listOf(pay(P2WPKH, 30_000L), payRest(P2SH)), pool, from = postmix))
        // A single Postmix payment to a legacy or nested address is unchanged.
        for (address in listOf(P2PKH, P2SH)) {
            val done = composeBatch(composer(postmix), listOf(pay(address, 50_000L)), pool)
            assertEquals(2, done.tx.outputs.size)
        }
        // A Postmix batch of native SegWit and Taproot payees is allowed,
        // and its change is native SegWit.
        val ok = composeBatch(
            composer(postmix),
            listOf(pay(P2WPKH, 30_000L), pay(P2TR, 40_000L), pay(P2WSH, 50_000L)),
            pool
        )
        assertEquals(4, ok.tx.outputs.size)
        assertEquals("P2WPKH", changeTypeOf(ok, postmix))
        // Other collections are not affected by the Postmix rule.
        val deposit = composeBatch(composer(), listOf(pay(P2PKH, 30_000L), pay(P2SH, 40_000L)), listOf(wallet.funded(2_000_000L, 0)))
        assertEquals(3, deposit.tx.outputs.size)
    }

    @Test
    fun aSendMaxPaymentInABatchTakesTheSelectedCoinsMinusTheOtherPaymentsAndTheFee() {
        // Pinned coins: the max payee gets exactly the selected total minus
        // the fixed payments minus the no-change fee.
        val pinned = listOf(wallet.funded(300_000L, 0), wallet.funded(150_000L, 1))
        val composer = composer()
        val done = composeBatch(
            composer,
            listOf(pay(P2TR, 100_000L), pay(P2SH, 50_000L), payRest(P2WPKH)),
            pinned,
            explicit = true
        )
        // #797: two P2WPKH inputs 148, outputs 43 + 32 + 31, no change
        assertEquals(254L, done.fee)
        assertEquals(3, done.tx.outputs.size)
        assertEquals(450_000L - 150_000L - 254L, valueTo(done, P2WPKH))
        assertEquals(100_000L, valueTo(done, P2TR))
        assertEquals(50_000L, valueTo(done, P2SH))
        // Nothing left over for the max payee beyond dust is refused clearly.
        assertEquals(
            "refused ComposeException: Amount after fee is dust",
            batch(listOf(pay(P2TR, 449_500L), payRest(P2WPKH)), pinned, explicit = true)
        )
        assertEquals(
            "refused ComposeException: Only one payment can spend the rest",
            batch(listOf(payRest(P2TR), pay(P2SH, 1_000L), payRest(P2WPKH)), pinned, explicit = true)
        )
    }

    // ---- value-balance guard ----

    /** Input values as the PSBT itself records them, read independently of the composer. */
    private fun psbtInputSum(composer: TransactionComposer): Long {
        val decoded = decode(composer.getPSBT()?.toBytes() ?: error("composer returned no PSBT"))
        val params = SentinelState.getNetworkParam()!!
        return decoded.inputMaps.mapIndexed { i, map ->
            val witness = map.firstOrNull { it.keyType == (PSBT.PSBT_IN_WITNESS_UTXO.toInt() and 0xff) }
            val nonWitness = map.firstOrNull { it.keyType == (PSBT.PSBT_IN_NON_WITNESS_UTXO.toInt() and 0xff) }
            when {
                witness != null -> TransactionOutput(params, null, witness.value, 0).value.value
                nonWitness != null -> Transaction(params, nonWitness.value)
                    .getOutput(decoded.tx.getInput(i.toLong()).outpoint.index).value.value
                else -> error("input $i has no UTXO record")
            }
        }.sum()
    }

    private fun assertBalances(
        composer: TransactionComposer,
        payments: List<String>,
        change: ByteArray?,
        feeAbovePayments: Boolean = false,
    ) {
        val decoded = decode(composer.getPSBT()?.toBytes() ?: error("composer returned no PSBT"))
        val inputs = psbtInputSum(composer)
        val scripts = payments.map { scriptOf(it) }
        val paid = decoded.tx.outputs.filter { o -> scripts.any { it.contentEquals(o.scriptBytes) } }.sumOf { it.value.value }
        val changeValue = if (change == null) 0L else decoded.tx.outputs.filter { it.scriptBytes.contentEquals(change) }.sumOf { it.value.value }
        val fee = inputs - decoded.tx.outputs.sumOf { it.value.value }
        assertEquals(composer.getComposedFeeSats(), fee)
        assertEquals("inputs == payments + change + fee", inputs, paid + changeValue + fee)
        if (feeAbovePayments) {
            assertTrue("fee $fee is above payments $paid", fee > paid)
        } else {
            assertTrue("fee $fee is not above payments $paid", fee <= paid)
        }
    }

    private fun refusalOf(composer: TransactionComposer, block: suspend (TransactionComposer) -> Boolean): Throwable? =
        runBlocking {
            withTimeout(20_000) {
                val fee = async { composer.getMinerFee().receive() }
                try {
                    block(composer)
                    fee.await()
                    null
                } catch (e: TransactionComposer.ComposeException) {
                    fee.cancel()
                    e
                }
            }
        }

    @Test
    fun theValueBalanceHoldsForSingleBatchSendMaxAndNoChangeTransactions() {
        // single payment with change
        var c = composer()
        composeBatch(c, listOf(pay(P2WPKH, 50_000L)), listOf(wallet.funded(1_000_000L, 0)))
        assertBalances(c, listOf(P2WPKH), wallet.changeScript)

        // batch with change
        c = composer()
        composeBatch(c, listOf(pay(P2WPKH, 50_000L), pay(P2TR, 40_000L), pay(P2SH, 30_000L)), listOf(wallet.funded(1_000_000L, 0)))
        assertBalances(c, listOf(P2WPKH, P2TR, P2SH), wallet.changeScript)

        // single spend-all
        c = composer()
        runBlocking {
            withTimeout(20_000) {
                val fee = async { c.getMinerFee().receive() }
                assertTrue(c.compose(ArrayList(listOf(wallet.funded(300_000L, 0).utxo, wallet.funded(200_000L, 1).utxo)), P2TR, 1000L, 0L, spendAll = true))
                fee.await()
            }
        }
        assertBalances(c, listOf(P2TR), null)

        // batch send max on pinned coins
        c = composer()
        composeBatch(c, listOf(pay(P2TR, 100_000L), payRest(P2WPKH)), listOf(wallet.funded(300_000L, 0), wallet.funded(150_000L, 1)), explicit = true)
        assertBalances(c, listOf(P2TR, P2WPKH), null)

        // batch that fits exactly, no change
        val feeNoChange = 153L
        c = composer()
        composeBatch(c, listOf(pay(P2WPKH, 50_000L), pay(P2TR, 40_000L)), listOf(wallet.funded(90_000L + feeNoChange, 0)))
        assertBalances(c, listOf(P2WPKH, P2TR), null)

        // legacy and nested inputs, whose values ride in the non-witness UTXO
        for (purpose in listOf(44, 49)) {
            val from = Wallet(SentinelState.getNetworkParam()!!, purpose = purpose)
            c = composer(from)
            composeBatch(c, listOf(pay(P2WPKH, 50_000L)), listOf(from.funded(1_000_000L, 0)))
            assertBalances(c, listOf(P2WPKH), from.changeScript)
        }
    }

    @Test
    fun aDroppedChangeOutputIsRefusedInsteadOfBecomingFee() {
        val c = composer().apply {
            builtTxFaultForTest = { tx ->
                val kept = tx.outputs.filterNot { it.scriptBytes.contentEquals(wallet.changeScript) }
                tx.clearOutputs()
                kept.forEach { tx.addOutput(it) }
            }
        }
        val failure = refusalOf(c) {
            it.composePayments(ArrayList(listOf(wallet.funded(1_000_000L, 0).utxo)), listOf(pay(P2WPKH, 50_000L), pay(P2TR, 40_000L)), 1000L)
        }
        assertTrue("got $failure", failure is TransactionComposer.ValueBalanceException)
        assertEquals(null, c.getPSBT())
        assertEquals(null, c.getComposedFeeSats())
    }

    @Test
    fun aMiscomputedSendMaxIsRefused() {
        // The max output loses 50,000 sats, which would go to the miners.
        val c = composer().apply {
            builtTxFaultForTest = { tx ->
                val max = tx.outputs.first { it.scriptBytes.contentEquals(scriptOf(P2WPKH)) }
                max.value = Coin.valueOf(max.value.value - 50_000L)
            }
        }
        val failure = refusalOf(c) {
            it.composePayments(
                ArrayList(listOf(wallet.funded(300_000L, 0).utxo, wallet.funded(150_000L, 1).utxo)),
                listOf(pay(P2TR, 100_000L), payRest(P2WPKH)),
                1000L,
                explicitSelection = true
            )
        }
        assertTrue("got $failure", failure is TransactionComposer.ValueBalanceException)
        assertEquals(null, c.getPSBT())

        // A single spend-all whose output is short by more than dust.
        val single = composer().apply {
            builtTxFaultForTest = { tx ->
                val out = tx.outputs[0]
                out.value = Coin.valueOf(out.value.value - 5_000L)
            }
        }
        val singleFailure = refusalOf(single) {
            it.compose(ArrayList(listOf(wallet.funded(500_000L, 0).utxo)), P2TR, 1000L, 0L, spendAll = true)
        }
        assertTrue("got $singleFailure", singleFailure is TransactionComposer.ValueBalanceException)
    }

    /**
     * Raises the witness value recorded for native SegWit input 0.
     * The previous-transaction record is removed from this faulty PSBT:
     * keeping it would describe the original input, and rewriting it
     * would not match the transaction id the input spends.
     */
    private fun raiseRecordedInput(built: PSBT, by: Long) {
        val params = SentinelState.getNetworkParam()!!
        built.setPsbtInputs(ArrayList(built.psbtInputs))
        built.psbtInputs.removeAll { entry ->
            entry.keyType?.firstOrNull()?.toInt()?.and(0xff) == (PSBT.PSBT_IN_NON_WITNESS_UTXO.toInt() and 0xff)
        }
        val index = built.transaction.getInput(0).outpoint.index
        for (entry in built.psbtInputs) {
            val type = entry.keyType?.firstOrNull()?.toInt()?.and(0xff) ?: continue
            if (type == (PSBT.PSBT_IN_WITNESS_UTXO.toInt() and 0xff)) {
                val out = TransactionOutput(params, null, entry.data, 0)
                out.value = Coin.valueOf(out.value.value + by)
                entry.data = out.bitcoinSerialize()
            } else if (type == (PSBT.PSBT_IN_NON_WITNESS_UTXO.toInt() and 0xff)) {
                val prev = Transaction(params, entry.data)
                val out = prev.getOutput(index)
                out.value = Coin.valueOf(out.value.value + by)
                entry.data = prev.bitcoinSerialize()
            }
        }
    }

    @Test
    fun aNoChangeRemainderBelowDustMayGoToTheFeeButNotDustOrMore() {
        // The composer refuses dust change, so a sub-dust remainder only
        // reaches the fee through a fault. Raise the input value the PSBT
        // records, which leaves every payment as it was and moves the
        // difference into the fee.
        val feeNoChange = 153L
        fun noChangeBatch(extra: Long): Pair<TransactionComposer, Throwable?> {
            val c = composer().apply { builtPsbtFaultForTest = { raiseRecordedInput(it, extra) } }
            val failure = refusalOf(c) {
                it.composePayments(
                    ArrayList(listOf(wallet.funded(90_000L + feeNoChange, 0).utxo)),
                    listOf(pay(P2WPKH, 50_000L), pay(P2TR, 40_000L)),
                    1000L
                )
            }
            return c to failure
        }
        val dust = 546L
        val (allowed, allowedFailure) = noChangeBatch(dust - 1)
        assertEquals("a remainder below dust goes to the fee", null, allowedFailure)
        val allowedTx = decode(allowed.getPSBT()!!.toBytes()!!).tx
        assertEquals(feeNoChange + dust - 1, psbtInputSum(allowed) - allowedTx.outputs.sumOf { it.value.value })
        assertEquals("the reported fee includes the remainder", feeNoChange + dust - 1, allowed.getComposedFeeSats())

        val (refused, refusedFailure) = noChangeBatch(dust)
        assertTrue("got $refusedFailure", refusedFailure is TransactionComposer.ValueBalanceException)
        assertEquals(null, refused.getPSBT())

        // With a change output, even one sat above the fee for the rate is refused.
        val withChange = composer().apply { builtPsbtFaultForTest = { raiseRecordedInput(it, 1L) } }
        val changeFailure = refusalOf(withChange) {
            it.composePayments(ArrayList(listOf(wallet.funded(1_000_000L, 0).utxo)), listOf(pay(P2WPKH, 50_000L)), 1000L)
        }
        assertTrue("got $changeFailure", changeFailure is TransactionComposer.ValueBalanceException)

        // A send max never leaves a remainder to the fee either.
        val max = composer().apply { builtPsbtFaultForTest = { raiseRecordedInput(it, 1L) } }
        val maxFailure = refusalOf(max) {
            it.composePayments(
                ArrayList(listOf(wallet.funded(300_000L, 0).utxo, wallet.funded(150_000L, 1).utxo)),
                listOf(pay(P2TR, 100_000L), payRest(P2WPKH)),
                1000L,
                explicitSelection = true
            )
        }
        assertTrue("got $maxFailure", maxFailure is TransactionComposer.ValueBalanceException)
    }

    /** The review diagram of what [composer] built, as the Send screen builds it. */
    private fun reviewPage(composer: TransactionComposer): TxDiagramPage {
        val decoded = decode(composer.getPSBT()?.toBytes() ?: error("composer returned no PSBT"))
        val payments = composer.getComposedPayments()!!.map { it.address }
        return paginateTxDiagram(
            diagramFor(
                inputs = listOf(TxDiagramInput("inputs", psbtInputSum(composer))),
                outputs = decoded.tx.outputs.map { TxDiagramOutput(it.scriptBytes, it.value.value) },
                destinationAddress = payments.first(),
                params = SentinelState.getNetworkParam()!!,
                coinLabels = emptyMap(),
                addressLabels = emptyMap(),
                batchPaymentAddresses = payments.takeIf { it.size > 1 },
            )
        )
    }

    @Test
    fun aFeeAboveThePaymentsIsBuiltAndWarnedAbout() {
        // A corrupted composer is still refused, whatever the fee warning.
        val c = composer().apply {
            builtTxFaultForTest = { tx ->
                val kept = tx.outputs.filterNot { it.scriptBytes.contentEquals(wallet.changeScript) }
                tx.clearOutputs()
                kept.forEach { tx.addOutput(it) }
            }
        }
        val failure = refusalOf(c) {
            it.composePayments(ArrayList(listOf(wallet.funded(5_000_000L, 0).utxo)), listOf(pay(P2WPKH, 10_000L)), 1000L)
        }
        assertTrue("got $failure", failure is TransactionComposer.ValueBalanceException)

        val elevated = SuggestedFee()
        elevated.defaultPerKB = BigInteger.valueOf(10_000L) // 10 sat/vB
        FeeUtil.getInstance().suggestedFee = elevated

        val small = composer()
        composeBatch(small, listOf(pay(P2WPKH, 700L), pay(P2TR, 700L)), listOf(wallet.funded(1_000_000L, 0)))
        assertEquals(1_840L, small.getComposedFeeSats())
        assertBalances(small, listOf(P2WPKH, P2TR), wallet.changeScript, feeAbovePayments = true)
        val batchPage = reviewPage(small)
        assertTrue(batchPage.feeIsHigh)
        assertTrue(batchPage.feeExceedsPayments)
        assertEquals(com.samourai.sentinel.R.string.send_tx_diagram_fee_exceeds_payments, highFeeWarningRes(batchPage))

        val single = composer()
        composeBatch(single, listOf(pay(P2WPKH, 700L)), listOf(wallet.funded(1_000_000L, 0)))
        assertBalances(single, listOf(P2WPKH), wallet.changeScript, feeAbovePayments = true)
        val singlePage = reviewPage(single)
        assertTrue(singlePage.feeIsHigh)
        assertTrue(singlePage.feeExceedsPayments)
        assertEquals(com.samourai.sentinel.R.string.send_tx_diagram_fee_exceeds_payment, highFeeWarningRes(singlePage))

        // A fee rate above the highest rate the fee controls allow is still refused.
        val suggested = SuggestedFee()
        suggested.defaultPerKB = BigInteger.valueOf(2_000_000L) // 2000 sat/vB
        FeeUtil.getInstance().suggestedFee = suggested
        for (payments in listOf(
            listOf(pay(P2WPKH, 1_000_000L)),
            listOf(pay(P2WPKH, 1_000_000L), pay(P2TR, 1_000_000L)),
            listOf(pay(P2WPKH, 700L), pay(P2TR, 700L)),
        )) {
            val high = composer()
            val highFailure = refusalOf(high) {
                it.composePayments(ArrayList(listOf(wallet.funded(5_000_000L, 0).utxo)), payments, 1000L)
            }
            assertTrue("got $highFailure", highFailure is TransactionComposer.FeeLimitException)
            assertEquals(null, high.getPSBT())
            assertTrue(highFailure!!.message!!.contains("highest fee rate"))
        }
    }

    @Test
    fun theHighFeeWarningUsesTheSumOfBatchPaymentsWithoutChange() {
        // One P2WPKH input: 79 + 31 + 43 + 31 for change = 184 sats
        // at 1 sat/vB.
        fun page(first: Long, second: Long, coin: Long): Pair<TransactionComposer, TxDiagramPage> {
            val c = composer()
            composeBatch(c, listOf(pay(P2WPKH, first), pay(P2TR, second)), listOf(wallet.funded(coin, 0)))
            assertEquals(184L, c.getComposedFeeSats())
            return c to reviewPage(c)
        }

        // Above 10% of the first payment alone, but below 10% of both.
        val (quietComposer, quiet) = page(1_000L, 2_000L, 1_000_000L)
        assertFalse(quiet.feeIsHigh)
        assertEquals(null, highFeeWarningRes(quiet))
        assertBalances(quietComposer, listOf(P2WPKH, P2TR), wallet.changeScript)

        // Exactly 10% of the sum: quiet.
        val exactTx = TxDiagramOutput(scriptOf(P2WPKH), 1_000L)
        fun synthetic(fee: Long) = paginateTxDiagram(
            diagramFor(
                inputs = listOf(TxDiagramInput("a", 3_000L + 500_000L + fee)),
                outputs = listOf(
                    TxDiagramOutput(wallet.changeScript, 500_000L),
                    exactTx,
                    TxDiagramOutput(scriptOf(P2TR), 2_000L),
                ),
                destinationAddress = P2WPKH,
                params = SentinelState.getNetworkParam()!!,
                coinLabels = emptyMap(),
                addressLabels = emptyMap(),
                batchPaymentAddresses = listOf(P2WPKH, P2TR),
            )
        )
        assertFalse(synthetic(300L).feeIsHigh)
        assertTrue(synthetic(301L).feeIsHigh)
        assertFalse(synthetic(3_000L).feeExceedsPayments)
        assertEquals(com.samourai.sentinel.R.string.send_tx_diagram_fee_high_batch, highFeeWarningRes(synthetic(3_000L)))
        assertTrue(synthetic(3_001L).feeExceedsPayments)

        // Above 10% of both payments, below their sum: warns despite a large change.
        val (_, warned) = page(800L, 800L, 1_000_000L)
        assertTrue(warned.feeIsHigh)
        assertFalse(warned.feeExceedsPayments)
        assertEquals(com.samourai.sentinel.R.string.send_tx_diagram_fee_high_batch, highFeeWarningRes(warned))
    }

    @Test
    fun missingOrDisagreeingPsbtInputValuesAreRefused() {
        val missing = composer().apply {
            builtPsbtFaultForTest = { built ->
                built.setPsbtInputs(ArrayList(built.psbtInputs.filter { entry ->
                    val type = entry.keyType?.firstOrNull()?.toInt()?.and(0xff)
                    type != (PSBT.PSBT_IN_WITNESS_UTXO.toInt() and 0xff) &&
                        type != (PSBT.PSBT_IN_NON_WITNESS_UTXO.toInt() and 0xff)
                }))
            }
        }
        val missingFailure = refusalOf(missing) {
            it.composePayments(
                ArrayList(listOf(wallet.funded(1_000_000L, 0).utxo)),
                listOf(pay(P2WPKH, 50_000L), pay(P2TR, 40_000L)),
                1000L
            )
        }
        assertTrue("got " + missingFailure, missingFailure is TransactionComposer.ValueBalanceException)
        assertEquals(null, missing.getPSBT())

        val disagree = composer().apply {
            builtPsbtFaultForTest = { built ->
                val entry = built.psbtInputs.first {
                    it.keyType?.firstOrNull()?.toInt()?.and(0xff) == (PSBT.PSBT_IN_WITNESS_UTXO.toInt() and 0xff)
                }
                val out = TransactionOutput(SentinelState.getNetworkParam()!!, null, entry.data, 0)
                out.value = Coin.valueOf(out.value.value + 1L)
                entry.data = out.bitcoinSerialize()
            }
        }
        val disagreeFailure = refusalOf(disagree) {
            it.composePayments(
                ArrayList(listOf(wallet.funded(1_000_000L, 0).utxo)),
                listOf(pay(P2WPKH, 50_000L), pay(P2TR, 40_000L)),
                1000L
            )
        }
        assertTrue("got " + disagreeFailure, disagreeFailure is TransactionComposer.ValueBalanceException)
        assertEquals(null, disagree.getPSBT())
    }

    // ---- review diagram and compose state regressions ----

    private fun ownMatch(label: String, account: Int = 0) =
        OwnOutputMatch(
            collectionId = label, collectionLabel = label, pubKey = "pub-$label",
            chain = 0, index = 0, account = account,
        )

    private fun reusedAt(address: String, label: String) =
        ReusedOwnAddress(
            address = address, collectionId = label, collectionLabel = label,
            chain = 0, index = 0, reason = ReuseReason.RECEIVED_FUNDS,
            whirlpool = null, target = null, noSwap = null,
            freshness = FreshnessState.CONFIRMED, lastGoodSync = 0L,
        )

    private fun batchDiagram(
        c: TransactionComposer,
        own: Map<String, List<OwnOutputMatch>> = emptyMap(),
        reused: Map<String, ReusedOwnAddress> = emptyMap(),
        labels: Map<String, String> = emptyMap(),
        fromPicker: Boolean = false,
    ): TxDiagram {
        val decoded = decode(c.getPSBT()?.toBytes() ?: error("composer returned no PSBT"))
        val payments = c.getComposedPayments()!!.map { it.address }
        return diagramFor(
            inputs = listOf(TxDiagramInput("inputs", psbtInputSum(c))),
            outputs = decoded.tx.outputs.map { TxDiagramOutput(it.scriptBytes, it.value.value) },
            destinationAddress = payments.first(),
            params = SentinelState.getNetworkParam()!!,
            coinLabels = emptyMap(),
            addressLabels = labels,
            ownOutputs = own,
            destinationFromPicker = fromPicker,
            reusedOutputs = reused,
            batchPaymentAddresses = payments.takeIf { it.size > 1 },
        )
    }

    private fun outputsOf(d: TxDiagram) = d.rows.filter { it.kind != TxDiagramRow.Kind.INPUT }

    @Test
    fun theDiagramShowsEveryBatchPaymentAndOnlyTheActualChangeAsChange() {
        val own = wallet.receiveAddress(1)
        val mixed = postmix.receiveAddress(2)
        val payments = listOf(P2WPKH, P2TR, own)
        val c = composer()
        composeBatch(
            c,
            listOf(pay(P2WPKH, 50_000L), pay(P2TR, 40_000L), pay(own, 30_000L)),
            listOf(wallet.funded(1_000_000L, 0)),
        )
        fun key(address: String) = ownScriptKey(scriptOf(address))
        val d = batchDiagram(
            c,
            own = mapOf(
                key(P2TR) to listOf(ownMatch("Mixed", WhirlpoolAccount.POSTMIX.number)),
                key(own) to listOf(ownMatch("Savings")),
                ownScriptKey(wallet.changeScript) to listOf(ownMatch("Change", WhirlpoolAccount.BAD_BANK.number)),
            ),
            reused = mapOf(
                key(P2WPKH) to reusedAt(P2WPKH, "First"),
                key(own) to reusedAt(own, "Savings"),
                ownScriptKey(wallet.changeScript) to reusedAt(wallet.changeAddress, "Change"),
            ),
            labels = mapOf(own to "My savings", P2TR to "Second payment"),
        )
        val rows = outputsOf(d)
        assertEquals(4, rows.size)
        for (payment in payments) {
            val row = rows.single { it.address == payment }
            assertEquals(payment, TxDiagramRow.Kind.DESTINATION, row.kind)
        }
        val change = rows.single { it.kind == TxDiagramRow.Kind.CHANGE }
        assertEquals(wallet.changeAddress, change.address)
        assertFalse(change.selfTransfer)
        assertEquals(emptyList<String>(), change.collections)

        val ownRow = rows.single { it.address == own }
        assertTrue(ownRow.selfTransfer)
        assertEquals(listOf("Savings"), ownRow.collections)
        assertEquals("My savings", ownRow.label)
        assertEquals(30_000L, ownRow.sats)
        val taproot = rows.single { it.address == P2TR }
        assertTrue(taproot.taproot)
        assertTrue(taproot.selfTransfer)
        assertEquals(listOf("Mixed"), taproot.collections)
        assertEquals("Second payment", taproot.label)
        assertFalse(rows.single { it.address == P2WPKH }.selfTransfer)
        assertEquals(
            listOf(WhirlpoolAdvisory(WhirlpoolAccount.POSTMIX, listOf("Mixed"))),
            d.whirlpoolAdvisories,
        )
        assertEquals(
            rows.mapNotNull { it.address }.filter { it == P2WPKH || it == own },
            d.reusedAddresses.map { it.address },
        )
        assertEquals(120_000L, d.paymentSats)
        assertFalse(d.spendsEntirely)

        // Several Whirlpool payments keep one advisory per account, and
        // picking the first destination does not hide another payment's.
        val c2 = composer()
        composeBatch(
            c2,
            listOf(pay(P2WPKH, 50_000L), pay(P2TR, 40_000L), pay(mixed, 30_000L)),
            listOf(wallet.funded(1_000_000L, 0)),
        )
        val own2 = mapOf(
            key(P2WPKH) to listOf(ownMatch("A", WhirlpoolAccount.POSTMIX.number)),
            key(P2TR) to listOf(ownMatch("B", WhirlpoolAccount.POSTMIX.number)),
            key(mixed) to listOf(ownMatch("C", WhirlpoolAccount.PREMIX.number)),
        )
        assertEquals(
            setOf(
                WhirlpoolAdvisory(WhirlpoolAccount.POSTMIX, listOf("A", "B")),
                WhirlpoolAdvisory(WhirlpoolAccount.PREMIX, listOf("C")),
            ),
            batchDiagram(c2, own = own2).whirlpoolAdvisories
                .map { it.copy(collections = it.collections.sorted()) }.toSet(),
        )
        assertEquals(
            setOf(
                WhirlpoolAdvisory(WhirlpoolAccount.POSTMIX, listOf("B")),
                WhirlpoolAdvisory(WhirlpoolAccount.PREMIX, listOf("C")),
            ),
            batchDiagram(c2, own = own2, fromPicker = true).whirlpoolAdvisories.toSet(),
        )
    }

    @Test
    fun aTwoPaymentBatchWithoutChangeSpendsEntirelyInTheDiagram() {
        val c = composer()
        composeBatch(
            c,
            listOf(pay(P2WPKH, 50_000L), payRest(P2TR)),
            listOf(wallet.funded(300_000L, 0)),
            explicit = true,
        )
        val d = batchDiagram(c)
        assertEquals(
            listOf(TxDiagramRow.Kind.DESTINATION, TxDiagramRow.Kind.DESTINATION),
            outputsOf(d).map { it.kind },
        )
        assertTrue(d.spendsEntirely)
        assertEquals(300_000L - c.getComposedFeeSats()!!, d.paymentSats)
    }

    private fun syntheticDiagram(
        outputs: List<TxDiagramOutput>,
        batch: List<String>?,
        destination: String = P2WPKH,
    ) = diagramFor(
        inputs = listOf(TxDiagramInput("inputs", outputs.sumOf { it.sats } + 200L)),
        outputs = outputs,
        destinationAddress = destination,
        params = SentinelState.getNetworkParam()!!,
        coinLabels = emptyMap(),
        addressLabels = emptyMap(),
        batchPaymentAddresses = batch,
    )

    @Test
    fun eachBatchPaymentMatchesAtMostOneOutput() {
        val first = TxDiagramOutput(scriptOf(P2WPKH), 10_000L)
        val second = TxDiagramOutput(scriptOf(P2TR), 20_000L)
        val repeated = TxDiagramOutput(scriptOf(P2TR), 30_000L)
        val batch = listOf(P2WPKH, P2TR)

        val shuffled = syntheticDiagram(listOf(second, first), batch)
        assertTrue(outputsOf(shuffled).all { it.kind == TxDiagramRow.Kind.DESTINATION })
        assertTrue(shuffled.spendsEntirely)

        val duplicate = syntheticDiagram(listOf(second, first, repeated), batch)
        assertEquals(
            listOf(
                TxDiagramRow.Kind.DESTINATION,
                TxDiagramRow.Kind.DESTINATION,
                TxDiagramRow.Kind.CHANGE,
            ),
            outputsOf(duplicate).map { it.kind },
        )
        assertEquals(30_000L, duplicate.paymentSats)
        assertFalse(duplicate.spendsEntirely)

        // No change row, but one listed payment is missing.
        val missing = syntheticDiagram(listOf(first), batch)
        assertEquals(listOf(TxDiagramRow.Kind.DESTINATION), outputsOf(missing).map { it.kind })
        assertEquals(10_000L, missing.paymentSats)
        assertFalse(missing.spendsEntirely)
        assertFalse(syntheticDiagram(emptyList(), batch).spendsEntirely)
    }

    @Test
    fun aSinglePaymentDiagramKeepsItsClassification() {
        val first = TxDiagramOutput(scriptOf(P2WPKH), 10_000L)
        val repeated = TxDiagramOutput(scriptOf(P2WPKH), 20_000L)
        val change = TxDiagramOutput(wallet.changeScript, 30_000L)
        for (batch in listOf(null, emptyList(), listOf(P2TR))) {
            val only = syntheticDiagram(listOf(first), batch)
            assertEquals(listOf(TxDiagramRow.Kind.DESTINATION), outputsOf(only).map { it.kind })
            assertEquals(P2WPKH, outputsOf(only).single().address)
            assertTrue(only.spendsEntirely)
            assertFalse(only.isBatch)

            val more = syntheticDiagram(listOf(first, repeated, change), batch)
            assertEquals(
                listOf(
                    TxDiagramRow.Kind.DESTINATION,
                    TxDiagramRow.Kind.CHANGE,
                    TxDiagramRow.Kind.CHANGE,
                ),
                outputsOf(more).map { it.kind },
            )
            assertEquals(10_000L, more.paymentSats)
            assertFalse(more.spendsEntirely)
        }
    }

    @Test
    fun aNewComposeThatFailsClearsThePreviousPsbtAndPayments() {
        data class Failure(
            val name: String,
            val payments: List<TransactionComposer.Payment>,
            val coin: Long = 1_000_000L,
            val from: Wallet? = null,
            val clearAccount: Boolean = false,
        )
        val failures = listOf(
            Failure("empty list", emptyList()),
            Failure("dust", listOf(pay(P2WPKH, 300L))),
            Failure("insufficient funds", listOf(pay(P2WPKH, 50_000L), pay(P2TR, 40_000L)), coin = 60_000L),
            Failure("too many outputs", (1..11).map { pay(wallet.receiveAddress(it + 10), 10_000L) }),
            Failure(
                "postmix legacy",
                listOf(pay(P2WPKH, 10_000L), pay(P2PKH, 20_000L)),
                from = postmix,
            ),
            Failure("no account", listOf(pay(P2WPKH, 10_000L)), clearAccount = true),
        )
        for (failure in failures) {
            val from = failure.from ?: wallet
            val c = composer(from)
            composeBatch(
                c,
                listOf(pay(P2WPKH, 50_000L), pay(P2TR, 40_000L)),
                listOf(from.funded(1_000_000L, 0)),
            )
            assertTrue(failure.name, c.getPSBT() != null)
            assertTrue(failure.name, c.getComposedPayments() != null)
            if (failure.clearAccount) c.setPubKey(emptyList())
            val failed = runBlocking {
                withTimeout(20_000) {
                    try {
                        !c.composePayments(
                            ArrayList(listOf(from.funded(failure.coin, 1).utxo)),
                            failure.payments,
                            1000L,
                        )
                    } catch (e: TransactionComposer.ComposeException) {
                        true
                    } catch (e: TransactionComposer.InsufficientSelectionException) {
                        true
                    }
                }
            }
            assertTrue(failure.name + " should fail", failed)
            assertEquals(failure.name + ": stale PSBT", null, c.getPSBT())
            assertEquals(failure.name + ": stale payments", null, c.getComposedPayments())

            // A later successful compose publishes a new result again.
            c.setPubKey(listOf(from.pub))
            composeBatch(c, listOf(pay(P2WPKH, 20_000L)), listOf(from.funded(500_000L, 2)))
            assertTrue(failure.name, c.getPSBT() != null)
            assertEquals(listOf(P2WPKH), c.getComposedPayments()!!.map { it.address })
        }
    }

    @Test
    fun composedPaymentsAreVisibleAcrossThreads() {
        val field = TransactionComposer::class.java.getDeclaredField("composedPayments")
        assertTrue(
            "composedPayments is written on IO and read on Main",
            java.lang.reflect.Modifier.isVolatile(field.modifiers),
        )
    }

    // ---- helpers ----

    private fun scriptOf(address: String): ByteArray = TransactionComposer.outputScriptFor(address)

    private fun hex(b: ByteArray): String = Hex.toHexString(b)

    private fun composer(from: Wallet = wallet): TransactionComposer =
        TransactionComposer().also { it.setPubKey(listOf(from.pub)) }

    private fun signNative(unsigned: Transaction, fundingHex: String, key: ECKey): Transaction {
        val params = unsigned.params
        val signed = Transaction(params, unsigned.bitcoinSerialize())
        val funding = Transaction(params, Hex.decode(fundingHex))
        signed.getInput(0).connect(funding.getOutput(0))
        BIP_FORMAT.SEGWIT_NATIVE.sign(signed, 0, key)
        return signed
    }

    private fun valueTo(done: Composed, address: String): Long =
        done.tx.outputs.single { it.scriptBytes.contentEquals(scriptOf(address)) }.value.value

    private class Composed(val tx: Transaction, val fee: Long, val outputMaps: List<List<Kv>>)

    private fun composeBatch(
        composer: TransactionComposer,
        payments: List<TransactionComposer.Payment>,
        pool: List<FundedUtxo>,
        explicit: Boolean = false,
    ): Composed = runBlocking {
        withTimeout(20_000) {
            val fee = async { composer.getMinerFee().receive() }
            assertTrue(
                composer.composePayments(
                    inputUtxos = ArrayList(pool.map { it.utxo }),
                    payments = payments,
                    inputFee = 1000L,
                    explicitSelection = explicit
                )
            )
            assertEquals(composer.getComposedFeeSats(), fee.await())
            val decoded = decode(composer.getPSBT()?.toBytes() ?: error("composer returned no PSBT"))
            Composed(decoded.tx, composer.getComposedFeeSats()!!, decoded.outputMaps)
        }
    }

    /** The list model, reduced like [legacy]. */
    private fun batch(
        payments: List<TransactionComposer.Payment>,
        pool: List<FundedUtxo>,
        explicit: Boolean = false,
        from: Wallet = wallet,
    ): String = outcome(from) { composer ->
        composer.composePayments(
            inputUtxos = ArrayList(pool.map { it.utxo }),
            payments = payments,
            inputFee = 1000L,
            explicitSelection = explicit
        )
    }

    /** The legacy single-payment entry point, as the Send screen calls it. */
    private fun legacy(
        destination: String,
        amountSats: Long,
        pool: List<FundedUtxo>,
        explicit: Boolean = false,
        spendAll: Boolean = false,
        from: Wallet = wallet,
    ): String = outcome(from) { composer ->
        composer.compose(
            inputUtxos = ArrayList(pool.map { it.utxo }),
            inputAddress = destination,
            inputFee = 1000L,
            inputAmountSats = amountSats,
            explicitSelection = explicit,
            spendAll = spendAll
        )
    }

    /** Runs one compose and reduces it to a comparable string, or the refusal. */
    private fun outcome(from: Wallet = wallet, block: suspend (TransactionComposer) -> Boolean): String {
        val composer = TransactionComposer()
        composer.setPubKey(listOf(from.pub))
        return runBlocking {
            withTimeout(20_000) {
                val fee = async { composer.getMinerFee().receive() }
                val ok = try {
                    block(composer)
                } catch (e: TransactionComposer.ComposeException) {
                    fee.cancel()
                    return@withTimeout "refused ${e.javaClass.simpleName}: ${e.message}"
                } catch (e: TransactionComposer.InsufficientSelectionException) {
                    fee.cancel()
                    return@withTimeout "refused ${e.javaClass.simpleName}: ${e.message}"
                }
                if (!ok) {
                    fee.cancel()
                    return@withTimeout "false"
                }
                val announced = fee.await()
                fingerprint(composer, announced)
            }
        }
    }

    private fun fingerprint(composer: TransactionComposer, announcedFee: Long): String {
        val decoded = decode(composer.getPSBT()?.toBytes() ?: error("composer returned no PSBT"))
        val tx = decoded.tx
        val inputs = tx.inputs.joinToString(",") { "${it.outpoint.hash}:${it.outpoint.index}" }
        val outputs = tx.outputs.mapIndexed { i, out ->
            val maps = decoded.outputMaps[i].joinToString("+") {
                "${it.keyType}/${hex(it.keyData)}/${hex(it.value)}"
            }
            "${hex(out.scriptBytes)}=${out.value.value}[$maps]"
        }.sorted().joinToString(",")
        fun kvs(m: List<Kv>) = m.joinToString("+") { "${it.keyType}/${hex(it.keyData)}/${hex(it.value)}" }
        val global = kvs(decoded.global.filter { it.keyType != PSBT.PSBT_GLOBAL_UNSIGNED_TX.toInt() and 0xff })
        val inputMaps = "v${tx.version} lt${tx.lockTime} seq" +
            tx.inputs.joinToString("/") { it.sequenceNumber.toString() } +
            " global=[$global] inmaps=" + decoded.inputMaps.joinToString(",") { "[${kvs(it)}]" }
        return "in=$inputs out=$outputs fee=${composer.getComposedFeeSats()} " +
            "announced=$announcedFee amount=${composer.getComposedAmountSats()} $inputMaps"
    }

    private fun decode(psbt: ByteArray): DecodedPsbt {
        assertTrue("psbt shorter than a header", psbt.size > 5)
        assertArrayEquals(
            "psbt magic",
            byteArrayOf(0x70, 0x73, 0x62, 0x74),
            psbt.copyOfRange(0, 4)
        )
        val cursor = Cursor(psbt)
        cursor.i = 4
        assertEquals(0xff, cursor.u8())
        val global = cursor.readMap()
        val rawTx = global.first { it.keyType == PSBT.PSBT_GLOBAL_UNSIGNED_TX.toInt() and 0xff }.value
        val tx = Transaction(SentinelState.getNetworkParam(), rawTx)
        val inputMaps = List(tx.inputs.size) { cursor.readMap() }
        val outputMaps = List(tx.outputs.size) { cursor.readMap() }
        assertEquals(
            "PSBT output-map count does not match transaction outputs " +
                "(${psbt.size - cursor.i} trailing bytes)",
            psbt.size,
            cursor.i
        )
        return DecodedPsbt(tx, outputMaps, global, inputMaps)
    }

    private class Wallet(
        val params: NetworkParameters,
        val account: Int = 0,
        val purpose: Int = 84,
        val coin: Int = 0,
    ) {
        val zpub: String
        val changePubKey: ByteArray
        val changeScript: ByteArray
        val externalAddress: String
        val changeAddress: String
        val pub: PubKeyModel
        val masterFingerprint: String
        val addressType: AddressTypes = when (purpose) {
            44 -> AddressTypes.BIP44
            49 -> AddressTypes.BIP49
            else -> AddressTypes.BIP84
        }

        init {
            val seed = ByteArray(32) { (it + 1).toByte() }
            val master = HDKeyDerivation.createMasterPrivateKey(seed)
            masterFingerprint = Hex.toHexString(master.identifier.copyOfRange(0, 4))
            val accountKey = HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(
                    HDKeyDerivation.deriveChildKey(master, ChildNumber(purpose, true)),
                    ChildNumber(coin, true)
                ),
                ChildNumber(account, true)
            )
            val magic = when {
                coin == 1 && purpose == 44 -> XPUB.MAGIC_TPUB
                coin == 1 && purpose == 49 -> XPUB.MAGIC_UPUB
                coin == 1 -> XPUB.MAGIC_VPUB
                purpose == 44 -> XPUB.MAGIC_XPUB
                purpose == 49 -> XPUB.MAGIC_YPUB
                else -> XPUB.MAGIC_ZPUB
            }
            zpub = XPUB.makeXPUB(
                magic,
                accountKey.depth.toByte(),
                accountKey.parentFingerprint,
                accountKey.childNumber.i(),
                accountKey.chainCode,
                accountKey.pubKey
            )
            val hd = HD_Account(params, zpub, "", 0)
            val changeKey = hd.getChain(1).getAddressAt(CHANGE_INDEX).ecKey
            changePubKey = changeKey.pubKey
            val encoded = encodeKey(changeKey)
            this.changeAddress = encoded.first
            changeScript = encoded.second
            externalAddress = SegwitAddress(
                ECKey.fromPrivate(ByteArray(32) { 0x42 }).pubKey,
                params
            ).bech32AsString
            pub = PubKeyModel(
                pubKey = zpub,
                label = if (this.account == 2147483646) "Postmix" else "Deposit",
                type = addressType,
                change_index = CHANGE_INDEX,
                fingerPrint = FINGERPRINT
            )
        }

        fun encodeKey(key: ECKey): Pair<String, ByteArray> = when (addressType) {
            AddressTypes.BIP44 -> {
                val addr = key.toAddress(params).toString()
                addr to ScriptBuilder.createOutputScript(Address.fromBase58(params, addr)).program
            }
            AddressTypes.BIP49 -> {
                val addr = P2SH_P2WPKH(key.pubKey, params).addressAsString
                addr to ScriptBuilder.createOutputScript(Address.fromBase58(params, addr)).program
            }
            else -> {
                val addr = SegwitAddress(key.pubKey, params).bech32AsString
                addr to Bech32UtilGeneric.getInstance().computeScriptPubKey(addr, params)
            }
        }

        fun privateKey(index: Int): ECKey {
            val seed = ByteArray(32) { (it + 1).toByte() }
            val master = HDKeyDerivation.createMasterPrivateKey(seed)
            val accountKey = HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(
                    HDKeyDerivation.deriveChildKey(master, ChildNumber(purpose, true)),
                    ChildNumber(coin, true)
                ),
                ChildNumber(account, true)
            )
            return HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(accountKey, ChildNumber(0, false)),
                ChildNumber(index, false)
            )
        }

        fun receiveAddress(index: Int): String {
            val hd = HD_Account(params, zpub, "", 0)
            val key = hd.getChain(0).getAddressAt(index).ecKey
            return encodeKey(key).first
        }

        fun funded(value: Long, index: Int): FundedUtxo {
            val hd = HD_Account(params, zpub, "", 0)
            val key = hd.getChain(0).getAddressAt(index).ecKey
            val (address, script) = encodeKey(key)
            // #469: compose() verifies every input against the prev tx it fetches,
            // so the fixture txid is the real id of a real funding tx paying this
            // exact output; the fake Dojo below serves that hex by txid.
            val funding = Transaction(params)
            // No inputs + one output serializes 0x00 0x01 at bytes 4-5, which a
            // segwit parser reads as BIP144 marker+flag and mis-parses (CI run
            // 42434828377). One dummy OP_TRUE input pins unambiguous legacy shape.
            funding.addInput(TransactionInput(params, funding, byteArrayOf(0x51)))
            funding.addOutput(TransactionOutput(params, funding, Coin.valueOf(value), script))
            val hex = Hex.toHexString(funding.bitcoinSerialize())
            val txid = funding.hash.toString()
            served[txid] = hex
            return FundedUtxo(
                Utxo(
                    idx = txid,
                    addr = address,
                    confirmations = 1,
                    script = Hex.toHexString(script),
                    txHash = txid,
                    txOutputN = 0,
                    value = value,
                    path = "m/0/$index",
                    pubKey = zpub
                ),
                hex
            )
        }
    }

    /** #469: the Utxo plus the funding-tx hex the fake Dojo serves. */
    private class FundedUtxo(val utxo: Utxo, val hex: String)

    private class DecodedPsbt(
        val tx: Transaction,
        val outputMaps: List<List<Kv>>,
        val global: List<Kv>,
        val inputMaps: List<List<Kv>>,
    )

    private class Kv(val keyType: Int, val keyData: ByteArray, val value: ByteArray)

    private class Cursor(val bytes: ByteArray) {
        var i: Int = 0

        fun u8(): Int {
            if (i >= bytes.size) error("truncated PSBT at $i")
            return bytes[i++].toInt() and 0xff
        }

        fun readCompact(): Int {
            val first = u8()
            return when (first) {
                0xfd -> u8() or (u8() shl 8)
                0xfe -> u8() or (u8() shl 8) or (u8() shl 16) or (u8() shl 24)
                0xff -> error("compact size too large")
                else -> first
            }
        }

        fun readBytes(n: Int): ByteArray {
            if (n < 0 || i + n > bytes.size) error("truncated PSBT reading $n at $i")
            val out = bytes.copyOfRange(i, i + n)
            i += n
            return out
        }

        fun readMap(): List<Kv> {
            val entries = mutableListOf<Kv>()
            while (true) {
                val keyLen = readCompact()
                if (keyLen == 0) break
                val key = readBytes(keyLen)
                val value = readBytes(readCompact())
                entries.add(
                    Kv(
                        keyType = key[0].toInt() and 0xff,
                        keyData = if (key.size > 1) key.copyOfRange(1, key.size) else ByteArray(0),
                        value = value
                    )
                )
            }
            return entries
        }
    }


    // ---- #722: opt-in small-change folding and balance-guard enforcement ----

    private suspend fun composeDraining(
        composer: TransactionComposer,
        utxos: ArrayList<Utxo>,
        payments: List<TransactionComposer.Payment>,
        inputFee: Long,
        explicitSelection: Boolean = true,
        acceptedFoldedFeeSats: Long? = null,
    ): Boolean = kotlinx.coroutines.coroutineScope {
        val drain = async { composer.getMinerFee().receive() }
        try {
            val ok = composer.composePayments(
                inputUtxos = utxos,
                payments = payments,
                inputFee = inputFee,
                explicitSelection = explicitSelection,
                acceptedFoldedFeeSats = acceptedFoldedFeeSats,
            )
            drain.await()
            ok
        } catch (t: Throwable) {
            drain.cancel()
            throw t
        }
    }

    @Test
    fun smallChangeFoldRequiresExplicitExactAcceptanceAndResetsOnMismatch() = runBlocking {
        // 1 P2WPKH coin of 100,000 sats, 2 P2WPKH payments (49,000 + 50,028 = 99,028).
        // At 1 sat/vB (1000 per KB), 1-in 3-out fee is 172 sats -> change = 800 sats (< 1,000).
        val coin = wallet.funded(100_000L, 0)
        val payments = listOf(
            TransactionComposer.Payment(P2WPKH, 49_000L),
            TransactionComposer.Payment("bc1q9vza2e8x573nczrlzms0wvx3gsqjx7vavgkx0l", 50_028L),
        )
        val composer = TransactionComposer().also { it.setPubKey(listOf(wallet.pub)) }

        // Without acceptance: creates a normal 800-sat change output.
        assertTrue(composeDraining(composer, arrayListOf(coin.utxo), payments, 1000L))
        assertEquals(800L, composer.getComposedChangeSats())
        assertEquals(null, composer.getComposedFoldedSmallChangeSats())
        val txWithChange = PSBT.fromBytes(composer.getPSBT()!!.toBytes(), SentinelState.getNetworkParam()!!).transaction
        assertEquals(3, txWithChange.outputs.size)

        // With explicit acceptance for the exact folded fee (100,000 - 99,028 = 972):
        // drops change output and guardValueBalance accepts exact excess.
        val exactFoldedFee = 100_000L - 99_028L
        assertTrue(
            composeDraining(
                composer,
                arrayListOf(coin.utxo),
                payments,
                1000L,
                acceptedFoldedFeeSats = exactFoldedFee,
            )
        )
        assertEquals(0L, composer.getComposedChangeSats())
        assertEquals(exactFoldedFee, composer.getComposedFeeSats())
        assertEquals(800L, composer.getComposedFoldedSmallChangeSats())
        val txFolded = PSBT.fromBytes(composer.getPSBT()!!.toBytes(), SentinelState.getNetworkParam()!!).transaction
        assertEquals(2, txFolded.outputs.size)

        // Mismatched accepted fee (simulating edit without resetting) is refused by guard!
        var threwMismatch = false
        try {
            composeDraining(
                composer,
                arrayListOf(coin.utxo),
                payments,
                1000L,
                acceptedFoldedFeeSats = exactFoldedFee - 1L,
            )
        } catch (e: TransactionComposer.ValueBalanceException) {
            threwMismatch = true
        }
        assertTrue("Mismatched accepted folded fee must be refused", threwMismatch)
        assertEquals(null, composer.getPSBT())
    }

    @Test
    fun subDustChangeRefusesWithoutAcceptanceAndSucceedsWhenFolded() = runBlocking {
        // 1 P2WPKH coin of 100,000 sats, 1 P2WPKH payment leaving 300 sats change (< 546 dust).
        // At 1 sat/vB, 1-in 2-out fee is 141 sats -> payment = 100,000 - 141 - 300 = 99,559.
        val coin = wallet.funded(100_000L, 0)
        val payments = listOf(TransactionComposer.Payment(P2WPKH, 99_559L))
        val composer = TransactionComposer().also { it.setPubKey(listOf(wallet.pub)) }

        var threwDust = false
        try {
            composeDraining(composer, arrayListOf(coin.utxo), payments, 1000L)
        } catch (e: TransactionComposer.ComposeException) {
            threwDust = e.message?.contains("dust", ignoreCase = true) == true
        }
        assertTrue("Sub-546 change must be refused when not folded", threwDust)
        val candidate = composer.getLastDustChangeCandidate()
        assertTrue("DustChangeCandidate should be recorded", candidate != null && candidate.changeSats == 300L)

        // Explicitly folding that exact dust amount succeeds with no change output!
        assertTrue(
            composeDraining(
                composer,
                arrayListOf(coin.utxo),
                payments,
                1000L,
                acceptedFoldedFeeSats = candidate!!.foldedFeeSats,
            )
        )
        assertEquals(0L, composer.getComposedChangeSats())
        assertEquals(candidate.foldedFeeSats, composer.getComposedFeeSats())
        val txFolded = PSBT.fromBytes(composer.getPSBT()!!.toBytes(), SentinelState.getNetworkParam()!!).transaction
        assertEquals(1, txFolded.outputs.size)
    }

    @Test
    fun smallChangeFoldRespectsThousandSatPerVbCeiling() = runBlocking {
        // At 999 sat/vB, folding 800 sats pushes the no-change tx over 1,000 sat/vB ceiling -> refused!
        val suggested = SuggestedFee()
        suggested.defaultPerKB = BigInteger.valueOf(999_000L)
        FeeUtil.getInstance().suggestedFee = suggested

        val coin = wallet.funded(300_000L, 0)
        val payments = listOf(TransactionComposer.Payment(P2WPKH, 158_341L))
        val composer = TransactionComposer().also { it.setPubKey(listOf(wallet.pub)) }
        val foldedFee = 300_000L - 158_341L

        var threwFeeLimit = false
        try {
            composeDraining(
                composer,
                arrayListOf(coin.utxo),
                payments,
                999_000L,
                acceptedFoldedFeeSats = foldedFee,
            )
        } catch (e: TransactionComposer.FeeLimitException) {
            threwFeeLimit = true
        }
        assertTrue("Small-change fold exceeding 1,000 sat/vB must throw FeeLimitException", threwFeeLimit)
        assertEquals(null, composer.getPSBT())
    }

    companion object {
        private const val CHANGE_INDEX = 4
        private const val FINGERPRINT = "a1b2c3d4"
        private const val CHANGE_PATH = "m/84'/0'/0'/1/4"

        // BIP173 / BIP350 test vectors, one per output type (mainnet).
        private const val P2WPKH = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
        private const val TESTNET_P2WPKH = "tb1qw508d6qejxtdg4y5r3zarvary0c5xw7kxpjzsx"
        private const val P2WSH = "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3"
        private const val P2TR = "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0"
        private const val P2SH = "3J98t1WpEZ73CNmQviecrnyiWrnqRhWNLy"
        private const val P2PKH = "1BvBMSEYstWetqTFn5Au4m4GFg7xJaNVN2"
        private const val P2WPKH_SCRIPT_LEN = 22

        @Volatile
        private var startedKoin = false

        // Companion networkParams is a static field on SentinelState.
        // Writing PrefsUtil.testnet is not reliable here: setUp starts a
        // new Koin graph each test, and SentinelState caches the first
        // PrefsUtil inject, so a pref write may not change getNetworkParam().
        private fun setNetworkParamsForTest(testnet: Boolean) {
            val field = SentinelState::class.java.getDeclaredField("networkParams")
            field.isAccessible = true
            field.set(null, if (testnet) TestNet3Params.get() else MainNetParams.get())
        }

        private lateinit var server: MockWebServer

        private val served = HashMap<String, String>()

        private var oneShot: MockResponse? = null

        private fun serverUrl(): String = server.url("/").toString()

        private fun installDispatcher() {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    oneShot?.let {
                        oneShot = null
                        return it
                    }
                    val txid = request.path!!.substringAfter("/tx/").removeSuffix("/hex")
                    val hex = served[txid]
                        ?: return MockResponse().setResponseCode(404)
                            .setBody("""{"status":"error"}""")
                    return MockResponse()
                        .setBody("""{"status":"ok","data":"$hex"}""")
                }
            }
        }


        private fun ensureRuntime(baseUrl: String) {
            // #469 CI (run 42426252881): another Robolectric class can leave a
            // Koin graph running in this fork without an ApiService bean; the old
            // start-only-when-null guard silently skipped registration and every
            // compose test failed closed on NoBeanDefFound. Stop whatever graph is
            // running, then always start ours.
            GlobalContext.getOrNull()?.let { stopKoin() }
            val app = ApplicationProvider.getApplicationContext<Application>()
            val prefs = PrefsUtil(app)
            prefs.testnet = false
            prefs.apiEndPoint = baseUrl
            startKoin {
                androidContext(app)
                modules(
                    module {
                        single { prefs }
                        single { CollectionRepository() }
                        // #469: compose() fetches the prev tx for every input;
                        // this single serves it from the class-level fake Dojo.
                        single { ApiService() }
                        // #469 CI (run 42429551157): getAPIUrl() opens with
                        // SentinelState.isTorRequired(), whose DojoUtility
                        // lazy resolves on first use; the fixture module
                        // never had one, so every prev-tx fetch died as
                        // NoBeanDefFound. An empty Dojo store keeps
                        // isDojoEnabled() false, so requests stay on the
                        // plain apiEndPoint (the fake Dojo) with Tor off.
                        single { SentinelCollectionStore() }
                        single { DojoUtility() }
                    }
                )
            }
            startedKoin = true
            setNetworkParamsForTest(false)
            check(!SentinelState.isTestNet()) { "PSBT fixture is a mainnet zpub" }
            // Drain the main-thread work SentinelState posts on first use.
            shadowOf(Looper.getMainLooper()).idle()
        }

        @JvmStatic
        @BeforeClass
        fun setUpClass() {
            server = MockWebServer()
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            installDispatcher()
        }

        @JvmStatic
        @AfterClass
        fun tearDownClass() {
            if (startedKoin) {
                stopKoin()
                startedKoin = false
            }
            server.shutdown()
            served.clear()
            oneShot = null
        }
    }
}

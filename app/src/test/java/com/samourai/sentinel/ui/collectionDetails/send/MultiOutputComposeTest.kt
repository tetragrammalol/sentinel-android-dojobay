package com.samourai.sentinel.ui.collectionDetails.send

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.send.FeeUtil
import com.samourai.sentinel.send.SuggestedFee
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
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
import org.bitcoinj.core.Transaction
import org.bitcoinj.core.TransactionInput
import org.bitcoinj.core.TransactionOutput
import org.bitcoinj.crypto.ChildNumber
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
 * in sats is the estimated size in vB (one P2WPKH input is 85 + 1, plus 10
 * of overhead).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MultiOutputComposeTest {

    private lateinit var wallet: Wallet

    @Before
    fun setUp() {
        ensureRuntime(serverUrl())
        val suggested = SuggestedFee()
        suggested.defaultPerKB = BigInteger.valueOf(1000L)
        FeeUtil.getInstance().suggestedFee = suggested
        wallet = Wallet(SentinelState.getNetworkParam()!!)
    }

    // ---- single payment: unchanged from master ----

    private fun interface Entry {
        fun run(
            destination: String,
            amountSats: Long,
            pool: List<FundedUtxo>,
            explicit: Boolean,
            spendAll: Boolean,
        ): String
    }

    private val legacyEntry = Entry { d, a, p, e, s -> legacy(d, a, p, e, s) }

    private val listEntry = Entry { d, a, p, e, s ->
        batch(listOf(TransactionComposer.Payment(d, a, s)), p, e)
    }

    private fun singleScenarios(entry: Entry): List<Pair<String, () -> String>> {
        fun go(d: String, a: Long, p: List<FundedUtxo>, e: Boolean = false, s: Boolean = false) =
            entry.run(d, a, p, e, s)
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
            "change would be dust" to { go(P2WPKH, 1_000_000L - 158L - 100L, listOf(wallet.funded(1_000_000L, 0))) },
            "change is the destination" to { go(wallet.changeAddress, 50_000L, listOf(wallet.funded(1_000_000L, 0))) },
            "pinned coins short of the fee" to {
                go(P2WPKH, 40_000L, listOf(wallet.funded(40_100L, 0)), e = true)
            },
            "a dust payment" to { go(P2WPKH, 300L, listOf(wallet.funded(1_000_000L, 0))) },
            "more than the coins hold" to { go(P2WPKH, 2_000_000L, listOf(wallet.funded(1_000_000L, 0))) },
            "amount after fee is dust" to { go(P2WPKH, 0L, listOf(wallet.funded(600L, 0)), s = true) },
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
        assertTrue(golden.getValue("spend all of two coins").contains("fee=225"))
        assertEquals(12, golden.values.count { it.startsWith("in=") })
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
        // 96 + 31 + 43 + 32 + 31 change
        assertEquals(233L, done.fee)
        assertEquals(4, done.tx.outputs.size)
        assertEquals(50_000L, valueTo(done, P2WPKH))
        assertEquals(60_000L, valueTo(done, P2TR))
        assertEquals(70_000L, valueTo(done, P2SH))
        val change = done.tx.outputs.single { it.scriptBytes.contentEquals(wallet.changeScript) }
        assertEquals(1_000_000L - 180_000L - 233L, change.value.value)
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
        // 96 + 34 + 43 + 31 + 31 change
        assertEquals(235L, done.fee)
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
    fun aSpendAllPaymentTakesTheRestOfABatch() {
        val composer = composer()
        val done = composeBatch(
            composer,
            listOf(pay(P2TR, 100_000L), payRest(P2WPKH)),
            listOf(wallet.funded(300_000L, 0), wallet.funded(200_000L, 1))
        )
        // two inputs 2 * 86 + 10, then 43 + 31, no change
        assertEquals(256L, done.fee)
        assertEquals(2, done.tx.inputs.size)
        assertEquals(2, done.tx.outputs.size)
        assertEquals(100_000L, valueTo(done, P2TR))
        assertEquals(500_000L - 100_000L - 256L, valueTo(done, P2WPKH))
        assertTrue(done.tx.outputs.none { it.scriptBytes.contentEquals(wallet.changeScript) })
        assertTrue(done.outputMaps.all { m -> m.none { it.keyType == PSBT.PSBT_OUT_BIP32_DERIVATION.toInt() } })
        assertEquals(500_000L - 256L, composer.getComposedAmountSats())
        assertEquals(
            listOf(pay(P2TR, 100_000L), payRest(P2WPKH).copy(amountSats = 399_744L)),
            composer.getComposedPayments()
        )
    }

    @Test
    fun aSpendAllWhoseRestIsDustIsRefused() {
        val pool = listOf(wallet.funded(100_000L, 0))
        // 96 + 43 + 31 = 170; the rest is 100_000 - 99_500 - 170 = 330
        assertEquals(
            "refused ComposeException: Amount after fee is dust",
            batch(listOf(pay(P2TR, 99_500L), payRest(P2WPKH)), pool)
        )
        // and a fixed total above the coins leaves a negative rest
        assertEquals(
            "refused ComposeException: Amount after fee is dust",
            batch(listOf(pay(P2TR, 200_000L), payRest(P2WPKH)), pool)
        )
    }

    @Test
    fun theSameDestinationTwiceIsRefused() {
        val pool = listOf(wallet.funded(1_000_000L, 0))
        val refused = "refused DuplicateDestinationException: Two payments go to the same destination"
        assertEquals(refused, batch(listOf(pay(P2WPKH, 50_000L), pay(P2WPKH, 60_000L)), pool))
        // the same script in another casing is the same destination
        assertEquals(refused, batch(listOf(pay(P2TR, 50_000L), pay(P2TR.uppercase(), 60_000L)), pool))
        // a spend-all to a destination already paid
        assertEquals(refused, batch(listOf(pay(P2SH, 50_000L), payRest(P2SH)), pool))
    }

    @Test
    fun changeEqualToAnyDestinationIsRefused() {
        val pool = listOf(wallet.funded(1_000_000L, 0))
        val refused = "refused ChangeIsDestinationException: Change address is the destination"
        assertEquals(refused, batch(listOf(pay(P2WPKH, 50_000L), pay(wallet.changeAddress, 60_000L)), pool))
        assertEquals(refused, batch(listOf(pay(wallet.changeAddress.uppercase(), 50_000L), pay(P2TR, 60_000L)), pool))
        assertEquals(refused, batch(listOf(pay(P2TR, 60_000L), payRest(wallet.changeAddress)), pool))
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
        // 96 + 31 + 43 + 31 = 201
        assertEquals(
            "refused InsufficientSelectionException: Selected coins (100000 sats) do not cover amount + fee (100201 sats)",
            batch(listOf(pay(P2WPKH, 40_000L), pay(P2TR, 60_000L)), listOf(wallet.funded(100_000L, 0)), explicit = true)
        )
    }

    @Test
    fun leftoverChangeThatIsDustStillSaysSo() {
        // Pre-fee change is above dust, so this is not "Change is dust 1".
        // After the 158 vB fee the leftover is 542, under the 546 dust
        // limit: that is still "Change is dust 2".
        val amount = 1_000_000L - 700L
        assertEquals(
            "refused ComposeException: Change is dust 2",
            legacy(P2WPKH, amount, listOf(wallet.funded(1_000_000L, 0)))
        )
        // a batch whose leftover after a larger fee is also dust
        // 96 + 31 + 43 + 31 = 201, leftover 499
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
        // P2WPKH and P2SH each appear twice; P2TR does not join the P2WPKH
        // count, so P2SH wins on its own, even though a P2WPKH comes first.
        assertEquals("P2SH", type(P2WPKH, P2SH, P2TR, P2SH))
        // Two P2WPKH and two P2SH: the first of those types is P2WPKH.
        assertEquals("P2WPKH", type(P2WPKH, P2SH, P2WPKH, P2SH))
        // Same counts, but P2SH appears first.
        assertEquals("P2SH", type(P2SH, P2WPKH, P2SH, P2WPKH))
    }

    @Test
    fun aBatchDoesNotTakeTheFeeOutOfAFixedPayment() {
        // A single payment equal to the coin pays the fee out of itself;
        // a batch whose total equals the coin does not touch either payment.
        assertTrue(batch(listOf(pay(P2WPKH, 1_000_000L)), listOf(wallet.funded(1_000_000L, 0))).startsWith("in="))
        assertEquals(
            "refused InsufficientSelectionException: Selected coins (1000000 sats) do not cover amount + fee (1000201 sats)",
            batch(
                listOf(pay(P2WPKH, 400_000L), pay(P2TR, 600_000L)),
                listOf(wallet.funded(1_000_000L, 0)),
                explicit = true
            )
        )
    }

    @Test
    fun selectionCountsEveryOutputOfTheBatch() {
        // A coin that covers the total + dust + a two-output fee (96 + 31 +
        // 31 = 158) but not the three-output one (96 + 31 + 43 + 31 = 201)
        // must be passed over for one that does.
        val total = 50_000L + 20_000L
        val tight = wallet.funded(total + 546L + 158L, 0)
        val roomy = wallet.funded(1_000_000L, 1)
        val done = composeBatch(composer(), listOf(pay(P2WPKH, 50_000L), pay(P2TR, 20_000L)), listOf(tight, roomy))
        assertEquals(1, done.tx.inputs.size)
        assertEquals(roomy.utxo.txHash, done.tx.inputs[0].outpoint.hash.toString())
        assertEquals(201L, done.fee)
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

    // ---- helpers ----

    private fun scriptOf(address: String): ByteArray = TransactionComposer.outputScriptFor(address)

    private fun hex(b: ByteArray): String = Hex.toHexString(b)

    private fun composer(): TransactionComposer =
        TransactionComposer().also { it.setPubKey(listOf(wallet.pub)) }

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
    ): String = outcome { composer ->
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
    ): String = outcome { composer ->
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
    private fun outcome(block: suspend (TransactionComposer) -> Boolean): String {
        val composer = TransactionComposer()
        composer.setPubKey(listOf(wallet.pub))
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

    private class Wallet(val params: NetworkParameters) {
        val zpub: String
        val changePubKey: ByteArray
        val changeScript: ByteArray
        val externalAddress: String
        val changeAddress: String
        val pub: PubKeyModel

        init {
            val seed = ByteArray(32) { (it + 1).toByte() }
            val master = HDKeyDerivation.createMasterPrivateKey(seed)
            val accountKey = HDKeyDerivation.deriveChildKey(
                HDKeyDerivation.deriveChildKey(
                    HDKeyDerivation.deriveChildKey(master, ChildNumber(84, true)),
                    ChildNumber(0, true)
                ),
                ChildNumber(0, true)
            )
            zpub = XPUB.makeXPUB(
                XPUB.MAGIC_ZPUB,
                accountKey.depth.toByte(),
                accountKey.parentFingerprint,
                accountKey.childNumber.i(),
                accountKey.chainCode,
                accountKey.pubKey
            )
            val account = HD_Account(params, zpub, "", 0)
            val changeKey = account.getChain(1).getAddressAt(CHANGE_INDEX).ecKey
            changePubKey = changeKey.pubKey
            val changeAddress = SegwitAddress(changePubKey, params).bech32AsString
            this.changeAddress = changeAddress
            changeScript = Bech32UtilGeneric.getInstance().computeScriptPubKey(changeAddress, params)
            externalAddress = SegwitAddress(
                ECKey.fromPrivate(ByteArray(32) { 0x42 }).pubKey,
                params
            ).bech32AsString
            pub = PubKeyModel(
                pubKey = zpub,
                label = "Deposit",
                type = AddressTypes.BIP84,
                change_index = CHANGE_INDEX,
                fingerPrint = FINGERPRINT
            )
        }

        fun receiveAddress(index: Int): String {
            val account = HD_Account(params, zpub, "", 0)
            val key = account.getChain(0).getAddressAt(index).ecKey
            return SegwitAddress(key.pubKey, params).bech32AsString
        }

        fun funded(value: Long, index: Int): FundedUtxo {
            val account = HD_Account(params, zpub, "", 0)
            val key = account.getChain(0).getAddressAt(index).ecKey
            val address = SegwitAddress(key.pubKey, params).bech32AsString
            val script = Bech32UtilGeneric.getInstance().computeScriptPubKey(address, params)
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

    companion object {
        private const val CHANGE_INDEX = 4
        private const val FINGERPRINT = "a1b2c3d4"
        private const val CHANGE_PATH = "m/84'/0'/0'/1/4"

        // BIP173 / BIP350 test vectors, one per output type (mainnet).
        private const val P2WPKH = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
        private const val P2WSH = "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3"
        private const val P2TR = "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0"
        private const val P2SH = "3J98t1WpEZ73CNmQviecrnyiWrnqRhWNLy"
        private const val P2PKH = "1BvBMSEYstWetqTFn5Au4m4GFg7xJaNVN2"
        private const val P2WPKH_SCRIPT_LEN = 22

        @Volatile
        private var startedKoin = false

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
                    val txid = request.path!!.substringAfter("/tx/").removeSuffix("/HEX")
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

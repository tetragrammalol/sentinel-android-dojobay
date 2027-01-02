package com.samourai.sentinel.ui.utxos

import com.samourai.sentinel.ui.LabelSaveWarnings
import com.samourai.sentinel.ui.trySaveUserLabel
import com.samourai.sentinel.ui.SentinelActivity
import com.samourai.sentinel.ui.collectionDetails.send.PendingDestinationLabel
import com.samourai.sentinel.ui.fragments.TransactionsDetailsBottomSheet
import com.samourai.sentinel.ui.views.InputBottomSheet
import com.samourai.sentinel.data.Tx
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.core.access.lockIdleSecrets
import android.os.Bundle
import android.widget.FrameLayout
import android.app.Dialog
import android.app.KeyguardManager
import android.content.Context
import android.view.WindowManager
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import timber.log.Timber
import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.db.entity.UtxoLabel
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.data.whirlpool.WhirlpoolConfig
import com.samourai.wallet.util.XPUB
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import java.io.File
import java.util.concurrent.Executor
import kotlinx.coroutines.runBlocking
import org.bitcoinj.params.MainNetParams
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * The UTXO details label dialog, on [UtxoDetailsActivity]. An unchanged
 * save must leave an automatic Bad Bank coin automatic. The Whirlpool
 * auto-labels setting does not hide coin labels.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LabelSaveWarningTest {

    private val direct = Executor { it.run() }
    private val auto = WhirlpoolConfig.DEFAULT.origin
    private val txid = "ee".repeat(32)
    private val idx = "$txid:0"

    private lateinit var prefs: PrefsUtil
    private lateinit var db: SentinelRoomDb
    private lateinit var labels: LabelRepository
    private var savedAdmitted = false
    private var controller: ActivityController<UtxoDetailsActivity>? = null

    @Before
    fun setUp() {
        LabelSaveWarnings.resetForTest()
        PendingDestinationLabel.reset()
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        File(app.filesDir, "app_wallet/dojo.payload").delete()
        File(app.filesDir, "app_wallet/dojo.payload.bak").delete()
        savedAdmitted = AccessFactory.getInstance(app).isSessionAdmitted
        val access = AccessFactory.getInstance(app)
        access.admitSession()
        prefs = PrefsUtil(app)
        prefs.clearAll()
        prefs.testnet = false
        prefs.enableTor = false
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        prefs.whirlpoolAutoLabels = false
        prefs.autoOriginHandEditsMigrated = true
        db = Room.inMemoryDatabaseBuilder(app, SentinelRoomDb::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(direct)
            .setTransactionExecutor(direct)
            .build()
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { access }
                    single { db }
                    single { db.utxoDao() }
                    single { db.utxoLabelDao() }
                    single { db.labelEntryDao() }
                    single { db.txDao() }
                    single { db.txEntropyDao() }
                    single { CollectionRepository() }
                    single { SentinelCollectionStore() }
                    single { ApiService() }
                    single { DojoUtility() }
                    single { LabelRepository() }
                    single { ExchangeRateRepository() }
                },
            )
        }
        labels = org.koin.java.KoinJavaComponent.get(LabelRepository::class.java)
        forceMainnet()
        runBlocking {
            db.utxoDao().insert(
                Utxo(
                    idx = idx,
                    addr = "bc1qexample",
                    value = 50_000L,
                    txHash = txid,
                    txOutputN = 0,
                )
            )
        }
    }

    @After
    fun tearDown() {
        LabelSaveWarnings.resetForTest()
        PendingDestinationLabel.reset()
        AccessFactory.getInstance(null).payloadSession.resume()
        txController?.destroy()
        controller?.destroy()
        shadowOf(Looper.getMainLooper()).idle()
        if (this::db.isInitialized) db.close()
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val access = AccessFactory.getInstance(app)
        if (savedAdmitted) access.admitSession() else {
            val field = AccessFactory::class.java.getDeclaredField("sessionAdmitted")
            field.isAccessible = true
            field.setBoolean(null, false)
        }
    }

    private val entered = "Birthday gift"
    private val script = byteArrayOf(1, 2, 3)
    private var txController: ActivityController<LabelWarningHostActivity>? = null

    @Test
    fun failedCoinSaveReopensTheEditorAndCanBeRetried() {
        prefs.streetMode = true
        val logs = java.util.Collections.synchronizedList(mutableListOf<String>())
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                if (message.startsWith("User label")) {
                    logs.add(message)
                    if (t != null) logs.add(t.toString())
                }
            }
        }
        Timber.plant(tree)
        try {
            val activity = open()
            failWrites("utxo_labels")
            saveCoin(activity, entered)
            val warning = awaitWarning(editMessage())
            assertPrivate(warning)
            assertNull(row())
            assertEquals(activity.getString(R.string.label_save_failed_edit_again),
                warning.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())

            warning.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            settleShort()
            val retry = ShadowDialog.getLatestDialog() as AlertDialog
            assertNotSame(warning, retry)
            val input = editText(retry)
            assertEquals(entered, input.text.toString())
            assertFalse(input.isSaveEnabled)

            retry.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            settleShort()
            val again = awaitWarning(editMessage())
            again.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            settleShort()
            val second = ShadowDialog.getLatestDialog() as AlertDialog
            assertEquals(entered, editText(second).text.toString())

            allowWrites()
            second.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            assertEquals(entered, awaitRow { it?.label == entered }?.label)
            settle()
            assertTrue(warnings().isEmpty())
            assertEquals(2, logs.size)
            for (line in logs) {
                assertFalse(line.contains(entered) || line.contains(txid) ||
                    line.contains("bc1qexample") || line.contains("private database failure"))
            }
        } finally {
            Timber.uproot(tree)
        }
    }

    @Test
    fun failedTransactionSaveReopensWithMemoryOnlyText() {
        prefs.streetMode = true
        prefs.displaySecure = true
        val sheet = openTx()
        failWrites("label_entries")
        saveTx(sheet, entered)
        val warning = awaitWarning(editMessage())
        assertPrivate(warning)
        assertTrue((warning.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0)
        assertNull(txRow())

        warning.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        settleShort()
        val editor = sheet.childFragmentManager.fragments
            .filterIsInstance<InputBottomSheet>().single { it.isAdded }
        val input = editor.requireView().findViewById<EditText>(R.id.bottomSheetInputField)
        assertEquals(entered, input.text.toString())
        assertFalse(input.isSaveEnabled)
        @Suppress("DEPRECATION")
        val args = editor.requireArguments()
        @Suppress("DEPRECATION")
        val saved = args.keySet().map { args.get(it)?.toString().orEmpty() }
        assertFalse(saved.any { it.contains(entered) })

        allowWrites()
        editor.requireView().findViewById<View>(R.id.bottomSheetConfirmPositiveBtn).performClick()
        until { txRow()?.label == entered }
        settle()
        assertTrue(warnings().isEmpty())
    }

    @Test
    fun successfulEditsShowNoWarning() {
        val activity = open()
        saveCoin(activity, entered)
        assertEquals(entered, awaitRow { it?.label == entered }?.label)
        settle()
        assertTrue(warnings().isEmpty())
        controller?.destroy()
        controller = null

        val sheet = openTx()
        saveTx(sheet, entered)
        until { txRow()?.label == entered }
        settle()
        assertTrue(warnings().isEmpty())
    }

    @Test
    fun bothBroadcastLabelKindsReportTheirFailure() {
        open()
        failWrites("label_entries")
        for (own in listOf(false, true)) {
            PendingDestinationLabel.arm(
                this, PendingDestinationLabel.Entry("bc1qexample", script, entered, own),
            )
            val job = PendingDestinationLabel.commitOnBroadcast(
                listOf(script), CoroutineScope(Dispatchers.IO), labels,
            )!!
            until { job.isCompleted }
            assertFalse(job.isCancelled)
            val warning = awaitWarning(broadcastMessage())
            assertPrivate(warning)
            assertEquals(appText(android.R.string.ok),
                warning.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
            warning.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            settleShort()
            assertTrue(warnings().isEmpty())
        }
        allowWrites()
        PendingDestinationLabel.arm(
            this, PendingDestinationLabel.Entry("bc1qexample", script, entered, false),
        )
        assertNull(PendingDestinationLabel.commitOnBroadcast(
            listOf(byteArrayOf(9)), CoroutineScope(Dispatchers.IO), labels,
        ))
        val saved = PendingDestinationLabel.commitOnBroadcast(
            listOf(script), CoroutineScope(Dispatchers.IO), labels,
        )!!
        until { saved.isCompleted }
        settle()
        assertTrue(warnings().isEmpty())
    }

    @Test
    fun cancellationIsRethrownAndOnlyOrdinaryFailuresAreCaught() = runBlocking {
        val cancellation = CancellationException("stopped")
        try {
            trySaveUserLabel { throw cancellation }
            fail("cancellation was swallowed")
        } catch (e: CancellationException) {
            assertSame(cancellation, e)
        }
        try {
            trySaveUserLabel { throw OutOfMemoryError("test") }
            fail("serious error was swallowed")
        } catch (_: OutOfMemoryError) {
        }
        assertFalse(trySaveUserLabel { throw IllegalStateException("failed") })
        assertTrue(trySaveUserLabel { })

        PendingDestinationLabel.arm(
            this@LabelSaveWarningTest,
            PendingDestinationLabel.Entry("bc1qexample", script, entered, false),
        )
        val cancelledJob = kotlinx.coroutines.Job().apply { cancel() }
        var failures = 0
        val job = PendingDestinationLabel.commitOnBroadcast(
            listOf(script), CoroutineScope(Dispatchers.Unconfined + cancelledJob), labels,
            onFailure = { failures++ },
        )!!
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(0, failures)
    }

    @Test
    fun warningWaitsWhileLockedAndDropsTheUnsavedText() {
        val activity = open()
        failWrites("utxo_labels")
        saveCoin(activity, entered)
        val warning = awaitWarning(editMessage())
        val access = AccessFactory.getInstance(null)

        controller!!.pause()
        lockIdleSecrets(access)
        settleShort()
        assertFalse(warning.isShowing)

        LabelSaveWarnings.broadcastLabelFailed(LabelSaveWarnings.token())
        settle()
        assertTrue(warnings().isEmpty())

        access.payloadSession.resume()
        controller!!.resume()
        val restored = awaitWarning(editMessage())
        assertEquals(appText(android.R.string.ok),
            restored.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertPrivate(restored)
        restored.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        awaitWarning(broadcastMessage())
    }

    @Test
    fun lockingClosesAReopenedEditor() {
        val sheet = openTx()
        failWrites("label_entries")
        saveTx(sheet, entered)
        val warning = awaitWarning(editMessage())
        warning.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        settleShort()
        assertEquals(1, sheet.childFragmentManager.fragments.filterIsInstance<InputBottomSheet>().size)

        lockIdleSecrets(AccessFactory.getInstance(null))
        settleShort()
        assertTrue(sheet.childFragmentManager.fragments.filterIsInstance<InputBottomSheet>().none { it.isAdded })
        assertTrue(warnings().isEmpty())
    }

    @Test
    fun deviceLockScreenDefersTheWarning() {
        val activity = open()
        val app = ApplicationProvider.getApplicationContext<Application>()
        val keyguard = shadowOf(app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager)
        keyguard.setKeyguardLocked(true)
        try {
            LabelSaveWarnings.broadcastLabelFailed(LabelSaveWarnings.token())
            settle()
            assertTrue(warnings().isEmpty())
        } finally {
            keyguard.setKeyguardLocked(false)
        }
        LabelSaveWarnings.onResumed(activity)
        awaitWarning(broadcastMessage())
    }

    @Test
    fun temporaryPauseShowsTheWarningAgainWithRetry() {
        val activity = open()
        failWrites("utxo_labels")
        saveCoin(activity, entered)
        val first = awaitWarning(editMessage())
        controller!!.pause()
        settleShort()
        assertFalse(first.isShowing)
        controller!!.resume()
        val second = awaitWarning(editMessage())
        assertEquals(activity.getString(R.string.label_save_failed_edit_again),
            second.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
    }

    @Test
    fun erasingTheWalletDiscardsCurrentAndLateWarnings() {
        val activity = open()
        failWrites("utxo_labels")
        saveCoin(activity, entered)
        val warning = awaitWarning(editMessage())
        val beforeErase = LabelSaveWarnings.token()
        LabelSaveWarnings.erase()
        settleShort()
        assertFalse(warning.isShowing)
        LabelSaveWarnings.broadcastLabelFailed(beforeErase)
        LabelSaveWarnings.editFailed(beforeErase, activity, entered, labels.currentNetwork())
        settle()
        assertTrue(warnings().isEmpty())
    }

    @Test
    fun retryIsNotOfferedForAnotherNetwork() {
        val activity = open()
        LabelSaveWarnings.editFailed(LabelSaveWarnings.token(), activity, entered, "testnet")
        val warning = awaitWarning(editMessage())
        assertEquals(appText(android.R.string.ok),
            warning.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
    }

    private var otherText: String? = null

    private fun storedTx(): TransactionsDetailsBottomSheet {
        val sheet = openTx()
        runBlocking { labels.setTxLabel(txid, "Stored label") }
        until {
            sheet.requireView().findViewById<TextView>(R.id.txDetailsLabel).text.toString() == "Stored label"
        }
        return sheet
    }

    private fun txEditors(sheet: TransactionsDetailsBottomSheet): List<InputBottomSheet> =
        sheet.childFragmentManager.fragments.filterIsInstance<InputBottomSheet>().filter { it.isAdded }

    private fun openTxRetry(sheet: TransactionsDetailsBottomSheet, text: String = entered): InputBottomSheet {
        failWrites("label_entries")
        saveTx(sheet, text)
        val warning = awaitWarning(editMessage())
        allowWrites()
        warning.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        settleShort()
        val editor = txEditors(sheet).single()
        assertEquals(text, editor.requireView().findViewById<EditText>(R.id.bottomSheetInputField).text.toString())
        return editor
    }

    private fun recreateTx(): TransactionsDetailsBottomSheet {
        txController = txController!!.recreate()
        settleShort()
        return txController!!.get().supportFragmentManager.findFragmentByTag("tx") as TransactionsDetailsBottomSheet
    }

    @Test
    fun recreatingTransactionRetryEditorClosesItAndKeepsTheStoredLabel() {
        val before = storedTx()
        val originalRow = txRow()
        openTxRetry(before)

        val restored = recreateTx()
        assertNotSame(before, restored)
        settle()
        val editors = txEditors(restored)
        // If a retry editor is restored, try to save it to prove the stored label survives.
        for (editor in editors) {
            editor.requireView().findViewById<View>(R.id.bottomSheetConfirmPositiveBtn).performClick()
        }
        settle()
        assertEquals(originalRow, txRow())
        assertTrue(editors.isEmpty())
        assertTrue(txEditors(restored).isEmpty())

    }

    @Test
    fun restoredLabelEditorStillAllowsAnIntentionalClear() {
        val sheet = storedTx()
        sheet.requireView().findViewById<View>(R.id.txDetailsLabel).performClick()
        settleShort()
        assertEquals(1, txEditors(sheet).size)

        val restored = recreateTx()
        val editor = txEditors(restored).single()
        until {
            restored.requireView().findViewById<TextView>(R.id.txDetailsLabel).text.toString() == "Stored label"
        }
        editor.requireView().findViewById<EditText>(R.id.bottomSheetInputField).setText("")
        editor.requireView().findViewById<View>(R.id.bottomSheetConfirmPositiveBtn).performClick()
        until { txRow()?.label?.isEmpty() == true }
    }

    @Test
    fun transactionRetryWithoutItsTextRefusesToSave() {
        val sheet = storedTx()
        val originalRow = txRow()
        sheet.reopenLabelEditor(entered)
        // The editor has not been added yet, so closing only clears its text.
        sheet.closeLabelRetryEditor()
        settleShort()

        val editor = txEditors(sheet).firstOrNull()
        if (editor != null) {
            editor.requireView().findViewById<View>(R.id.bottomSheetConfirmPositiveBtn).performClick()
        }
        settle()
        assertEquals(originalRow, txRow())
        assertTrue(txEditors(sheet).isEmpty())
    }

    @Test
    fun clearedTransactionRetryCannotSaveBeforeItCloses() {
        val sheet = storedTx()
        val originalRow = txRow()
        val editor = openTxRetry(sheet)
        val save = editor.requireView().findViewById<View>(R.id.bottomSheetConfirmPositiveBtn)

        editor.clearMemoryPrefill()
        save.performClick()
        settle()
        assertEquals(originalRow, txRow())
        assertTrue(txEditors(sheet).isEmpty())
    }

    @Test
    fun intentionalClearCanBeRetried() {
        val sheet = storedTx()
        val editor = openTxRetry(sheet, "")
        editor.requireView().findViewById<View>(R.id.bottomSheetConfirmPositiveBtn).performClick()
        until { txRow()?.label?.isEmpty() == true }
    }

    private fun openCoinRetry(activity: UtxoDetailsActivity): AlertDialog {
        runBlocking { labels.setLabel(txid, 0, "Stored label") }
        awaitText(activity, "Stored label")
        failWrites("utxo_labels")
        saveCoin(activity, entered)
        val warning = awaitWarning(editMessage())
        allowWrites()
        warning.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        settleShort()
        val retry = ShadowDialog.getLatestDialog() as AlertDialog
        assertNotSame(warning, retry)
        assertEquals(entered, editText(retry).text.toString())
        return retry
    }

    @Test
    fun closingCoinRetryBeforeQueuedSaveKeepsTheStoredLabel() {
        val activity = open()
        val retry = openCoinRetry(activity)
        val originalRow = row()

        retry.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        lockIdleSecrets(AccessFactory.getInstance(null))
        settle()
        assertEquals(originalRow, row())
    }

    @Test
    fun olderTransactionFailureAfterNewerSuccessOffersNoRetry() {
        val sheet = storedTx()
        val older = LabelSaveWarnings.token(sheet)
        val newer = LabelSaveWarnings.token(sheet)
        runBlocking { labels.setTxLabel(txid, "Newer label") }
        LabelSaveWarnings.editSaved(newer, sheet)

        LabelSaveWarnings.editFailed(older, sheet, "Older label", labels.currentNetwork())
        settle()
        assertTrue(warnings().isEmpty())
        assertEquals("Newer label", txRow()?.label)
        assertTrue(txEditors(sheet).isEmpty())
    }

    @Test
    fun olderCoinFailureDoesNotReplaceTheNewerFailure() {
        val activity = open()
        val older = LabelSaveWarnings.token(activity)
        val newer = LabelSaveWarnings.token(activity)
        LabelSaveWarnings.editFailed(newer, activity, "Newer label", labels.currentNetwork())
        LabelSaveWarnings.editFailed(older, activity, "Older label", labels.currentNetwork())
        val warning = awaitWarning(editMessage())
        warning.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        settleShort()
        val retry = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals("Newer label", editText(retry).text.toString())
    }

    @Test
    fun olderSuccessDoesNotClearNewerFailureAndOtherScreensAreIndependent() {
        val activity = open()
        val older = LabelSaveWarnings.token(activity)
        val newer = LabelSaveWarnings.token(activity)
        LabelSaveWarnings.editFailed(newer, activity, "Newer label", labels.currentNetwork())
        awaitWarning(editMessage())
        LabelSaveWarnings.editSaved(older, activity)

        val warning = warnings().single()
        warning.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        settleShort()
        val retry = ShadowDialog.getLatestDialog() as AlertDialog
        assertNotSame(warning, retry)
        assertEquals("Newer label", editText(retry).text.toString())
        settleShort()
        val other = object : com.samourai.sentinel.ui.LabelRetryTarget {
            override val labelRetryActivity: android.app.Activity? = activity
            override fun canReopenLabelEditor() = true
            override fun reopenLabelEditor(text: String) { otherText = text }
            override fun closeLabelRetryEditor() {}
        }
        val otherEdit = LabelSaveWarnings.token(other)
        val first = LabelSaveWarnings.token(activity)
        LabelSaveWarnings.editSaved(first, activity)
        LabelSaveWarnings.editFailed(otherEdit, other, "Independent label", labels.currentNetwork())
        val independent = awaitWarning(editMessage())
        independent.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        settleShort()
        assertEquals("Independent label", otherText)
    }

    @Test
    fun delayedTransactionFailureAfterANewerUiSaveShowsNoWarning() {
        val sheet = storedTx()
        val daoType = com.samourai.sentinel.data.db.dao.LabelEntryDao::class.java
        val original = db.labelEntryDao()
        val enteredOlder = java.util.concurrent.CountDownLatch(1)
        val releaseOlder = java.util.concurrent.CountDownLatch(1)
        val failedOlder = java.util.concurrent.CountDownLatch(1)
        val proxy = java.lang.reflect.Proxy.newProxyInstance(
            daoType.classLoader, arrayOf(daoType),
        ) { _, method, args ->
            val entry = args?.firstOrNull()
            if (method.name == "upsert" &&
                entry is com.samourai.sentinel.data.db.entity.LabelEntry &&
                entry.label == "Older delayed label"
            ) {
                enteredOlder.countDown()
                releaseOlder.await(15, java.util.concurrent.TimeUnit.SECONDS)
                throw IllegalStateException("delayed failure")
            }
            try {
                method.invoke(original, *(args ?: emptyArray()))
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw e.cause ?: e
            }
        }
        val field = LabelRepository::class.java.getDeclaredField("entryDao\$delegate")
        field.isAccessible = true
        val previous = field.get(labels)
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                if (message.startsWith("User label could not be saved")) failedOlder.countDown()
            }
        }
        Timber.plant(tree)
        try {
            field.set(labels, lazyOf(proxy))
            saveTx(sheet, "Older delayed label")
            until { enteredOlder.count == 0L }
            saveTx(sheet, "Newer label")
            until { txRow()?.label == "Newer label" }
            settle()
            releaseOlder.countDown()
            until { failedOlder.count == 0L }
            settle()
            assertTrue(warnings().isEmpty())
            assertEquals("Newer label", txRow()?.label)
            assertTrue(txEditors(sheet).isEmpty())
        } finally {
            releaseOlder.countDown()
            field.set(labels, previous)
            Timber.uproot(tree)
        }
    }

    private fun onBackgroundThread(block: () -> Unit) {
        var error: Throwable? = null
        val thread = Thread {
            try {
                block()
            } catch (e: Throwable) {
                error = e
            }
        }
        thread.start()
        thread.join()
        error?.let { throw it }
    }

    @Test
    fun savingAnOpenTransactionRetryAfterNewerSuccessKeepsTheNewerLabel() {
        val sheet = storedTx()
        val editor = openTxRetry(sheet)
        val save = editor.requireView().findViewById<View>(R.id.bottomSheetConfirmPositiveBtn)
        val newer = LabelSaveWarnings.token(sheet)

        onBackgroundThread {
            runBlocking { labels.setTxLabel(txid, "Newer label") }
            LabelSaveWarnings.editSaved(newer, sheet)
        }
        // Save before the posted close reaches the main thread.
        save.performClick()
        settle()
        assertEquals("Newer label", txRow()?.label)
        assertTrue(txEditors(sheet).isEmpty())
    }

    @Test
    fun newerSuccessClosesAnOpenStaleTransactionRetry() {
        val sheet = storedTx()
        openTxRetry(sheet)
        val newer = LabelSaveWarnings.token(sheet)
        runBlocking { labels.setTxLabel(txid, "Newer label") }
        LabelSaveWarnings.editSaved(newer, sheet)
        settle()
        assertTrue(txEditors(sheet).isEmpty())
        assertEquals("Newer label", txRow()?.label)
    }

    @Test
    fun savingAnOpenCoinRetryAfterNewerSuccessKeepsTheNewerLabel() {
        val activity = open()
        val retry = openCoinRetry(activity)
        val newer = LabelSaveWarnings.token(activity)

        retry.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        onBackgroundThread {
            runBlocking { labels.setLabel(txid, 0, "Newer label") }
            LabelSaveWarnings.editSaved(newer, activity)
        }
        settle()
        assertEquals("Newer label", row()?.label)
        assertFalse(retry.isShowing)
    }

    @Test
    fun newerFailureClosesAnOpenStaleCoinRetry() {
        val activity = open()
        val retry = openCoinRetry(activity)
        val newer = LabelSaveWarnings.token(activity)
        LabelSaveWarnings.editFailed(newer, activity, "Newer label", labels.currentNetwork())
        settleShort()
        assertFalse(retry.isShowing)

        val warning = awaitWarning(editMessage())
        warning.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        settleShort()
        val current = ShadowDialog.getLatestDialog() as AlertDialog
        assertNotSame(retry, current)
        assertTrue(current.isShowing)
        assertEquals("Newer label", editText(current).text.toString())
        current.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        assertEquals("Newer label", awaitRow { it?.label == "Newer label" }?.label)
    }

    private fun appText(id: Int): String =
        ApplicationProvider.getApplicationContext<Application>().getString(id)
    private fun editMessage() = appText(R.string.label_save_failed)
    private fun broadcastMessage() = appText(R.string.label_save_failed_after_broadcast)
    private fun message(dialog: Dialog): String? =
        dialog.findViewById<TextView>(android.R.id.message)?.text?.toString()

    private fun warnings(): List<AlertDialog> = ShadowDialog.getShownDialogs()
        .filterIsInstance<AlertDialog>()
        .filter { it.isShowing && (message(it) == editMessage() || message(it) == broadcastMessage()) }

    private fun awaitWarning(expected: String): AlertDialog {
        until { warnings().any { message(it) == expected } }
        return warnings().single { message(it) == expected }
    }

    private fun assertPrivate(dialog: AlertDialog) {
        val text = message(dialog).orEmpty()
        assertTrue(text == "Couldn't save your label. Try again." ||
            text == "Transaction sent, but its label couldn't be saved.")
        assertFalse(text.contains(entered) || text.contains(txid) || text.contains("bc1qexample"))
    }

    private fun saveCoin(activity: UtxoDetailsActivity, text: String) {
        val dialog = openDialog(activity)
        editText(dialog).setText(text)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        settleShort()
    }

    private fun openTx(): TransactionsDetailsBottomSheet {
        val host = Robolectric.buildActivity(LabelWarningHostActivity::class.java)
        host.get().setTheme(R.style.AppThemeV3)
        txController = host
        val activity = host.setup().get()
        val sheet = TransactionsDetailsBottomSheet.newInstance(
            Tx(
                hash = txid + "-col-1",
                time = 1_700_000_000L,
                associatedPubKey = "zpub",
                collectionId = "col-1",
                version = 1,
                locktime = 0,
                result = -50_000L,
                inputs = emptyList(),
                out = emptyList(),
                block_height = 800_000L,
                confirmations = 6,
            ),
        )
        sheet.show(activity.supportFragmentManager, "tx")
        settleShort()
        assertTrue(sheet.isAdded)
        return sheet
    }

    private fun saveTx(sheet: TransactionsDetailsBottomSheet, text: String) {
        sheet.requireView().findViewById<View>(R.id.txDetailsLabel).performClick()
        settleShort()
        val editor = sheet.childFragmentManager.fragments
            .filterIsInstance<InputBottomSheet>().single { it.isAdded }
        editor.requireView().findViewById<EditText>(R.id.bottomSheetInputField).setText(text)
        editor.requireView().findViewById<View>(R.id.bottomSheetConfirmPositiveBtn).performClick()
        settleShort()
    }

    private fun failWrites(table: String) {
        for (op in listOf("INSERT", "UPDATE")) {
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_" + table + "_" + op + " BEFORE " + op + " ON " + table +
                    " BEGIN SELECT RAISE(ABORT, 'private database failure'); END",
            )
        }
    }

    private fun allowWrites() {
        for (table in listOf("utxo_labels", "label_entries")) {
            for (op in listOf("INSERT", "UPDATE")) {
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_" + table + "_" + op)
            }
        }
    }

    private fun txRow() = runBlocking {
        db.labelEntryDao().find(labels.currentNetwork(), "tx", txid)
    }

    private fun until(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 8_000
        shadowOf(Looper.getMainLooper()).idle()
        while (!condition() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertTrue(condition())
    }

    private fun settleShort() = shadowOf(Looper.getMainLooper()).idle()

    private fun settle() {
        val deadline = System.currentTimeMillis() + 300
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
    }

    private fun open(): UtxoDetailsActivity {
        val intent = Intent().putExtra("idx", idx)
        val host = Robolectric.buildActivity(UtxoDetailsActivity::class.java, intent)
        controller = host
        val activity = host.setup().get()
        assertFalse(activity.isFinishing)
        return activity
    }

    private fun openDialog(activity: UtxoDetailsActivity): AlertDialog {
        activity.findViewById<View>(R.id.utxo_details_label).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog()
        assertTrue(dialog is AlertDialog && dialog.isShowing)
        return dialog as AlertDialog
    }

    private fun editText(dialog: AlertDialog): EditText {
        val found = ArrayList<EditText>()
        val stack = ArrayDeque<View>()
        stack.add(dialog.window!!.decorView)
        while (stack.isNotEmpty()) {
            val view = stack.removeFirst()
            if (view is EditText) found.add(view)
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) stack.add(view.getChildAt(i))
            }
        }
        return found.single()
    }

    private fun insert(label: String, origin: String?, updatedAt: Long = 1, badbank: Int = 0) {
        forceMainnet()
        runBlocking {
            db.utxoLabelDao().upsert(
                UtxoLabel(
                    network = labels.currentNetwork(),
                    txid = txid,
                    vout = 0,
                    label = label,
                    origin = origin,
                    createdAt = updatedAt,
                    updatedAt = updatedAt,
                    badbank = badbank,
                )
            )
        }
    }

    private fun accountXpub(account: Long): String {
        val child = (account - 2_147_483_648L).toInt()
        return XPUB.makeXPUB(
            XPUB.MAGIC_ZPUB,
            3.toByte(),
            0,
            child,
            ByteArray(32) { 0x11 },
            ByteArray(33) { 0x02 },
        )
    }

    private fun row(): UtxoLabel? = runBlocking {
        db.utxoLabelDao().find(labels.currentNetwork(), txid, 0)
    }

    private fun awaitText(activity: UtxoDetailsActivity, expected: String) {
        val deadline = System.currentTimeMillis() + 5_000
        val view = activity.findViewById<TextView>(R.id.utxo_details_label)
        while (view.text.toString() != expected && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertEquals(expected, view.text.toString())
    }

    private fun awaitRow(predicate: (UtxoLabel?) -> Boolean): UtxoLabel? {
        val deadline = System.currentTimeMillis() + 5_000
        var current: UtxoLabel? = null
        while (System.currentTimeMillis() < deadline) {
            current = row()
            if (predicate(current)) return current
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        return current
    }

    private fun assertStable(before: UtxoLabel) {
        val deadline = System.currentTimeMillis() + 400
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
            assertEquals(before, row())
        }
    }

    private fun forceMainnet() {
        prefs.testnet = false
        val field = SentinelState::class.java.getDeclaredField("networkParams")
        field.isAccessible = true
        field.set(null, MainNetParams.get())
        assertFalse(SentinelState.isTestNet())
    }
}

class LabelWarningHostActivity : SentinelActivity() {
    override fun onCreateAdmitted(savedInstanceState: Bundle?) {
        setTheme(R.style.AppThemeV3)
        setContentView(FrameLayout(this))
    }
}

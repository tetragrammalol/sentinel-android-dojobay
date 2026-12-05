package com.samourai.sentinel.ui.broadcast

import android.app.Application
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.ui.collectionDetails.send.RecentlyPaidOwnAddresses
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException

/**
 * The Broadcast screen's post-push door ([BroadcastCompletion]), the
 * same function the activity calls. Records against the real
 * [RecentlyPaidOwnAddresses] list (the device path).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BroadcastCompletionTest {

    @Before
    fun clean() = RecentlyPaidOwnAddresses.reset()

    @After
    fun clean2() = RecentlyPaidOwnAddresses.reset()

    private val script = byteArrayOf(1, 2, 3)
    private val scripts = listOf(script)

    private fun held(): Boolean =
        RecentlyPaidOwnAddresses.contains(RecentlyPaidOwnAddresses.activeNetwork(), script)

    @Test
    fun `a successful broadcast records the outputs and is a visible success`() {
        val outcome = BroadcastCompletion.onFinished(null, scripts)
        assertTrue(outcome.recordRecentlyPaid)
        assertTrue(outcome.commitLabelAndShowSuccess)
        assertFalse(outcome.mayAlreadyBeOnTheNetwork)
        assertTrue(held())
        assertEquals(1, RecentlyPaidOwnAddresses.size())
    }

    @Test
    fun `a failed broadcast records nothing`() {
        val outcome = BroadcastCompletion.onFinished(Exception("min relay fee not met"), scripts)
        assertFalse(outcome.recordRecentlyPaid)
        assertFalse(outcome.commitLabelAndShowSuccess)
        assertFalse(outcome.mayAlreadyBeOnTheNetwork)
        assertEquals(
            "Unable to broadcast min relay fee not met",
            BroadcastCompletion.failureToastMessage(outcome, Exception("min relay fee not met")),
        )
        assertFalse(held())
        assertEquals(0, RecentlyPaidOwnAddresses.size())
    }

    @Test
    fun `a cancellation records nothing and is not a visible success`() {
        val outcome = BroadcastCompletion.onFinished(CancellationException("scope closed"), scripts)
        assertFalse(outcome.recordRecentlyPaid)
        assertFalse(outcome.commitLabelAndShowSuccess)
        assertFalse(outcome.mayAlreadyBeOnTheNetwork)
        assertEquals(0, RecentlyPaidOwnAddresses.size())
    }

    @Test
    fun `an already-known reply records the outputs but is not a visible success`() {
        val error = ApiService.TransactionAlreadyKnown("Transaction already in block chain")
        val outcome = BroadcastCompletion.onFinished(error, scripts)
        assertTrue(outcome.recordRecentlyPaid)
        assertFalse(outcome.commitLabelAndShowSuccess)
        assertTrue(outcome.mayAlreadyBeOnTheNetwork)
        assertEquals(
            BROADCAST_MAY_ALREADY_BE_ON_THE_NETWORK,
            BroadcastCompletion.failureToastMessage(outcome, error),
        )
        assertTrue(held())
    }

    @Test
    fun `an already-known message on a plain Exception still records and does not commit a label`() {
        val error = Exception("txn-already-in-mempool")
        val outcome = BroadcastCompletion.onFinished(error, scripts)
        assertTrue(outcome.recordRecentlyPaid)
        assertFalse(outcome.commitLabelAndShowSuccess)
        assertTrue(outcome.mayAlreadyBeOnTheNetwork)
        assertEquals(
            BROADCAST_MAY_ALREADY_BE_ON_THE_NETWORK,
            BroadcastCompletion.failureToastMessage(outcome, error),
        )
        assertTrue(held())
    }

    @Test
    fun `an already-known error nested as a cause is still recorded`() {
        val wrapped = IOException(
            "call failed",
            ApiService.TransactionAlreadyKnown("Transaction already in block chain"),
        )
        val outcome = BroadcastCompletion.onFinished(wrapped, scripts)
        assertTrue(outcome.recordRecentlyPaid)
        assertFalse(outcome.commitLabelAndShowSuccess)
        assertTrue(outcome.mayAlreadyBeOnTheNetwork)
        assertTrue(held())
    }

    @Test
    fun `a cancellation that carries a timeout cause records nothing`() {
        val cancelled = CancellationException("scope closed")
        cancelled.initCause(SocketTimeoutException("timeout"))
        val outcome = BroadcastCompletion.onFinished(cancelled, scripts)
        assertFalse(outcome.recordRecentlyPaid)
        assertFalse(outcome.commitLabelAndShowSuccess)
        assertFalse(outcome.mayAlreadyBeOnTheNetwork)
        assertEquals(0, RecentlyPaidOwnAddresses.size())
    }

    @Test
    fun `a timed-out broadcast records the outputs but is not a visible success`() {
        val timedOut = SocketTimeoutException("timeout")
        val outcome = BroadcastCompletion.onFinished(timedOut, scripts)
        assertTrue(outcome.recordRecentlyPaid)
        assertFalse(outcome.commitLabelAndShowSuccess)
        assertTrue(outcome.mayAlreadyBeOnTheNetwork)
        assertEquals(
            BROADCAST_MAY_ALREADY_BE_ON_THE_NETWORK,
            BroadcastCompletion.failureToastMessage(outcome, timedOut),
        )
        assertTrue(held())
    }

    @Test
    fun `a timeout wrapped as the cause of another exception still records`() {
        val wrapped = IOException("call failed", SocketTimeoutException("read timed out"))
        val outcome = BroadcastCompletion.onFinished(wrapped, scripts)
        assertTrue(outcome.recordRecentlyPaid)
        assertFalse(outcome.commitLabelAndShowSuccess)
        assertTrue(outcome.mayAlreadyBeOnTheNetwork)
        assertTrue(held())
    }

    @Test
    fun `an InterruptedIOException whose message is a timeout records, a bare interrupt does not`() {
        val timed = BroadcastCompletion.onFinished(InterruptedIOException("timeout"), scripts)
        assertTrue(timed.recordRecentlyPaid)
        assertFalse(timed.commitLabelAndShowSuccess)
        assertTrue(timed.mayAlreadyBeOnTheNetwork)
        assertTrue(held())

        RecentlyPaidOwnAddresses.reset()
        val bare = BroadcastCompletion.onFinished(InterruptedIOException("sleep interrupted"), scripts)
        assertFalse(bare.recordRecentlyPaid)
        assertFalse(bare.commitLabelAndShowSuccess)
        assertFalse(bare.mayAlreadyBeOnTheNetwork)
        assertEquals(0, RecentlyPaidOwnAddresses.size())
    }

    @Test
    fun `a connection refused or invalid response records nothing`() {
        for (error in listOf(
            ConnectException("Connection refused"),
            IOException("unexpected end of stream"),
            ApiService.InvalidResponse(),
            ApiService.ApiNotConfigured(),
            Exception("Missing inputs"),
        )) {
            RecentlyPaidOwnAddresses.reset()
            val outcome = BroadcastCompletion.onFinished(error, scripts)
            assertFalse(error.toString(), outcome.recordRecentlyPaid)
            assertFalse(error.toString(), outcome.commitLabelAndShowSuccess)
            assertFalse(error.toString(), outcome.mayAlreadyBeOnTheNetwork)
            assertEquals(error.toString(), 0, RecentlyPaidOwnAddresses.size())
            assertTrue(
                error.toString(),
                BroadcastCompletion.failureToastMessage(outcome, error).startsWith("Unable to broadcast "),
            )
        }
    }
}

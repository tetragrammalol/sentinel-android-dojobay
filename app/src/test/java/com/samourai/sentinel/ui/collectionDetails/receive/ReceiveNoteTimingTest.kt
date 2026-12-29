package com.samourai.sentinel.ui.collectionDetails.receive

import com.samourai.sentinel.ui.collectionDetails.send.FreshnessState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #872: the quiet Receive note waits 1,500 ms for a live payment check
 * and keeps 300 ms for opening Receive and routine syncs. A live
 * payment through its post-sync check is one episode with one
 * deadline, and a visible advisory stays steady. Failures show at
 * once. Time is controlled by the test.
 */
class ReceiveNoteTimingTest {
    private val selection = ReceiveOfferSelection("collection", "pub")
    private val timing = ReceiveNoteTiming().also { it.onSelection(selection) }

    private val payment = "Payment detected; checking for a fresh address."
    private val syncing = "Syncing"
    private val failed = "Sync failed"

    private fun paymentWaiting(state: FreshnessState = FreshnessState.SYNCING) =
        ReceiveNote.Waiting(state, 0L, paymentChecking = true)

    private fun routineWaiting(state: FreshnessState = FreshnessState.SYNCING) =
        ReceiveNote.Waiting(state, 0L, paymentChecking = false)

    private fun note(
        n: ReceiveNote,
        now: Long,
        text: String = if ((n as? ReceiveNote.Waiting)?.paymentChecking == true) payment else syncing,
    ) = timing.onNote(n, text, now)

    @Test
    fun `the payment grace is 1500 ms and the routine grace stays 300 ms`() {
        assertEquals(1_500L, RECEIVE_PAYMENT_NOTE_GRACE_MS)
        assertEquals(300L, RECEIVE_NOTE_GRACE_MS)
    }

    @Test
    fun `a routine sync still shows its note after 300 ms`() {
        val start = note(routineWaiting(), 0)
        assertFalse(start.visible)
        assertEquals(300L, start.revealInMs)
        assertFalse(timing.onRevealDue(299).visible)
        val due = timing.onRevealDue(300)
        assertTrue(due.visible)
        assertEquals(syncing, due.text)
    }

    @Test
    fun `a live payment that settles before 1500 ms never shows the note`() {
        for (end in listOf(0L, 400L, 1_499L)) {
            val t = ReceiveNoteTiming().also { it.onSelection(selection) }
            val start = t.onNote(paymentWaiting(), payment, 0)
            assertEquals(1_500L, start.revealInMs)
            t.onNote(routineWaiting(), syncing, end / 2)
            val done = t.onNote(ReceiveNote.None, "", end)
            assertFalse("settled at $end", done.visible)
            assertNull(done.revealInMs)
            assertFalse(t.onRevealDue(5_000).visible)
        }
    }

    @Test
    fun `a live payment still pending at 1500 ms shows the payment note`() {
        note(paymentWaiting(), 0)
        assertFalse(timing.onRevealDue(1_499).visible)
        assertEquals(1L, timing.onRevealDue(1_499).revealInMs)
        val due = timing.onRevealDue(1_500)
        assertTrue(due.visible)
        assertEquals(payment, due.text)
    }

    @Test
    fun `the post-sync check neither restarts the deadline nor swaps the payment note`() {
        note(paymentWaiting(), 0)
        // Dojo finished at 1,000 ms; the post-sync check is a plain waiting update.
        val post = note(routineWaiting(), 1_000)
        assertFalse(post.visible)
        assertEquals(500L, post.revealInMs)
        val due = timing.onRevealDue(1_500)
        assertTrue(due.visible)
        assertEquals(payment, due.text)
        val later = note(routineWaiting(), 2_000)
        assertTrue(later.visible)
        assertEquals(payment, later.text)
    }

    @Test
    fun `a visible payment note is not swapped for the generic syncing note`() {
        note(paymentWaiting(), 0)
        assertTrue(timing.onRevealDue(1_500).visible)
        val post = note(routineWaiting(), 1_600)
        assertTrue(post.visible)
        assertEquals(payment, post.text)
        val done = note(ReceiveNote.None, 1_800, "")
        assertFalse(done.visible)
    }

    @Test
    fun `repeated pushes in the same episode keep the same deadline`() {
        note(paymentWaiting(), 0)
        assertEquals(1_100L, note(paymentWaiting(), 400).revealInMs)
        assertEquals(600L, note(paymentWaiting(), 900).revealInMs)
        assertEquals(100L, note(routineWaiting(), 1_400).revealInMs)
        val due = note(paymentWaiting(), 1_500)
        assertTrue(due.visible)
        assertEquals(payment, due.text)
    }

    @Test
    fun `an already visible advisory is not hidden to wait again`() {
        note(routineWaiting(), 0)
        assertTrue(timing.onRevealDue(300).visible)
        val pay = note(paymentWaiting(), 350)
        assertTrue(pay.visible)
        assertEquals(payment, pay.text)
        assertNull(pay.revealInMs)
        assertTrue(note(paymentWaiting(), 700).visible)
    }

    @Test
    fun `a payment during a pending routine sync does not push its deadline back`() {
        note(routineWaiting(), 0)
        val pay = note(paymentWaiting(), 100)
        assertEquals(200L, pay.revealInMs)
        assertTrue(timing.onRevealDue(300).visible)
    }

    @Test
    fun `failures show immediately`() {
        for (state in listOf(FreshnessState.FAILED, FreshnessState.INCOMPLETE, FreshnessState.NOT_SYNCED)) {
            val t = ReceiveNoteTiming().also { it.onSelection(selection) }
            t.onNote(paymentWaiting(), payment, 0)
            val fail = t.onNote(routineWaiting(state), failed, 200)
            assertTrue("$state", fail.visible)
            assertEquals(failed, fail.text)
            assertNull(fail.revealInMs)
        }
        val t = ReceiveNoteTiming().also { it.onSelection(selection) }
        assertTrue(t.onNote(paymentWaiting(FreshnessState.FAILED), payment, 0).visible)
        // Outside a payment episode, a settled routine state keeps the 300 ms grace.
        val routineFail = ReceiveNoteTiming().also { it.onSelection(selection) }
            .onNote(routineWaiting(FreshnessState.NOT_SYNCED), failed, 0)
        assertFalse(routineFail.visible)
        assertEquals(300L, routineFail.revealInMs)
        assertTrue(ReceiveNoteTiming().onNote(ReceiveNote.Unavailable, RECEIVE_UNAVAILABLE, 0).visible)
    }

    @Test
    fun `a failure stays visible through retries`() {
        note(paymentWaiting(), 0)
        assertTrue(note(paymentWaiting(FreshnessState.FAILED), 100, payment).visible)
        val retry = note(paymentWaiting(), 5_000)
        assertTrue(retry.visible)
        assertEquals(payment, retry.text)
    }

    @Test
    fun `stopping cancels the reveal and returning reconciles with the original deadline`() {
        note(paymentWaiting(), 0)
        timing.onInactive()
        assertFalse(timing.onRevealDue(1_500).visible)
        val back = timing.onActive(1_000)
        assertFalse(back.visible)
        assertEquals(500L, back.revealInMs)
        assertTrue(timing.onRevealDue(1_500).visible)
    }

    @Test
    fun `returning after the deadline shows the note that is still needed`() {
        note(paymentWaiting(), 0)
        timing.onInactive()
        assertNull(note(routineWaiting(), 1_200).revealInMs)
        val back = timing.onActive(2_000)
        assertTrue(back.visible)
        assertEquals(payment, back.text)
    }

    @Test
    fun `a note cleared while away stays hidden on return`() {
        note(paymentWaiting(), 0)
        timing.onInactive()
        note(ReceiveNote.None, 500)
        val back = timing.onActive(3_000)
        assertFalse(back.visible)
        assertNull(back.revealInMs)
    }

    @Test
    fun `a different selection starts from a clean hidden note`() {
        note(paymentWaiting(), 0)
        assertTrue(timing.onRevealDue(1_500).visible)
        val other = timing.onSelection(ReceiveOfferSelection("other", "pub2"))
        assertFalse(other.visible)
        assertNull(other.revealInMs)
        assertEquals(300L, note(routineWaiting(), 2_000).revealInMs)
    }

    @Test
    fun `a new payment after the previous one settled starts a new episode`() {
        note(paymentWaiting(), 0)
        note(ReceiveNote.None, 800)
        val next = note(paymentWaiting(), 5_000)
        assertFalse(next.visible)
        assertEquals(1_500L, next.revealInMs)
    }
}

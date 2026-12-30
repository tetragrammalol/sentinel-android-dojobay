package com.samourai.sentinel.ui.webview

import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.webview.FakeAnalysisApp.OTHER_KEY
import com.samourai.sentinel.ui.webview.FakeAnalysisApp.PUBLISHED_KEY
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * #904: which installed app counts as the real one, and what it gets.
 * Runs on the oldest supported Android, on the first one that reports
 * rotated signing keys, and on a recent one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 28, 34], application = Application::class)
class AnalysisAppTest {

    private val activities = LiveActivities()

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val txid = "0123456789abcdef".repeat(4)

    @After
    fun closeActivities() {
        activities.closeAll()
    }

    @Test
    fun `the link carries the bare txid to that one package`() {
        val link = AnalysisApp.link(txid)
        FakeAnalysisApp.assertOnlyLink(txid, link)
        assertEquals(0, link?.flags)
        FakeAnalysisApp.assertOnlyLink(txid, AnalysisApp.link(txid.uppercase()))
    }

    @Test
    fun `anything but a bare txid makes no link and starts nothing`() {
        FakeAnalysisApp.install(PUBLISHED_KEY)
        listOf(
            "",
            " $txid",
            txid.dropLast(1),
            "${txid}0",
            // How Sentinel stores one: the txid, then the wallet's id.
            "$txid-1f0c7f0e-2f43-4b57-9f0e-6a1f7c1d2b3a",
            "$txid?label=rent",
            "$txid/",
            "g".repeat(64),
            "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4",
            "xpub".padEnd(111, 'A'),
            "http://dojo.onion/v2",
        ).forEach { id ->
            assertNull(id, AnalysisApp.link(id))
            assertEquals(id, AnalysisApp.Status.UNAVAILABLE, target().status(id))
            assertEquals(id, AnalysisApp.Status.UNAVAILABLE, target().open(id))
        }
        assertNothingStarted()
    }

    @Test
    fun `a missing, disabled or older app is unavailable`() {
        assertEquals(AnalysisApp.Status.UNAVAILABLE, target().status(txid))
        assertEquals(AnalysisApp.Status.UNAVAILABLE, target().open(txid))

        FakeAnalysisApp.install(PUBLISHED_KEY, enabled = false)
        assertEquals(AnalysisApp.Status.UNAVAILABLE, target().status(txid))
        assertEquals(AnalysisApp.Status.UNAVAILABLE, target().open(txid))

        // Installed, but its manifest does not have the link.
        FakeAnalysisApp.install(PUBLISHED_KEY, takesLink = false)
        assertEquals(AnalysisApp.Status.UNAVAILABLE, target().status(txid))
        assertEquals(AnalysisApp.Status.UNAVAILABLE, target().open(txid))
        assertNothingStarted()
    }

    @Test
    fun `only the published key is trusted`() {
        FakeAnalysisApp.install(PUBLISHED_KEY)
        assertEquals(AnalysisApp.Status.READY, target().status(txid))

        FakeAnalysisApp.install(OTHER_KEY)
        assertEquals(AnalysisApp.Status.UNTRUSTED, target().status(txid))
        assertEquals(AnalysisApp.Status.UNTRUSTED, target().open(txid))

        // Several signers at once is not how the app is published.
        FakeAnalysisApp.install(PUBLISHED_KEY, OTHER_KEY)
        assertEquals(AnalysisApp.Status.UNTRUSTED, target().status(txid))
        assertEquals(AnalysisApp.Status.UNTRUSTED, target().open(txid))

        FakeAnalysisApp.install()
        assertEquals(AnalysisApp.Status.UNTRUSTED, target().status(txid))
        assertEquals(AnalysisApp.Status.UNTRUSTED, target().open(txid))
        assertNothingStarted()
    }

    @Test
    @Config(sdk = [28, 34])
    fun `a rotated key passes only when its history has the published one`() {
        FakeAnalysisApp.install(OTHER_KEY, history = listOf(PUBLISHED_KEY, OTHER_KEY))
        assertEquals(AnalysisApp.Status.READY, target().status(txid))
        assertEquals(AnalysisApp.Status.READY, target().open(txid))
        FakeAnalysisApp.assertOnlyLink(txid, shadowOf(app).nextStartedActivity)

        FakeAnalysisApp.install(OTHER_KEY, history = listOf(OTHER_KEY))
        assertEquals(AnalysisApp.Status.UNTRUSTED, target().status(txid))
        assertEquals(AnalysisApp.Status.UNTRUSTED, target().open(txid))
        assertNothingStarted()
    }

    @Test
    fun `the app is checked again when it is opened`() {
        FakeAnalysisApp.install(PUBLISHED_KEY)
        val target = target()
        assertEquals(AnalysisApp.Status.READY, target.status(txid))
        FakeAnalysisApp.install(OTHER_KEY)
        assertEquals(AnalysisApp.Status.UNTRUSTED, target.open(txid))
        assertNothingStarted()
    }

    @Test
    fun `the verified app is started once with only the link`() {
        FakeAnalysisApp.install(PUBLISHED_KEY)
        val activity = activities.track(Robolectric.buildActivity(Activity::class.java)).setup().get()
        assertEquals(AnalysisApp.Status.READY, target(activity).open(txid))
        val fromActivity = shadowOf(activity).nextStartedActivity
        FakeAnalysisApp.assertOnlyLink(txid, fromActivity)
        assertEquals(0, fromActivity.flags)
        assertNothingStarted()

        // Android refuses a start from any other context without this flag.
        assertEquals(AnalysisApp.Status.READY, target().open(txid))
        val fromApp = shadowOf(app).nextStartedActivity
        FakeAnalysisApp.assertOnlyLink(txid, fromApp)
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, fromApp.flags)
        assertNothingStarted()
    }

    @Test
    fun `a start Android refuses is unavailable, not a crash`() {
        FakeAnalysisApp.install(PUBLISHED_KEY)
        listOf(ActivityNotFoundException(), SecurityException()).forEach { failure ->
            val target = target(FakeAnalysisApp.FailingContext(app, failure))
            assertEquals(AnalysisApp.Status.READY, target.status(txid))
            assertEquals(AnalysisApp.Status.UNAVAILABLE, target.open(txid))
        }
    }

    @Test
    fun `by default only the certificate in the app's SIGNING file is trusted`() {
        assertEquals(
            setOf(
                "5E:B0:6F:BC:E6:F0:9B:4F:B3:98:B7:68:08:DD:80:DF:" +
                    "31:67:37:A0:CF:1D:7D:93:73:AF:EB:BD:33:AD:E3:6F",
            ),
            AnalysisApp.PUBLISHED_CERTIFICATES,
        )
        // SHA-256 of "abc" (FIPS 180-2), in the same form.
        assertEquals(
            "BA:78:16:BF:8F:01:CF:EA:41:41:40:DE:5D:AE:22:23:" +
                "B0:03:61:A3:96:17:7A:9C:B4:10:FF:61:F2:00:15:AD",
            AnalysisApp.fingerprint("abc".toByteArray()),
        )
        FakeAnalysisApp.install(PUBLISHED_KEY)
        assertEquals(AnalysisApp.Status.UNTRUSTED, AnalysisApp(app).status(txid))
        assertEquals(AnalysisApp.Status.UNTRUSTED, AnalysisApp(app).open(txid))
        assertNothingStarted()
    }

    private fun target(context: Context = app) = AnalysisApp(context, FakeAnalysisApp.CERTIFICATES)

    private fun assertNothingStarted() = assertNull(shadowOf(app).nextStartedActivity)
}

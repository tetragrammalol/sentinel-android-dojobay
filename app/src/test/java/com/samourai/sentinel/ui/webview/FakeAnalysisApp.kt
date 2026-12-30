package com.samourai.sentinel.ui.webview

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowPackageManager

/**
 * #904: something installed under the analysis app's package name, for
 * the tests of the handoff to it.
 */
internal object FakeAnalysisApp {

    /** Stands in for the published key; [CERTIFICATES] trusts only this one. */
    val PUBLISHED_KEY = Signature(byteArrayOf(1, 2, 3, 4))
    val OTHER_KEY = Signature(byteArrayOf(5, 6, 7, 8))
    val CERTIFICATES = setOf(AnalysisApp.fingerprint(PUBLISHED_KEY.toByteArray()))

    private val activity = ComponentName("exposed.ami.app", "exposed.ami.app.MainActivity")

    /**
     * Replaces whatever is installed. [history] is what Android 9+
     * reports for an app whose key was rotated: every key, oldest
     * first, the current one included.
     */
    fun install(
        vararg signers: Signature,
        history: List<Signature>? = null,
        enabled: Boolean = true,
        takesLink: Boolean = true,
    ) {
        val info = PackageInfo().apply {
            packageName = activity.packageName
            applicationInfo = ApplicationInfo().apply {
                packageName = activity.packageName
                this.enabled = enabled
            }
            @Suppress("DEPRECATION")
            signatures = arrayOf(*signers)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) sign(info, signers, history)
        packages().installPackage(info)
        packages().addActivityIfNotPresent(activity)
        packages().clearIntentFilterForActivity(activity)
        if (takesLink) {
            packages().addIntentFilterForActivity(
                activity,
                IntentFilter(Intent.ACTION_VIEW).apply {
                    addCategory(Intent.CATEGORY_DEFAULT)
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    addDataScheme("am-i-exposed")
                },
            )
        }
    }

    private fun sign(info: PackageInfo, signers: Array<out Signature>, history: List<Signature>?) {
        info.signingInfo = SigningInfo().also { signing ->
            shadowOf(signing).setSignatures(arrayOf(*signers))
            history?.let { shadowOf(signing).setPastSigningCertificates(it.toTypedArray()) }
        }
    }

    private fun packages(): ShadowPackageManager =
        shadowOf(ApplicationProvider.getApplicationContext<Application>().packageManager)

    /** The link to [txid] and nothing else: no extras, no clip, no other target. */
    fun assertOnlyLink(txid: String, sent: Intent?) {
        assertEquals(Intent.ACTION_VIEW, sent?.action)
        assertEquals("am-i-exposed://tx/$txid", sent?.dataString)
        assertEquals("exposed.ami.app", sent?.`package`)
        assertNull(sent?.extras)
        assertNull(sent?.clipData)
        assertNull(sent?.type)
        assertNull(sent?.categories)
        assertNull(sent?.component)
        assertNull(sent?.selector)
    }

    /** Verified and installed, but Android will not start it. */
    class FailingContext(base: Context, private val failure: RuntimeException) : ContextWrapper(base) {
        override fun startActivity(intent: Intent?) = throw failure
    }
}

package com.samourai.sentinel.ui

import android.app.Application
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.AtRestSealer
import com.samourai.sentinel.core.access.MemoryPinMaterialStore
import com.samourai.sentinel.core.access.PinVault
import com.samourai.sentinel.core.access.PrefsPinMaterialStore
import com.samourai.sentinel.data.db.PayloadCipher
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.views.LockScreenDialog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast
import java.io.File

/**
 * #790 on screen: the unlock warning while the PIN wrap is not keystore
 * sealed, and the lock screen kept when the PIN data is missing but the
 * payload files are encrypted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PinSealUiTest {

    private val activities = LiveActivities()
    private lateinit var app: Application
    private lateinit var prefs: PrefsUtil
    private val access = AccessFactory.getInstance(null)

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        app = ApplicationProvider.getApplicationContext()
        prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        prefs.scramblePin = false
        prefs.haptics = false
        clearAccess()
        startKoin {
            androidContext(app)
            modules(module { single { prefs } })
        }
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            prefs.pinHash = ""
            prefs.pinKeyMaterial = ""
            prefs.pinEnabled = false
            File(app.filesDir, "app_wallet").deleteRecursively()
            clearAccess()
            if (GlobalContext.getOrNull() != null) stopKoin()
        }
    }

    // Unlock warning

    @Test
    fun `unlock warns with the unsealed text while the wrap is not sealed`() {
        // Robolectric has no AndroidKeyStore, so the real path stores it unsealed.
        PinVault(prefs).enable(PIN)
        val store = PrefsPinMaterialStore(prefs)
        assertTrue(store.isWrapUnsealed())
        ShadowToast.reset()
        assertTrue(warnIfPinWrapUnsealed(app, store))
        assertEquals(app.getString(R.string.pin_unsealed_warning), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `unlock does not warn once the wrap is sealed or with no PIN`() {
        ShadowToast.reset()
        assertFalse(warnIfPinWrapUnsealed(app, MemoryPinMaterialStore()))
        val reversing = object : AtRestSealer {
            override val seals: Boolean = true
            override fun seal(plain: ByteArray): ByteArray = plain.reversedArray()
            override fun open(sealed: ByteArray): ByteArray = sealed.reversedArray()
        }
        val sealedStore = MemoryPinMaterialStore()
        PinVault(sealedStore, access, reversing).enable(PIN)
        assertTrue(sealedStore.isWrapSealed())
        assertFalse(warnIfPinWrapUnsealed(app, sealedStore))
        assertEquals(0, ShadowToast.shownToastCount())
        assertNull(ShadowToast.getLatestToast())
    }

    @Test
    fun `the unsealed warning says the seal is not retroactive and recommends a longer PIN`() {
        val text = app.getString(R.string.pin_unsealed_warning)
        assertTrue(text.contains("not sealed to this device"))
        assertTrue(text.contains("only protects it from then on"))
        assertTrue(text.contains("A longer PIN is recommended"))
        assertFalse(text.contains("\u2014"))
    }

    // Missing PIN data with encrypted payloads

    @Test
    fun `cleared PIN data with encrypted payloads still counts as a configured PIN`() {
        assertFalse(prefs.isPinConfigured())
        writeEncryptedPayload()
        assertTrue(prefs.hasEncryptedPayloads())
        assertTrue(prefs.isPinConfigured())
        // The backup export reflects over properties; the tripwire is not one.
        assertFalse(prefs.export().has("hasEncryptedPayloads"))
    }

    @Test
    fun `the lock screen stays and unlock names the missing PIN data`() {
        writeEncryptedPayload()
        val activity = launch()
        val pad = activity.supportFragmentManager
            .findFragmentByTag(MainActivity.TAG_UNLOCK_PIN) as LockScreenDialog?
        assertNotNull("the lock screen was skipped", pad?.view)
        assertFalse(activity.isFinishing)

        ShadowToast.reset()
        activity.supportFragmentManager.setFragmentResult(
            MainActivity.REQUEST_KEY_UNLOCK_PIN,
            bundleOf(LockScreenDialog.RESULT_PIN to "12345"),
        )
        val prompt = pad!!.requireView().findViewById<TextView>(R.id.lockScreenText)
        waitUntil { prompt.text.toString() == PinVault.PIN_DATA_MISSING }
        assertEquals(PinVault.PIN_DATA_MISSING, ShadowToast.getTextOfLatestToast())
        assertFalse(activity.isFinishing)
        assertTrue(access.dataKey == null)
        assertTrue(access.isPinProtected)
    }

    private fun writeEncryptedPayload() {
        val dir = File(app.filesDir, "app_wallet").also { it.mkdirs() }
        File(dir, "collections.payload").writeText(PayloadCipher.PREFIX + "c3ludGhldGljIGNpcGhlcnRleHQ=")
    }

    private fun launch(): MainActivity {
        val controller = activities.track(Robolectric.buildActivity(MainActivity::class.java))
        controller.get().setTheme(R.style.AppThemeV3)
        val activity = controller.setup().get()
        ShadowLooper.idleMainLooper()
        return activity
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("timed out")
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }
    }

    private fun clearAccess() {
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
        access.setIsLoggedIn(false)
    }

    private companion object {
        const val PIN = "19283"
    }
}

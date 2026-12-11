package com.samourai.sentinel.ui.settings

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.MemorySealMarker
import com.samourai.sentinel.data.db.PayloadCipher
import com.samourai.sentinel.data.db.appWalletPayloads
import com.samourai.sentinel.ui.utils.PrefsUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * #790: the wipe behind Settings > Erase and the lock screen's erase
 * action. It must clear the keystore seal marker: a marker left behind
 * makes the first unsealed PIN after an erase read as a written-back wrap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WalletEraseTest {

    private lateinit var app: Application
    private lateinit var prefs: PrefsUtil
    private val access = AccessFactory.getInstance(null)

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        prefs = PrefsUtil(app)
    }

    @After
    fun tearDown() {
        File(app.filesDir, "app_wallet").deleteRecursively()
        prefs.pinKeyMaterial = ""
        prefs.pinHash = ""
        prefs.pinEnabled = false
        access.clearDataKey()
        access.pin = null
        access.setPinProtected(false)
    }

    @Test
    fun eraseClearsTheSealMarkerTheEncryptedFilesAndThePinData() {
        val records = appWalletPayloads(app.filesDir)
        records.forEach { record ->
            record.file.parentFile!!.mkdirs()
            record.file.writeText(PayloadCipher.PREFIX + "c3ludGhldGlj")
            File(record.file.path + ".bak").writeText(PayloadCipher.PREFIX + "c3ludGhldGlj")
        }
        prefs.pinKeyMaterial = "{\"synthetic\":true}"
        prefs.pinEnabled = true
        access.setPinProtected(true)
        val marker = MemorySealMarker().also { it.set() }
        val events = ArrayList<String>()

        eraseWalletData(
            payloadFilesDir = app.filesDir,
            noBackupDir = app.noBackupFilesDir,
            prefsUtil = prefs,
            eraseStoredRows = { events += "rows" },
            erasePayloadFiles = { eraseWalletPayloadFiles(app.filesDir) },
            clearDojo = { events += "dojo" },
            resetCollections = {
                // reset() persists, so by now nothing encrypted may be left
                // and the PIN state must already be cleared.
                events += "reset"
                assertFalse(marker.isSet())
                assertFalse(access.isPinProtected)
                assertTrue(prefs.pinKeyMaterial.isNullOrBlank())
                assertFalse(prefs.hasEncryptedPayloads())
            },
            marker = marker,
        )

        assertEquals(listOf("rows", "dojo", "reset"), events)
        assertFalse("the seal marker must be cleared", marker.isSet())
        records.forEach {
            assertFalse(it.file.exists())
            assertFalse(File(it.file.path + ".bak").exists())
        }
        assertTrue(prefs.pinKeyMaterial.isNullOrBlank())
        assertFalse(prefs.isPinConfigured())
        assertFalse(access.isPinProtected)
    }
}

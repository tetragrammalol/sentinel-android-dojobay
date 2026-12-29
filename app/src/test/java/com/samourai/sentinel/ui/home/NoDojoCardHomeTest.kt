package com.samourai.sentinel.ui.home

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.db.SentinelRoomDb
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.ExchangeRateRepository
import com.samourai.sentinel.data.repository.FeeRepository
import com.samourai.sentinel.data.repository.LabelRepository
import com.samourai.sentinel.data.repository.TransactionsRepository
import com.samourai.sentinel.test.LiveActivities
import com.samourai.sentinel.ui.dojo.DojoConfigureBottomSheet
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.views.ConfirmBottomSheet
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.Executor

/**
 * #223: Home shows a quiet "No Dojo connected" card with "Connect a Dojo"
 * while no Dojo is paired after setup has started. It stays hidden while
 * the first-run choice or the Dojo setup sheet is up, and goes away once
 * a Dojo is paired.
 *
 * With DOJO_223_SHOTS_DIR set, Home with the card is saved as a PNG.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoDojoCardHomeTest {

    private val activities = LiveActivities()
    private lateinit var prefs: PrefsUtil
    private lateinit var access: AccessFactory
    private lateinit var db: SentinelRoomDb
    private var savedAdmitted = false
    private var homeController: ActivityController<HomeActivity>? = null

    @Before
    fun setUp() {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val app = ApplicationProvider.getApplicationContext<Application>()
        access = AccessFactory.getInstance(app)
        savedAdmitted = access.isSessionAdmitted
        AccessFactory.resetProcessStateForTest()
        setAdmitted(true)
        access.updatePin()
        prefs = PrefsUtil(app)
        prefs.pinHash = ""
        prefs.pinKeyMaterial = ""
        prefs.pinEnabled = false
        prefs.hideAsTasks = false
        prefs.enableTor = false
        prefs.firstRun = false
        prefs.notificationPromptDone = true
        prefs.apiEndPoint = null
        prefs.apiEndPointTor = null
        val direct = Executor { it.run() }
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
                    single { CollectionRepository() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                    single { ApiService() }
                    single { db }
                    single { db.txDao() }
                    single { db.utxoDao() }
                    single { db.utxoLabelDao() }
                    single { db.labelEntryDao() }
                    single { db.txEntropyDao() }
                    single { LabelRepository() }
                    single { FeeRepository() }
                    single { ExchangeRateRepository() }
                    single { TransactionsRepository() }
                },
            )
        }
    }

    @After
    fun tearDown() {
        try {
            activities.closeAll()
        } finally {
            AccessFactory.resetProcessStateForTest()
            if (this::db.isInitialized) db.close()
            if (GlobalContext.getOrNull() != null) stopKoin()
            setAdmitted(savedAdmitted)
        }
    }

    private fun setAdmitted(value: Boolean) {
        val field = AccessFactory::class.java.getDeclaredField("sessionAdmitted")
        field.isAccessible = true
        field.setBoolean(null, value)
    }

    private fun settle() {
        val shadow = shadowOf(Looper.getMainLooper())
        repeat(5) { shadow.idle() }
        shadow.idleFor(java.time.Duration.ofSeconds(1))
    }

    private fun launchHome(): HomeActivity {
        val controller = activities.track(Robolectric.buildActivity(HomeActivity::class.java))
        homeController = controller
        controller.setup()
        settle()
        return controller.get()
    }

    private fun card(home: HomeActivity): View = home.findViewById(R.id.noDojoCard)

    private fun shot(home: HomeActivity, name: String) {
        val dir = System.getenv("DOJO_223_SHOTS_DIR")?.let { File(it).apply { mkdirs() } } ?: return
        val decor = home.window.decorView
        if (decor.width <= 0 || decor.height <= 0) return
        val bmp = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        decor.draw(Canvas(bmp))
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun `the card stays hidden while the Dojo setup sheet is up, and shows once it is dismissed`() {
        val home = launchHome()
        val sheet = home.supportFragmentManager.findFragmentByTag("home_dojo_setup_sheet")
        assertNotNull("setup opens the Dojo sheet while no Dojo is paired", sheet)
        assertEquals(View.GONE, card(home).visibility)

        (sheet as DojoConfigureBottomSheet).dismiss()
        settle()
        assertEquals(View.VISIBLE, card(home).visibility)
        assertEquals(
            "No Dojo connected",
            home.findViewById<android.widget.TextView>(R.id.noDojoCardText).text.toString(),
        )
        shot(home, "04-home-no-dojo-card")
    }

    @Test
    fun `Connect a Dojo reopens the setup sheet and hides the card`() {
        val home = launchHome()
        (home.supportFragmentManager.findFragmentByTag("home_dojo_setup_sheet") as DojoConfigureBottomSheet).dismiss()
        settle()
        assertEquals(View.VISIBLE, card(home).visibility)
        home.findViewById<View>(R.id.noDojoCardConnect).performClick()
        settle()
        val sheet = home.supportFragmentManager.findFragmentByTag("home_dojo_setup_sheet")
        assertTrue(sheet is DojoConfigureBottomSheet && sheet.dialog?.isShowing == true)
        assertEquals(View.GONE, card(home).visibility)
    }

    @Test
    fun `the card is hidden once a Dojo is paired`() {
        prefs.apiEndPoint = "http://example.onion"
        prefs.apiEndPointTor = "http://example.onion"
        val home = launchHome()
        assertEquals(View.GONE, card(home).visibility)
    }

    @Test
    fun `the card does not show over the first-run choice`() {
        prefs.firstRun = true
        val home = launchHome()
        val choice = home.supportFragmentManager.fragments.filterIsInstance<ConfirmBottomSheet>()
        // Sideloaded builds show the restore-vs-new choice on first run.
        if (choice.isNotEmpty()) {
            assertEquals(View.GONE, card(home).visibility)
        }
        assertEquals(View.GONE, card(home).visibility)
    }
}

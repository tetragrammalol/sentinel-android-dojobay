package com.samourai.sentinel.api

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.core.DojoReportedVersion
import com.samourai.sentinel.data.db.SentinelCollectionStore
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.ui.dojo.DojoUtility
import com.samourai.sentinel.ui.utils.PrefsUtil
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.java.KoinJavaComponent
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetAddress

/**
 * #709: an /auth/refresh or /auth/login answer that is still in flight
 * when the user unpairs must not persist the previous Dojo's
 * credentials. The window is the one DojoVersionHeaderTest pins for the
 * reported version: the request left under one pairing, clearDojo() or
 * a re-pair ran before the answer landed, and the pairing recheck
 * (DojoReportedVersion.withPairingCurrent, the same lock observe()
 * already takes) drops it. Placeholder values only; the answer bodies
 * are synthetic tokens.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DojoAuthUnpairWindowTest {

    private lateinit var server: MockWebServer
    private lateinit var prefs: PrefsUtil
    private lateinit var api: ApiService
    private lateinit var dojo: DojoUtility

    private val REFRESH = "refresh-window"
    private val API_KEY = "synthetic-node-key"

    private fun authBody(refresh: String?): String =
        if (refresh == null) """{"authorizations":{"access_token":"access-late"}}"""
        else """{"authorizations":{"access_token":"access-late","refresh_token":"$refresh"}}"""

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        GlobalContext.getOrNull()?.let { stopKoin() }
        val app = ApplicationProvider.getApplicationContext<Application>()
        prefs = PrefsUtil(app)
        prefs.testnet = false
        prefs.enableTor = false
        prefs.apiEndPoint = server.url("/v2").toString()
        prefs.authorization = ""
        prefs.refreshToken = ""
        startKoin {
            androidContext(app)
            modules(
                module {
                    single { prefs }
                    single { CollectionRepository() }
                    single { ApiService() }
                    single { SentinelCollectionStore() }
                    single { DojoUtility() }
                }
            )
        }
        api = KoinJavaComponent.get(ApiService::class.java)
        dojo = KoinJavaComponent.get(DojoUtility::class.java)
        DojoReportedVersion.clear(prefs)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        DojoReportedVersion.clear(prefs)
        GlobalContext.getOrNull()?.let { stopKoin() }
        server.shutdown()
    }

    /**
     * One /auth/refresh whose answer is held until [duringCall] has
     * run, so the unpair or re-pair lands inside the request's flight.
     */
    private fun refreshWhile(body: String, duringCall: () -> Unit) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                duringCall()
                return MockResponse().setResponseCode(200).setBody(body)
            }
        }
        runBlocking { api.refreshDojoAuth() }
    }

    @Test
    fun `an in-flight refresh answer after clearDojo writes no tokens`() {
        prefs.refreshToken = REFRESH
        // The answer returns while the unpair runs; it must be dropped.
        refreshWhile(authBody(REFRESH)) {
            dojo.clearDojo()
        }
        assertEquals("", prefs.authorization)
        assertEquals("", prefs.refreshToken)
        assertNull(prefs.apiEndPoint)
    }

    @Test
    fun `a same-pairing refresh answer still writes`() {
        prefs.refreshToken = REFRESH
        refreshWhile(authBody(REFRESH)) { }
        assertEquals("access-late", prefs.authorization)
        assertEquals(REFRESH, prefs.refreshToken)
    }

    @Test
    fun `an in-flight refresh answer after a re-pair writes nothing of the old Dojo`() {
        prefs.authorization = "access-old"
        prefs.refreshToken = "refresh-old"
        val oldGeneration = DojoReportedVersion.pairingGeneration()
        // A re-pair (not an unpair) bumps the generation inside the old
        // Dojo's flight; its late answer targets the previous pairing
        // and is dropped. The tokens the old pairing had stay as they
        // were: the new pairing's own login writes them on its commit.
        refreshWhile(authBody("refresh-rotated")) {
            DojoReportedVersion.setFromPairingLogin(prefs, "1.29.3")
        }
        assertEquals(oldGeneration + 1, DojoReportedVersion.pairingGeneration())
        assertEquals("access-old", prefs.authorization)
        assertEquals("refresh-old", prefs.refreshToken)
        assertEquals("1.29.3", prefs.dojoReportedVersion)
    }

    @Test
    fun `the fallback login answer after clearDojo writes no tokens`() {
        // No refresh token: performDojoRefresh falls back to /auth/login
        // with the API key, and the answer lands inside the unpair. The
        // payload cannot be stored here (the URL is not an onion), so
        // the key goes straight onto the field, the same reflection
        // DojoVersionHeaderTest uses for payloads: no store write.
        val keyField = DojoUtility::class.java.getDeclaredField("apiKey")
        keyField.isAccessible = true
        keyField.set(dojo, API_KEY)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                dojo.clearDojo()
                return MockResponse().setResponseCode(200).setBody(authBody(null))
            }
        }
        // The login answered 200, so the refresh reports success; what
        // the window drops is the credential write, not the status.
        runBlocking { api.refreshDojoAuth() }
        assertEquals("", prefs.authorization)
        assertEquals("", prefs.refreshToken)
        assertNull(prefs.apiEndPoint)
    }
}
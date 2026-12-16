package com.samourai.sentinel.service

import com.samourai.sentinel.api.TokenAuthenticator
import com.samourai.sentinel.helpers.fromJSON
import com.samourai.sentinel.ui.dojo.DojoPairing
import com.samourai.sentinel.ui.dojo.isAcceptableDojoPairingUrl
import com.samourai.sentinel.ui.dojo.validateDojoPairingPayload
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * #809. The push socket must use the same host and port as the
 * configured Dojo, and the Dojo token stays off a socket whose origin
 * does not match. Hosts here are synthetic.
 */
class DojoPushUrlTest {

    @After
    fun clearNotice() {
        DojoPushNotices.clear()
    }

    @Test
    fun `custom port is kept for onion http and clearnet https`() {
        assertSocket(
            "http://synthetic.onion:8080/v2",
            "ws://synthetic.onion:8080/v2/inv",
        )
        assertSocket(
            "https://dojo.example:8443/v2",
            "wss://dojo.example:8443/v2/inv",
        )
        assertSocket(
            "https://synthetic.onion:8443/test/v2",
            "wss://synthetic.onion:8443/test/v2/inv",
        )
        assertSocket(
            "http://dojo.example:8080/v2",
            "ws://dojo.example:8080/v2/inv",
        )
    }

    @Test
    fun `absent or default port is omitted`() {
        assertSocket("http://synthetic.onion/v2", "ws://synthetic.onion/v2/inv")
        assertSocket("http://synthetic.onion:80/v2", "ws://synthetic.onion/v2/inv")
        assertSocket("https://dojo.example/v2", "wss://dojo.example/v2/inv")
        assertSocket("https://dojo.example:443/v2", "wss://dojo.example/v2/inv")
        assertSocket("https://synthetic.onion", "wss://synthetic.onion/inv")
        assertSocket("http://dojo.example", "ws://dojo.example/inv")
        for (socket in listOf(
            dojoPushSocketUrl("https://dojo.example/v2")!!,
            dojoPushSocketUrl("https://dojo.example:443/v2")!!,
            dojoPushSocketUrl("http://synthetic.onion/v2")!!,
            dojoPushSocketUrl("http://synthetic.onion:80/v2")!!,
        )) {
            assertFalse(socket, socket.contains(":443"))
            assertFalse(socket, socket.contains(":80"))
        }
    }

    @Test
    fun `path prefix gets inv once without a doubled slash`() {
        assertSocket(
            "https://dojo.example/node/v2",
            "wss://dojo.example/node/v2/inv",
        )
        assertSocket(
            "http://synthetic.onion:8080/test/v2/",
            "ws://synthetic.onion:8080/test/v2/inv",
        )
        assertSocket(
            "https://dojo.example/v2/",
            "wss://dojo.example/v2/inv",
        )
        assertSocket("http://synthetic.onion:8080/", "ws://synthetic.onion:8080/inv")
        val socket = dojoPushSocketUrl("http://synthetic.onion:8080/test/v2/")!!
        assertFalse(socket.contains("//inv"))
        assertFalse(socket.contains("/inv/inv"))
        assertEquals("/test/v2/inv", dojoPushComparableUrl(socket)!!.encodedPath)
    }

    @Test
    fun `user info and query are not copied onto the socket`() {
        val socket = dojoPushSocketUrl(
            "https://user:synthetic-secret@dojo.example/v2?at=synthetic-query",
        )!!
        assertEquals("wss://dojo.example/v2/inv", socket)
        val comparable = dojoPushComparableUrl(socket)!!
        assertEquals("", comparable.username)
        assertEquals("", comparable.password)
        assertNull(comparable.query)
        assertTrue(dojoPushOriginMatches("https://dojo.example/v2", socket))
    }

    @Test
    fun `ipv6 keeps a custom port and brackets`() {
        assertSocket(
            "https://[2001:db8::1]:8443/v2",
            "wss://[2001:db8::1]:8443/v2/inv",
        )
        assertSocket(
            "http://[2001:db8::1]/v2",
            "ws://[2001:db8::1]/v2/inv",
        )
    }

    @Test
    fun `pairing payload with a custom port agrees on host and port`() {
        val onion = "http://synthetic.onion:8080/test/v2"
        val clearnet = "https://dojo.example:8443/node/v2"
        for (url in listOf(onion, clearnet)) {
            val raw = """{"pairing":{"type":"dojo.api","apikey":"synthetic-apikey","url":"$url"}}"""
            assertTrue(validateDojoPairingPayload(raw))
            val rest = fromJSON<DojoPairing>(raw)!!.pairing!!.url!!
            assertEquals(url, rest)
            val socket = dojoPushSocketUrl(rest)!!
            val restUrl = rest.toHttpUrl()
            val socketUrl = dojoPushComparableUrl(socket)!!
            assertEquals(restUrl.host, socketUrl.host)
            assertEquals(restUrl.port, socketUrl.port)
            assertEquals(restUrl.scheme, socketUrl.scheme)
        }
        assertTrue(isAcceptableDojoPairingUrl(onion))
        assertTrue(isAcceptableDojoPairingUrl(clearnet))
        assertTrue(isAcceptableDojoPairingUrl("https://dojo.example:443/v2"))
        assertFalse(isAcceptableDojoPairingUrl("http://dojo.example:8080/v2"))
    }

    @Test
    fun `origin match follows scheme host and effective port`() {
        assertTrue(
            dojoPushOriginMatches(
                "http://synthetic.onion:8080/v2",
                "ws://synthetic.onion:8080/test/v2/inv",
            ),
        )
        assertTrue(
            dojoPushOriginMatches(
                "https://dojo.example/v2",
                "wss://dojo.example/v2/inv",
            ),
        )
        assertTrue(
            dojoPushOriginMatches(
                "https://Dojo.Example:443/v2",
                "wss://dojo.example/v2/inv",
            ),
        )
        assertFalse(
            dojoPushOriginMatches(
                "http://synthetic.onion:8080/v2",
                "ws://synthetic.onion/v2/inv",
            ),
        )
        assertFalse(
            dojoPushOriginMatches(
                "https://dojo.example:8443/v2",
                "wss://dojo.example/v2/inv",
            ),
        )
        assertFalse(
            dojoPushOriginMatches(
                "https://dojo.example/v2",
                "ws://dojo.example/v2/inv",
            ),
        )
        assertFalse(
            dojoPushOriginMatches(
                "http://synthetic.onion:8080/v2",
                "ws://other.example:8080/v2/inv",
            ),
        )
        assertFalse(dojoPushOriginMatches(null as String?, "wss://dojo.example/v2/inv"))
        assertFalse(dojoPushOriginMatches("https://dojo.example/v2", "not a url"))
        assertFalse(dojoPushOriginMatches("", "wss://dojo.example/inv"))
    }

    @Test
    fun `origin match agrees with the Dojo credential gate`() {
        val samples = listOf(
            "http://dojo.example:8080/v2" to "http://dojo.example:8080/tx",
            "https://dojo.example/v2" to "https://dojo.example:443/wallet",
            "http://synthetic.onion:8080/v2" to "http://synthetic.onion:9090/",
            "https://dojo.example/v2" to "http://dojo.example/v2",
            "https://Dojo.Example/v2" to "https://dojo.example/x",
        )
        for ((configured, target) in samples) {
            val left = configured.toHttpUrl()
            val right = target.toHttpUrl()
            assertEquals(
                TokenAuthenticator.isDojoTarget(configured, right),
                dojoPushOriginMatches(left, right),
            )
        }
    }

    @Test
    fun `token is omitted when the socket origin does not match`() {
        val token = "synthetic-push-token"
        val api = "http://synthetic.onion:8080/v2".toHttpUrl()
        val droppedPort = "ws://synthetic.onion/v2/inv"
        assertFalse(dojoPushOriginMatches(api, droppedPort))
        val withheld = dojoPushFrame(
            op = "addr_sub",
            address = "addr-synthetic",
            token = token,
            dojoEnabled = true,
            originMatches = false,
        )
        assertFalse(withheld.has("at"))
        assertFalse(withheld.toString().contains(token))
        assertEquals("addr-synthetic", withheld.getString("addr"))

        val matched = dojoPushFrame(
            op = "addr_sub",
            address = "addr-synthetic",
            token = token,
            dojoEnabled = true,
            originMatches = true,
        )
        assertEquals(token, matched.getString("at"))

        val disabled = dojoPushFrame(
            op = "blocks_sub",
            address = null,
            token = token,
            dojoEnabled = false,
            originMatches = true,
        )
        assertFalse(disabled.has("at"))

        val blank = dojoPushFrame(
            op = "blocks_sub",
            address = null,
            token = "  ",
            dojoEnabled = true,
            originMatches = true,
        )
        assertFalse(blank.has("at"))
    }

    @Test
    fun `connection uses the configured port`() {
        val messages = ArrayBlockingQueue<String>(2)
        val server = MockWebServer()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                messages.offer(text)
            }
        }))
        server.start()
        val client = OkHttpClient()
        var socket: WebSocket? = null
        try {
            assertNotEquals(80, server.port)
            assertNotEquals(443, server.port)
            val api = server.url("/v2")
            val legacy = "ws://${api.host}/" + api.pathSegments.joinToString("/") + "/inv"
            assertFalse(legacy.contains(":${server.port}"))
            val socketUrl = dojoPushSocketUrl(api)
            assertTrue(dojoPushOriginMatches(api, socketUrl))
            assertFalse(dojoPushOriginMatches(api, legacy))
            assertTrue(socketUrl.contains(":${server.port}/v2/inv"))

            val opened = CountDownLatch(1)
            socket = client.newWebSocket(
                Request.Builder().url(socketUrl).build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        val requestUrl = webSocket.request().url
                        assertEquals(server.port, requestUrl.port)
                        val token = "synthetic-push-token"
                        val matches = dojoPushOriginMatches(api, requestUrl)
                        val frame = dojoPushFrame(
                            op = "addr_sub",
                            address = "addr-synthetic",
                            token = token,
                            dojoEnabled = true,
                            originMatches = matches,
                        )
                        if (matches) {
                            assertTrue(frame.has("at"))
                            webSocket.send(frame.toString())
                        }
                        opened.countDown()
                    }
                },
            )
            val recorded = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            assertEquals(server.port, recorded.requestUrl!!.port)
            assertEquals("/v2/inv", recorded.path)
            assertNull(recorded.requestUrl!!.query)
            assertNull(recorded.getHeader("Authorization"))
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            val text = messages.poll(5, TimeUnit.SECONDS)
            assertNotNull(text)
            assertTrue(text!!.contains("\"at\""))
            assertTrue(text.contains("synthetic-push-token"))
        } finally {
            socket?.cancel()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            server.shutdown()
        }
    }

    @Test
    fun `token is not sent when the connected socket origin does not match`() {
        val messages = ArrayBlockingQueue<String>(2)
        val server = MockWebServer()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                messages.offer(text)
            }
        }))
        server.start()
        val client = OkHttpClient()
        var socket: WebSocket? = null
        try {
            val api = server.url("/v2")
            val socketUrl = dojoPushSocketUrl(api)
            val otherPort = if (server.port == 8080) 8081 else 8080
            val other = api.newBuilder().port(otherPort).build()
            assertFalse(dojoPushOriginMatches(other, socketUrl))

            val opened = CountDownLatch(1)
            socket = client.newWebSocket(
                Request.Builder().url(socketUrl).build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        val token = "synthetic-push-token"
                        val matches = dojoPushOriginMatches(other, webSocket.request().url)
                        val frame = dojoPushFrame(
                            op = "addr_sub",
                            address = "addr-synthetic",
                            token = token,
                            dojoEnabled = true,
                            originMatches = matches,
                        )
                        assertFalse(frame.has("at"))
                        if (matches) {
                            webSocket.send(frame.toString())
                        }
                        opened.countDown()
                    }
                },
            )
            val recorded = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            assertEquals(server.port, recorded.requestUrl!!.port)
            assertNotEquals(otherPort, recorded.requestUrl!!.port)
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            assertNull(messages.poll(1, TimeUnit.SECONDS))
        } finally {
            socket?.cancel()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            server.shutdown()
        }
    }

    @Test
    fun `mismatch notice is one fixed lead and does not repeat`() {
        assertTrue(DojoPushNotices.LEAD.contains("Dojo push connection"))
        assertTrue(DojoPushNotices.LOG.contains("Dojo push connection"))
        for (text in listOf(DojoPushNotices.LEAD, DojoPushNotices.LOG)) {
            assertFalse(text.contains("http"))
            assertFalse(text.contains("://"))
            assertFalse(text.contains(".onion"))
            assertFalse(text.contains("xpub"))
            assertFalse(text.contains("synthetic"))
        }
        val seen = mutableListOf<String?>()
        val listener: (String?) -> Unit = { seen.add(it) }
        DojoPushNotices.addListener(listener)
        try {
            assertTrue(DojoPushNotices.reportMismatch())
            assertFalse(DojoPushNotices.reportMismatch())
            assertEquals(listOf(null, DojoPushNotices.LEAD), seen)
            DojoPushNotices.clear()
            assertNull(seen.last())
            assertNull(DojoPushNotices.current)
            assertTrue(DojoPushNotices.reportMismatch())
            assertEquals(DojoPushNotices.LEAD, seen.last())
        } finally {
            DojoPushNotices.removeListener(listener)
            DojoPushNotices.clear()
        }
    }

    @Test
    fun `handler builds the socket from the parsed endpoint and home shows only the lead`() {
        val ws = source("service/WebSocketHandler.kt")
        assertTrue(ws.contains("dojoPushSocketUrl(apiEndPoint)"))
        assertTrue(ws.contains("dojoPushOriginMatches(apiEndPoint, webSocketEndPoint)"))
        assertTrue(ws.contains("dojoPushFrame("))
        assertTrue(ws.contains("DojoPushNotices.LOG"))
        assertFalse(ws.contains("apiEndPoint.host +"))
        assertFalse(ws.contains("pathSegments.joinToString"))
        assertFalse(ws.contains("put(\"at\""))
        val connect = ws.substringAfter("fun connect(reason: String = \"external\"): Job?")
            .substringBefore("synchronized(socketMutex)")
        assertTrue(connect.contains("torGateRequired && !torReady"))
        assertEquals(1, Regex("SentinelTorManager\\.getTorState\\(\\)").findAll(connect).count())

        val home = source("ui/home/HomeActivity.kt")
        val render = home.substringAfter("fun renderPushNotice")
            .substringBefore("fun connectSocket")
        assertTrue(render.contains("DojoPushNotices.LEAD"))
        assertFalse(render.contains("http"))
        assertFalse(render.contains(".onion"))
        assertFalse(render.contains("put(\"at\""))
    }

    private fun assertSocket(api: String, expected: String) {
        val socket = dojoPushSocketUrl(api)
        assertEquals(expected, socket)
        val apiUrl = api.toHttpUrl()
        val comparable = dojoPushComparableUrl(socket!!)!!
        assertEquals(apiUrl.host, comparable.host)
        assertEquals(apiUrl.port, comparable.port)
        assertEquals(apiUrl.scheme, comparable.scheme)
        assertTrue(dojoPushOriginMatches(apiUrl, socket))
        assertTrue(comparable.encodedPath.endsWith("/inv"))
        assertFalse(comparable.encodedPath.contains("//"))
        assertFalse(socket.contains("//inv"))
    }

    private fun source(path: String): String {
        val file = listOf(
            File("src/main/java/com/samourai/sentinel/$path"),
            File("app/src/main/java/com/samourai/sentinel/$path"),
        ).first { it.isFile }
        return file.readText()
    }
}

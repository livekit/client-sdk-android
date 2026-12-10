/*
 * Copyright 2026 LiveKit, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.livekit.android.room.util

import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ConnectionWarmerTest {

    private val server = MockWebServer()

    /** The address protocols of each HEAD's connection. WebSocket calls skip network interceptors. */
    private val headProtocols = mutableListOf<List<Protocol>>()
    private val client = OkHttpClient.Builder()
        .addNetworkInterceptor { chain ->
            headProtocols += chain.connection()!!.route().address.protocols
            chain.proceed(chain.request())
        }
        .build()

    @After
    fun tearDown() = server.shutdown()

    private fun openWebSocket(client: OkHttpClient = this.client) {
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
        val opened = CountDownLatch(1)
        val ws = client.newWebSocket(
            Request.Builder().url(server.url("/rtc").toString().replaceFirst("http", "ws")).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) = opened.countDown()
            },
        )
        assertTrue("WebSocket did not open within 5 seconds", opened.await(5, TimeUnit.SECONDS))
        ws.cancel()
    }

    @Test
    fun webSocketReusesTheWarmedConnection() = runBlocking {
        server.enqueue(MockResponse())
        OkHttpConnectionWarmer(client).fetch(server.url("/").toString().replaceFirst("http", "ws"))
        openWebSocket()

        assertEquals("HEAD", server.takeRequest().method)
        // The sequence number counts requests on one connection: 1 means the warmed one was reused.
        assertEquals(1, server.takeRequest().sequenceNumber)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun webSocketOpensItsOwnConnectionWhenTheWarmedOneIsClosed() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_END))
        OkHttpConnectionWarmer(client).fetch(server.url("/").toString())
        openWebSocket()

        assertEquals(listOf(listOf(Protocol.HTTP_1_1)), headProtocols)
        assertEquals("HEAD", server.takeRequest().method)
        assertEquals(0, server.takeRequest().sequenceNumber)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun clientWithoutRetriesKeepsItsOwnProtocolsForTheWarmUp() = runBlocking {
        val noRetries = client.newBuilder().retryOnConnectionFailure(false).build()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_END))
        OkHttpConnectionWarmer(noRetries).fetch(server.url("/").toString())
        // A stale warm connection with the WebSocket's address would fail this upgrade.
        openWebSocket(noRetries)

        assertEquals(listOf(client.protocols), headProtocols)
        assertEquals("HEAD", server.takeRequest().method)
        assertEquals(0, server.takeRequest().sequenceNumber)
    }

    @Test
    fun clientSubclassStillMakesTheWarmUpCall() = runBlocking {
        var calls = 0
        val subclass = object : OkHttpClient() {
            override fun newCall(request: Request): Call {
                calls++
                return super.newCall(request)
            }
        }
        server.enqueue(MockResponse())
        OkHttpConnectionWarmer(subclass).fetch(server.url("/").toString())

        assertEquals(1, calls)
    }

    @Test
    fun http2OnlyClientKeepsHttp2ForTheWarmUp() = runBlocking {
        server.protocols = listOf(Protocol.H2_PRIOR_KNOWLEDGE)
        val http2Only = client.newBuilder().protocols(listOf(Protocol.H2_PRIOR_KNOWLEDGE)).build()
        server.enqueue(MockResponse())
        OkHttpConnectionWarmer(http2Only).fetch(server.url("/").toString())

        assertEquals(listOf(listOf(Protocol.H2_PRIOR_KNOWLEDGE)), headProtocols)
    }
}

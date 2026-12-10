/*
 * Copyright 2023-2026 LiveKit, Inc.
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

package io.livekit.android.test

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.protobuf.MessageLite
import io.livekit.android.ConnectOptions
import io.livekit.android.room.RTCEngine
import io.livekit.android.room.Room
import io.livekit.android.room.SignalClient
import io.livekit.android.room.util.SignalUrlBuilder
import io.livekit.android.test.mock.MockDataChannel
import io.livekit.android.test.mock.MockPeerConnection
import io.livekit.android.test.mock.MockWebSocketFactory
import io.livekit.android.test.mock.TestData
import io.livekit.android.test.mock.dagger.DaggerTestLiveKitComponent
import io.livekit.android.test.mock.dagger.TestCoroutinesModule
import io.livekit.android.test.mock.dagger.TestLiveKitComponent
import io.livekit.android.test.mock.room.datatrack.MockLocalDataTrackManagerFactory
import io.livekit.android.test.mock.room.datatrack.MockRemoteDataTrackManagerFactory
import io.livekit.android.test.util.toPBByteString
import io.livekit.android.util.flow
import io.livekit.android.util.toOkioByteString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import livekit.LivekitRtc
import livekit.org.webrtc.PeerConnection
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okio.ByteString
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RobolectricTestRunner
import java.util.Base64
import java.util.zip.GZIPInputStream

/**
 * Base class for tests of [Room] against a mocked signal connection and mocked peer connections.
 *
 * A subclass run with [ParameterizedRobolectricTestRunner] that passes its constructor argument
 * on as [singlePeerConnection] is run once with each of [peerConnectionModes]:
 *
 * ```
 * @RunWith(ParameterizedRobolectricTestRunner::class)
 * class MyTest(singlePeerConnection: Boolean) : MockE2ETest(singlePeerConnection)
 * ```
 *
 * @param singlePeerConnection whether [connect] joins with a single peer connection, or with one
 * publisher and one subscriber.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
abstract class MockE2ETest(
    val singlePeerConnection: Boolean = false,
) : BaseTest() {

    companion object {
        /**
         * The values of [singlePeerConnection] to run a parameterized subclass with.
         */
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "singlePeerConnection={0}")
        fun peerConnectionModes() = listOf(false, true)

        private const val NEGOTIATION_DEBOUNCE_MS = 20L
    }

    lateinit var component: TestLiveKitComponent
    lateinit var context: Context
    lateinit var room: Room
    lateinit var wsFactory: MockWebSocketFactory
    lateinit var localDataTrackManagerFactory: MockLocalDataTrackManagerFactory
    lateinit var remoteDataTrackManagerFactory: MockRemoteDataTrackManagerFactory

    @Before
    fun mocksSetup() {
        context = ApplicationProvider.getApplicationContext()
        component = DaggerTestLiveKitComponent
            .factory()
            .create(context, TestCoroutinesModule(coroutineRule.dispatcher))

        room = component.roomFactory()
            .create(context)
            .apply {
                enableMetrics = false
            }
        wsFactory = component.websocketFactory()
        localDataTrackManagerFactory = component.localDataTrackManagerFactory()
        remoteDataTrackManagerFactory = component.remoteDataTrackManagerFactory()
    }

    @After
    fun tearDown() {
        room.release()
    }

    open suspend fun connect(joinResponse: LivekitRtc.SignalResponse = TestData.JOIN) {
        connectSignal(joinResponse)
        connectPeerConnection()
    }

    suspend fun connectSignal(joinResponse: LivekitRtc.SignalResponse = TestData.JOIN) {
        awaitEndedSession()
        val job = coroutineRule.scope.launch {
            room.connect(
                url = TestData.EXAMPLE_URL,
                token = "token",
                options = ConnectOptions(singlePeerConnection = singlePeerConnection),
            )
        }
        prepareSignal(joinResponse)
        job.join()
    }

    /**
     * Waits, in real time, for the last session's scope to end. Its telemetry poller ends on a
     * real thread, and a connect waiting for it would resume there (the test dispatcher is
     * unconfined), racing the mock signal.
     */
    fun awaitEndedSession() = runBlocking {
        val scope = Room::class.java.getDeclaredField("coroutineScope").apply { isAccessible = true }.get(room) as CoroutineScope?
        withTimeout(5_000) { scope?.coroutineContext?.job?.join() }
    }

    suspend fun prepareSignal(joinResponse: LivekitRtc.SignalResponse = TestData.JOIN) {
        room::state.flow
            .takeWhile {
                println("prepare signal state = $it")
                it != Room.State.CONNECTING
            }
            .collect()
        wsFactory.listener.onOpen(wsFactory.ws, createOpenResponse(wsFactory.request))
        simulateMessageFromServer(joinResponse)
    }

    fun getSubscriberPeerConnection() =
        component
            .rtcEngine()
            .getSubscriberPeerConnection() as MockPeerConnection

    fun getPublisherPeerConnection() =
        component
            .rtcEngine()
            .getPublisherPeerConnection() as MockPeerConnection

    /**
     * Completes a negotiation and connects the peer connection that receives media.
     *
     * With a single peer connection the server answers the client's latest offer. Otherwise the
     * server offers on the subscriber.
     */
    fun connectPeerConnection() {
        if (singlePeerConnection) {
            if (isResumeRequest()) {
                // A resume restarts ICE with an offer that is sent after the negotiation debounce.
                val scheduler = coroutineRule.dispatcher.scheduler
                scheduler.advanceTimeBy(NEGOTIATION_DEBOUNCE_MS)
                scheduler.runCurrent()
            }
            val offer = sentOffers().lastOrNull() ?: joinOffer()
            simulateMessageFromServer(answerTo(offer.id))
            getPublisherPeerConnection().moveToIceConnectionState(PeerConnection.IceConnectionState.CONNECTED)
        } else {
            simulateMessageFromServer(TestData.OFFER)
            getSubscriberPeerConnection().moveToIceConnectionState(PeerConnection.IceConnectionState.CONNECTED)
        }
    }

    /**
     * @return whether the latest connect request resumes the session instead of joining anew.
     */
    fun isResumeRequest(): Boolean {
        val url = wsFactory.request.url
        if (url.queryParameter(SignalUrlBuilder.QUERY_JOIN_REQUEST) != null) {
            return joinRequest().reconnect
        }
        return (url.queryParameter(SignalClient.CONNECT_QUERY_RECONNECT)?.toIntOrNull() ?: 0) != 0
    }

    /**
     * Opens the websocket of the latest connect request and responds as the server would: with
     * a reconnect response to a resume, and with a join response otherwise.
     */
    fun reconnectWebsocket() {
        wsFactory.listener.onOpen(wsFactory.ws, createOpenResponse(wsFactory.request))
        if (isResumeRequest()) {
            simulateMessageFromServer(TestData.RECONNECT)
        } else {
            simulateMessageFromServer(TestData.JOIN)
        }
    }

    /**
     * @return the join request the client sent in the `/rtc/v1` connect URL.
     */
    fun joinRequest(): LivekitRtc.JoinRequest {
        val param = wsFactory.request.url.queryParameter(SignalUrlBuilder.QUERY_JOIN_REQUEST)
        val wrapped = LivekitRtc.WrappedJoinRequest.parseFrom(Base64.getUrlDecoder().decode(param))
        val joinRequestBytes = when (wrapped.compression) {
            LivekitRtc.WrappedJoinRequest.Compression.GZIP ->
                GZIPInputStream(wrapped.joinRequest.newInput()).use { it.readBytes() }

            else -> wrapped.joinRequest.toByteArray()
        }
        return LivekitRtc.JoinRequest.parseFrom(joinRequestBytes)
    }

    /**
     * @return the publisher offer bundled with the `/rtc/v1` join request.
     */
    fun joinOffer(): LivekitRtc.SessionDescription = joinRequest().publisherOffer

    /**
     * @return the offers the client has sent over the signal connection, oldest first. The
     * offer bundled with the join request is not one of them.
     */
    fun sentOffers(): List<LivekitRtc.SessionDescription> {
        return wsFactory.ws.sentRequests
            .map { LivekitRtc.SignalRequest.newBuilder().mergeFrom(it.toPBByteString()).build() }
            .filter { it.hasOffer() }
            .map { it.offer }
    }

    /**
     * @return the server's answer to the client's offer [offerId], with [midToTrackId] as its
     * mapping of receiving media sections to track IDs.
     */
    fun answerTo(offerId: Int, midToTrackId: Map<String, String> = emptyMap()): LivekitRtc.SignalResponse {
        return with(LivekitRtc.SignalResponse.newBuilder()) {
            setAnswer(
                with(LivekitRtc.SessionDescription.newBuilder()) {
                    type = "answer"
                    sdp = "remote_answer"
                    id = offerId
                    putAllMidToTrackId(midToTrackId)
                    build()
                },
            )
            build()
        }
    }

    /**
     * @return the data channel [label] that carries messages from the server.
     *
     * With a single peer connection that is the channel the client created. Otherwise the server
     * opens one on the subscriber.
     */
    fun openIncomingDataChannel(label: String = RTCEngine.RELIABLE_DATA_CHANNEL_LABEL): MockDataChannel {
        if (singlePeerConnection) {
            return getPublisherPeerConnection().dataChannels[label] as MockDataChannel
        }
        val channel = MockDataChannel(label)
        getSubscriberPeerConnection().observer?.onDataChannel(channel)
        return channel
    }

    fun disconnectPeerConnection() {
        val subPeerConnection = component
            .rtcEngine()
            .getSubscriberPeerConnection() as MockPeerConnection
        subPeerConnection.moveToIceConnectionState(PeerConnection.IceConnectionState.FAILED)
    }

    fun createOpenResponse(request: Request): Response {
        return Response.Builder()
            .request(request)
            .code(200)
            .protocol(Protocol.HTTP_2)
            .message("")
            .build()
    }

    /**
     * The HTTP response of a websocket handshake the server rejected with [code].
     */
    fun createFailedHandshakeResponse(request: Request, code: Int): Response {
        return Response.Builder()
            .request(request)
            .code(code)
            .protocol(Protocol.HTTP_1_1)
            .message("")
            .build()
    }

    /**
     * Simulates receiving [message] from the server
     */
    fun simulateMessageFromServer(message: MessageLite) {
        simulateMessageFromServer(message.toOkioByteString())
    }

    /**
     * Simulates receiving [message] from the server
     */
    fun simulateMessageFromServer(message: ByteString) {
        wsFactory.listener.onMessage(wsFactory.ws, message)
    }
}

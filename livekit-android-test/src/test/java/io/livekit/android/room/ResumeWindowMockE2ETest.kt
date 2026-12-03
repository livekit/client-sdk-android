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

package io.livekit.android.room

import io.livekit.android.test.MockE2ETest
import io.livekit.android.test.mock.TestData
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.json.Json
import livekit.LivekitModels
import livekit.LivekitRtc
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock
import java.io.IOException
import java.net.URI
import java.time.Duration

/**
 * A resume keeps the peer connections, the published tracks and the buffered reliable messages,
 * so a signalling blip should cost another resume rather than a rebuild of everything. It is the
 * server, not an attempt counter, that bounds how long that stays true: once it drops the
 * participant there is nothing left to resume onto.
 */
@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
class ResumeWindowMockE2ETest : MockE2ETest() {

    /** Whether the signal socket currently being opened is a resume rather than a fresh join. */
    private fun isResumeAttempt(): Boolean =
        wsFactory.request.url.queryParameter(SignalClient.CONNECT_QUERY_RECONNECT) == "1"

    /** Accepts the in-flight socket and answers it as the server would for its kind. */
    private fun acceptSocket() {
        wsFactory.listener.onOpen(wsFactory.ws, createOpenResponse(wsFactory.request))
        if (isResumeAttempt()) {
            simulateMessageFromServer(TestData.RECONNECT)
        } else {
            simulateMessageFromServer(TestData.JOIN)
        }
    }

    /** Fails the in-flight socket at the transport level, leaving the peer connections alone. */
    private fun failSocket() {
        wsFactory.listener.onFailure(wsFactory.ws, IOException("simulated transport failure"), null)
    }

    /**
     * Advances both clocks. `testScheduler` is what releases coroutine `delay`s, while the engine
     * measures its resume window against `SystemClock.elapsedRealtime()`, which Robolectric keeps
     * on a separate clock. Advancing only the first leaves the window permanently unexpired.
     */
    private fun advanceClocks(scheduler: TestCoroutineScheduler, millis: Long) {
        ShadowSystemClock.advanceBy(Duration.ofMillis(millis))
        scheduler.advanceTimeBy(millis)
    }

    @Test
    fun aSignalFailureDuringResumeIsRetriedAsAnotherResume() = runTest {
        connect()
        disconnectPeerConnection()
        advanceClocks(testScheduler, 1000)

        assertEquals("first attempt should be a resume", true, isResumeAttempt())

        // The socket died on its way up. The peer connections are untouched, so there is still a
        // session to resume onto -- this must not cost a full rebuild.
        failSocket()
        advanceClocks(testScheduler, 1000)

        assertEquals("a signalling failure must be retried as a resume", true, isResumeAttempt())
    }

    @Test
    fun resumeStopsOnceTheServerWindowHasElapsed() = runTest {
        connect()
        disconnectPeerConnection()
        advanceClocks(testScheduler, 1000)
        assertEquals(true, isResumeAttempt())

        // A real outage fails every attempt, not just the first. Keep the signal layer down and
        // ride out the window the server gives a dropped participant; past it a resume names a
        // participant that no longer exists and can only be rejected.
        var attempts = 0
        while (isResumeAttempt() && attempts < MAX_ATTEMPTS) {
            failSocket()
            advanceClocks(testScheduler, 2000)
            attempts++
        }

        assertEquals(
            "a resume past the server's window must escalate to a full reconnect",
            false,
            isResumeAttempt(),
        )
        assertEquals(
            "the window, not the retry budget, should be what stops the resumes",
            true,
            attempts < MAX_ATTEMPTS,
        )
    }

    @Test
    fun aReconnectLeaveDuringResumeEscalatesTheNextAttempt() = runTest {
        connect()
        disconnectPeerConnection()
        advanceClocks(testScheduler, 1000)
        assertEquals(true, isResumeAttempt())

        // How the server answers a resume it cannot honour: a RECONNECT leave. The participant is
        // already gone, so resuming again would only be rejected a second time.
        wsFactory.listener.onOpen(wsFactory.ws, createOpenResponse(wsFactory.request))
        simulateMessageFromServer(
            with(LivekitRtc.SignalResponse.newBuilder()) {
                leave = with(LivekitRtc.LeaveRequest.newBuilder()) {
                    action = LivekitRtc.LeaveRequest.Action.RECONNECT
                    reason = LivekitModels.DisconnectReason.STATE_MISMATCH
                    build()
                }
                build()
            },
        )
        advanceClocks(testScheduler, 1000)

        assertEquals(
            "a RECONNECT leave must escalate the next attempt",
            false,
            isResumeAttempt(),
        )
    }

    @Test
    fun aResumeThatReachesSignalButNotMediaEscalates() = runTest {
        connect()
        disconnectPeerConnection()
        advanceClocks(testScheduler, 1000)
        assertEquals(true, isResumeAttempt())

        // Signalling comes back, so the resume itself succeeds -- but the ICE restart never
        // converges. An ICE restart has already been spent on these peer connections, so a
        // further resume has nothing left to recover.
        acceptSocket()
        advanceClocks(testScheduler, ICE_CONNECT_TIMEOUT_MS + 2000L)

        assertEquals(
            "a resume whose media never connected must escalate",
            false,
            isResumeAttempt(),
        )
    }

    /**
     * A resume names a participant that only exists on one node, so every resume has to go back to
     * the url its session was established on. Only a full reconnect, which brings up a new session,
     * may fail over to another region. Before resumes could repeat there was nothing to get wrong
     * here: the second attempt was always a full reconnect, so advancing the region was free.
     */
    @Test
    fun resumesKeepTheirUrlWhileFullReconnectsFailOver() = runTest {
        setRegionUrlProviderTesting(true)
        try {
            connect()
            component.rtcEngine().regionUrlProvider = regionProviderWithTwoRegions()
            val originalHost = wsFactory.request.url.host

            disconnectPeerConnection()
            advanceClocks(testScheduler, 1000)
            assertEquals(true, isResumeAttempt())
            assertEquals("the first resume must use the connected url", originalHost, wsFactory.request.url.host)

            failSocket()
            advanceClocks(testScheduler, 1000)
            assertEquals(true, isResumeAttempt())
            assertEquals("a repeated resume must not move region", originalHost, wsFactory.request.url.host)

            // Ride the window out; the full reconnect that follows is free to fail over.
            var attempts = 0
            while (isResumeAttempt() && attempts < MAX_ATTEMPTS) {
                failSocket()
                advanceClocks(testScheduler, 2000)
                attempts++
            }

            assertEquals(false, isResumeAttempt())
            assertEquals(
                "a full reconnect should fail over to the next region",
                "regiona.livekit.cloud",
                wsFactory.request.url.host,
            )
        } finally {
            setRegionUrlProviderTesting(false)
        }
    }

    /**
     * Once a full reconnect has failed over, the session lives on the new region. A later episode
     * has to resume against that one -- resuming against the url the room was originally dialled
     * with names a participant that is not there, and the engine has to wait out the whole window
     * before rebuilding a session that was resumable the entire time.
     */
    @Test
    fun aLaterEpisodeResumesAgainstTheRegionItFailedOverTo() = runTest {
        setRegionUrlProviderTesting(true)
        try {
            connect()
            component.rtcEngine().regionUrlProvider = regionProviderWithTwoRegions()
            val originalHost = wsFactory.request.url.host

            // Episode 1: ride out the window so it escalates, then let the full reconnect land on
            // the next region.
            disconnectPeerConnection()
            advanceClocks(testScheduler, 1000)
            var attempts = 0
            while (isResumeAttempt() && attempts < MAX_ATTEMPTS) {
                failSocket()
                advanceClocks(testScheduler, 2000)
                attempts++
            }
            assertEquals(false, isResumeAttempt())
            assertEquals("regiona.livekit.cloud", wsFactory.request.url.host)
            acceptSocket()
            connectPeerConnection()
            advanceClocks(testScheduler, 1000)

            // Episode 2: the session is on regiona now, so that is what a resume must target.
            disconnectPeerConnection()
            advanceClocks(testScheduler, 1000)

            assertEquals(true, isResumeAttempt())
            assertEquals(
                "a resume must target the region the session actually lives on",
                "regiona.livekit.cloud",
                wsFactory.request.url.host,
            )
            assertEquals(
                "it must not fall back to the url the room was originally dialled with",
                false,
                wsFactory.request.url.host == originalHost,
            )
        } finally {
            setRegionUrlProviderTesting(false)
        }
    }

    /**
     * The server can turn resume off for a client in its `ClientConfiguration`. Sending one anyway
     * only earns a rejection, and now that resumes repeat it would earn several.
     */
    @Test
    fun aServerThatDisablesResumeGetsAFullReconnect() = runTest {
        connect(
            joinResponse = with(TestData.JOIN.toBuilder()) {
                join = with(join.toBuilder()) {
                    clientConfiguration = with(LivekitModels.ClientConfiguration.newBuilder()) {
                        resumeConnection = LivekitModels.ClientConfigSetting.DISABLED
                        build()
                    }
                    build()
                }
                build()
            },
        )

        disconnectPeerConnection()
        advanceClocks(testScheduler, 1000)

        assertEquals(
            "a server that disabled resume must not be sent one",
            false,
            isResumeAttempt(),
        )
    }

    /**
     * A socket that comes back and then closes again while ICE is recovering must not finish the
     * episode: the close finds the reconnect job still running and returns, so declaring success
     * here would leave the room connected with no signalling at all.
     */
    @Test
    fun signalSeveredWhileMediaRecoversDoesNotFinishTheEpisode() = runTest {
        connect()
        disconnectPeerConnection()
        advanceClocks(testScheduler, 1000)
        assertEquals(true, isResumeAttempt())

        // The resume's socket comes up and answers...
        acceptSocket()
        val severedSocket = wsFactory.ws

        // ...then dies while ICE is still recovering, and media connects afterwards. The close
        // finds the reconnect job still running and returns, so only the job itself can notice.
        wsFactory.listener.onClosed(wsFactory.ws, 1001, "severed")
        connectPeerConnection()
        advanceClocks(testScheduler, 2000)

        assertEquals(
            "the episode must take another attempt rather than declare itself recovered",
            false,
            identical(wsFactory.ws, severedSocket),
        )
    }

    private fun identical(a: Any?, b: Any?) = a === b

    private fun regionProviderWithTwoRegions() = RegionUrlProvider(
        URI(TestData.EXAMPLE_URL),
        "token",
        OkHttpClient(),
        Json { ignoreUnknownKeys = true },
    ).apply {
        setServerReportedRegions(
            RegionSettings(
                listOf(
                    RegionInfo("a", "https://regiona.livekit.cloud", 1),
                    RegionInfo("b", "https://regionb.livekit.cloud", 2),
                ),
            ),
        )
    }

    private companion object {
        /** Enough iterations to outlast the window, but short of the engine's retry budget. */
        const val MAX_ATTEMPTS = 12

        /** Mirrors RTCEngine.MAX_ICE_CONNECT_TIMEOUT_MS. */
        const val ICE_CONNECT_TIMEOUT_MS = 20000L
    }
}

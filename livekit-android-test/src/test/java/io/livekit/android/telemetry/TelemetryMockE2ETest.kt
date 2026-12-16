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

package io.livekit.android.telemetry

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Intent
import android.javax.sdp.MediaDescription
import android.javax.sdp.SdpFactory
import android.media.AudioFormat
import android.media.projection.MediaProjection
import android.os.BatteryManager
import androidx.test.core.app.ApplicationProvider
import com.google.protobuf.ByteString
import com.vdurmont.semver4j.Semver
import io.livekit.android.LiveKit
import io.livekit.android.audio.AudioRecordPrewarmer
import io.livekit.android.audio.MixerAudioBufferCallback
import io.livekit.android.audio.ScreenAudioCapturer
import io.livekit.android.dagger.audioTrackErrors
import io.livekit.android.dagger.onWebRtcLog
import io.livekit.android.room.RTCEngine
import io.livekit.android.room.ReconnectType
import io.livekit.android.room.Room
import io.livekit.android.room.isTrustedRegionUrl
import io.livekit.android.room.participant.Participant
import io.livekit.android.room.participant.VideoTrackPublishOptions
import io.livekit.android.room.rpc.RPC_RESPONSE_DATA_STREAM_TOPIC
import io.livekit.android.room.rpc.RpcRequestAttrs
import io.livekit.android.room.track.FrameMetadataPublishOptions
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.LocalAudioTrackOptions
import io.livekit.android.room.track.LocalVideoTrackOptions
import io.livekit.android.test.MockE2ETest
import io.livekit.android.test.mock.MockAudioStreamTrack
import io.livekit.android.test.mock.MockDataChannel
import io.livekit.android.test.mock.MockMediaStream
import io.livekit.android.test.mock.MockPeerConnection
import io.livekit.android.test.mock.MockRtpReceiver
import io.livekit.android.test.mock.MockVideoCapturer
import io.livekit.android.test.mock.MockVideoSource
import io.livekit.android.test.mock.MockVideoStreamTrack
import io.livekit.android.test.mock.TestData
import io.livekit.android.test.mock.createMediaStreamId
import io.livekit.android.test.mock.dagger.DaggerTestLiveKitComponent
import io.livekit.android.test.mock.dagger.TestCoroutinesModule
import io.livekit.android.test.mock.dagger.TestWebModule
import io.livekit.android.test.mock.room.track.createMockLocalAudioTrack
import io.livekit.android.test.util.toDataChannelBuffer
import io.livekit.android.util.LKLog
import io.livekit.android.util.LoggingLevel
import io.livekit.android.util.flow
import io.livekit.android.webrtc.getExts
import io.livekit.android.webrtc.getFmtps
import io.livekit.android.webrtc.getRtps
import io.livekit.ffi.telemetryDiagnostics
import io.livekit.ffi.telemetryFlush
import io.livekit.ffi.telemetryScope
import io.livekit.ffi.telemetryStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import livekit.LivekitModels
import livekit.LivekitModels.DataStream
import livekit.LivekitRtc
import livekit.org.webrtc.AudioTrack
import livekit.org.webrtc.CameraXFailureControl
import livekit.org.webrtc.IceCandidate
import livekit.org.webrtc.Loggable
import livekit.org.webrtc.Logging
import livekit.org.webrtc.RTCStats
import livekit.org.webrtc.RTCStatsReport
import livekit.org.webrtc.audio.JavaAudioDeviceModule
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import uniffi.livekit_telemetry.AudioOutput
import uniffi.livekit_telemetry.AudioRouteReason
import uniffi.livekit_telemetry.DeviceEvent
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.ByteBuffer
import java.util.UUID

/**
 * End to end through the Rust core into a local OpenTelemetry collector, on the SDK's mocks (mock
 * websocket, mock peer connections). One run owns its collector, port and capture file:
 * `LK_TELEMETRY_COLLECTOR_PORT=<port> LK_TELEMETRY_CAPTURE=<new file> otelcol-contrib --config src/test/resources/telemetry/otelcol.yaml`
 * writes every OTLP request as a JSON line to that file, `LK_TELEMETRY_ENDPOINT=http://127.0.0.1:<port>`
 * points the core at it, the same `LK_TELEMETRY_CAPTURE` tells this test where to read, and a host
 * build of `liblivekit_ffi` runs it (`-PlivekitUniffiLibDir=…`). Skipped only when
 * `LK_TELEMETRY_ENDPOINT` is unset; set, a missing collector, capture file or core fails it.
 * The pipeline is process-wide, hence one story.
 */
@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
class TelemetryMockE2ETest : MockE2ETest() {
    /** Unix nanoseconds when the pipeline started: the device instrument reports its initial state then. */
    private var startNs = 0L

    /** This run's capture file, written by the collector this run started. */
    private lateinit var capture: File

    /** Every message the app's logger gets during the run, with its level: what an app sees. */
    private val appLog = mutableListOf<Pair<LoggingLevel, String>>()

    /** The pipeline is (re)installed before [mocksSetup] creates the Room, as the first Room of an app would. */
    @get:Rule
    val telemetryRule = TestRule { base, _ ->
        object : Statement() {
            override fun evaluate() {
                val endpoint = System.getenv("LK_TELEMETRY_ENDPOINT")
                assumeTrue("LK_TELEMETRY_ENDPOINT points the core at a local collector", endpoint != null)
                val path = System.getenv("LK_TELEMETRY_CAPTURE")
                assertTrue("LK_TELEMETRY_CAPTURE names this run's own capture file", !path.isNullOrEmpty())
                capture = File(path!!)
                // Set, the story must run: a missing collector or core fails it, never skips it.
                val collector = URI(endpoint).let { InetSocketAddress(it.host, it.port) }
                assertTrue("a collector listens on $collector", runCatching { Socket().use { it.connect(collector, 500) } }.isSuccess)
                startNs = System.currentTimeMillis() * 1_000_000
                val app = ApplicationProvider.getApplicationContext<Application>()
                // The OS's sticky battery broadcast, which the device instrument reads when it starts.
                app.sendStickyBroadcast(
                    Intent(Intent.ACTION_BATTERY_CHANGED)
                        .putExtra(BatteryManager.EXTRA_LEVEL, 21)
                        .putExtra(BatteryManager.EXTRA_SCALE, 50)
                        .putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_CHARGING),
                )
                assertTrue("the pipeline starts (is liblivekit_ffi on jna.library.path?)", Telemetry.configure(app))
                val appLogger = LKLog.logger
                val consoleLevel = LKLog.loggingLevel
                LKLog.logger = object : LKLog.Logger {
                    override fun log(priority: LoggingLevel, t: Throwable?, message: String) {
                        synchronized(appLog) { appLog += priority to "$message $t" }
                    }
                }
                LKLog.loggingLevel = LoggingLevel.WARN
                try {
                    base.evaluate()
                } finally {
                    LKLog.logger = appLogger
                    LKLog.loggingLevel = consoleLevel
                }
            }
        }
    }

    /**
     * One call and its aftermath: device changes → connect (a remote microphone announced by the
     * join) → quick reconnect → publish → subscribe to first media → app data and warnings →
     * disconnect → opt-out.
     */
    @Test
    fun aCallFromConnectToOptOut() = runTest {
        val marker = UUID.randomUUID().toString()
        val secret = UUID.randomUUID().toString()
        val traceId = checkNotNull(room.telemetryScope).traceId()
        val unknownSid = "TR_unknown_$marker"
        connectAndResume(marker, secret)
        publishAndSubscribe(secret)
        val refusedTraces = exerciseDiagnostics(marker, secret, unknownSid)

        room.disconnect()
        component.rtcEngine().onTrickle(IceCandidate("0", 0, secret), LivekitRtc.SignalTarget.SUBSCRIBER)
        assertEquals(listOf(LoggingLevel.WARN), synchronized(appLog) { appLog.filter { "received candidate for SUBSCRIBER when" in it.second }.map { it.first } })
        // The device state is pushed from the instrument's own dispatcher: wait until it has shipped.
        val otlp = flushed { file -> file.logs.any { it.eventName == "lk.device.thermal.changed" } }
        // The pipeline's own account, for a run whose records did not all arrive.
        val diagnostics = telemetryDiagnostics()
        println("telemetry: $diagnostics")
        expectCameraBindFailures(secret, otlp)
        val spans = otlp.spans.filter { it.traceId == traceId }
        val logs = otlp.logs.filter { it.traceId == traceId }

        expectCallSpans(spans, logs)
        expectMediaWindows(logs, marker)
        val processTrace = expectSessionLogs(otlp, logs, traceId, marker, unknownSid)
        expectDeviceEvents(otlp, processTrace, diagnostics.toString())
        expectDiagnostics(otlp, logs, traceId, marker, secret, refusedTraces)
        expectBridges(otlp, marker, secret, processTrace)
        expectPublishFailures(otlp, spans, traceId)
        assertFalse("app text never reaches the collector", capture.readText().contains(secret))
        for (address in listOf("198.51.100.7", "192.0.2.16")) {
            assertFalse("no network address reaches the collector: $address", capture.readText().contains(address))
        }

        val stats = checkNotNull(telemetryStats())
        assertEquals("the whole call shipped", 0uL, stats.dropped)

        expectOptOut(marker, secret)
        assertFalse("the custom track name never reaches the collector", capture.readText().contains(FRAME_METADATA_TRACK_NAME))
    }

    private suspend fun TestScope.connectAndResume(marker: String, secret: String) {
        room.setReconnectionType(ReconnectType.FORCE_SOFT_RECONNECT)
        postDeviceChanges()

        connect(
            TestData.JOIN.toBuilder()
                .apply { join = join.toBuilder().addOtherParticipants(TestData.REMOTE_PARTICIPANT).build() }
                .build(),
        )

        // The OS never says pressure is over: an activity starting is the move back to normal.
        // What Activity.onStart calls; the test body runs off the main looper (the Timeout rule's
        // thread), where Robolectric cannot build an activity.
        Application::class.java.getDeclaredMethod("dispatchActivityStarted", Activity::class.java)
            .apply { isAccessible = true }
            .invoke(ApplicationProvider.getApplicationContext<Application>(), mock(Activity::class.java))

        // App data: a correlation attribute on everything from now on (one set, one removed).
        room.setTelemetryAttribute("app.call_id", marker)
        room.setTelemetryAttribute("app.removed", marker)
        room.setTelemetryAttribute("app.removed", null)

        // A quick reconnect on the mocks: the primary (subscriber) peer connection fails, the
        // websocket resumes, ICE reconnects. Before the publish: the mocks never answer a
        // publisher's offer, so a resume that must also recover a publisher would never finish.
        disconnectPeerConnection()
        testScheduler.advanceTimeBy(1000)
        // Its first resume fails on the network: the websocket error, then the retry that resumes.
        wsFactory.listener.onFailure(wsFactory.ws, IOException("$secret reconnect failed to connect to /198.51.100.7:4371"), null)
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        connectPeerConnection()
        testScheduler.advanceUntilIdle()
    }

    private suspend fun TestScope.publishAndSubscribe(secret: String) {
        // Publish a mock microphone: the server's TrackPublished answer completes the request.
        // The mock server answers an AddTrack at once: held back here, so the first publish is pending.
        val holdAddTrack: (LivekitRtc.SignalRequest) -> Boolean = { it.hasAddTrack() }
        wsFactory.registerSignalRequestHandler(holdAddTrack)
        val addTracksBefore = wsFactory.ws.sentRequests.count { it.isAddTrack() }
        val publish = launch { room.localParticipant.publishAudioTrack(createMockLocalAudioTrack()) }
        awaitCondition(5_000, "the publish asks the server") {
            testScheduler.runCurrent()
            wsFactory.ws.sentRequests.count { it.isAddTrack() } > addTracksBefore
        }
        // Two publishes that fail and return false, each reported at its catch site under its own span:
        // the same track id while the first is pending, and a track whose id cannot be read.
        assertFalse(room.localParticipant.publishAudioTrack(createMockLocalAudioTrack()))
        val unreadable = mock(AudioTrack::class.java)
        doThrow(IllegalStateException("$secret trackid")).`when`(unreadable).id()
        assertFalse(room.localParticipant.publishAudioTrack(createMockLocalAudioTrack(mediaTrack = unreadable)))
        wsFactory.unregisterSignalRequestHandler(holdAddTrack)
        simulateMessageFromServer(TestData.LOCAL_TRACK_PUBLISHED)
        publish.join()

        // Subscribe: the announced remote microphone's track arrives, then its media, and ours leaves.
        room.onAddTrack(
            MockRtpReceiver.create(),
            MockAudioStreamTrack(id = REMOTE_TRACK_ID),
            arrayOf(MockMediaStream(id = createMediaStreamId(TestData.REMOTE_PARTICIPANT.sid, TestData.REMOTE_AUDIO_TRACK.sid))),
        )
        // Two polls' worth of media, each report stamped when it is taken: the core tells polls
        // apart by that stamp, passes inbound counters through and counts outbound growth.
        setMediaCounters(received = 1200, sent = 800)
        Thread.sleep(2500) // first media, at the core's 1 s polls
        setMediaCounters(received = 2400, sent = 2000)
        Thread.sleep(2500)
    }

    private suspend fun TestScope.exerciseDiagnostics(marker: String, secret: String, unknownSid: String): List<String> {
        // A Room handler's warning with no span in flight lands in the Room's session: the server
        // unpublishes a track we never had. Outside any Room it is the process's.
        simulateMessageFromServer(
            LivekitRtc.SignalResponse.newBuilder()
                .setTrackUnpublished(LivekitRtc.TrackUnpublishedResponse.newBuilder().setTrackSid(unknownSid))
                .build(),
        )
        LKLog.e { "$marker process" }

        // App text in an SDK warning: an RPC handler throws a unique secret. The app's logger gets
        // it, telemetry only the fixed message.
        room.localParticipant.registerRpcMethod(TestData.DATA_PACKET_RPC_REQUEST.rpcRequest.method) { throw IllegalStateException("$secret rpc") }
        val channel = openIncomingDataChannel()
        channel.simulateBufferReceived(TestData.DATA_PACKET_RPC_REQUEST.toDataChannelBuffer())
        testScheduler.advanceUntilIdle()
        val agent = TestData.REMOTE_PARTICIPANT.toBuilder()
            .putAttributes("lk.agent.inputs", "[\"$secret agent-value\"]")
            .putAttributes("lk.agent.outputs", "[\"$secret agent-value\"]")
            .putAttributes("lk.agent.state", "$secret agent-value")
        val update = LivekitRtc.SignalResponse.newBuilder().setUpdate(LivekitRtc.ParticipantUpdate.newBuilder().addParticipants(agent)).build()
        repeat(5) {
            simulateMessageFromServer(update)
            testScheduler.runCurrent()
        }
        // An app-supplied track can be published with metadata without an SDK stamping processor.
        val customVideo = component.localVideoTrackFactory().create(
            MockVideoCapturer(),
            MockVideoSource(),
            FRAME_METADATA_TRACK_NAME,
            LocalVideoTrackOptions(),
            MockVideoStreamTrack(),
            null,
        )
        assertTrue(room.localParticipant.publishVideoTrack(customVideo, VideoTrackPublishOptions(frameMetadata = FrameMetadataPublishOptions(timestamp = true))))
        val localWarning = "Track $FRAME_METADATA_TRACK_NAME has no frame metadata stamping processor; only values set on its frames will be sent."
        assertEquals(listOf(LoggingLevel.WARN to "$localWarning null"), synchronized(appLog) { appLog.filter { localWarning in it.second } })

        val refusedTraces = appTextCanaries(marker, secret)
        peerAnswers(channel, secret)
        bridgeSentinels(marker, secret)
        // The app sees every unsupported buffer. Telemetry counts them at powers of two.
        val mixer = object : MixerAudioBufferCallback() {
            override fun onBufferRequest(originalBuffer: ByteBuffer, audioFormat: Int, channelCount: Int, sampleRate: Int, bytesRead: Int, captureTimeNs: Long) =
                BufferResponse(ByteBuffer.allocate(bytesRead))
        }
        repeat(100) { mixer.onBuffer(ByteBuffer.allocate(4), UNSUPPORTED_FORMAT, 1, 48_000, 4, 0) }
        val details = listOf("rpc", "throwable", "configurator", "websocket", "status", "region", "validation", "body") +
            listOf("reconnect", "rpcid", "ackid", "streamid", "topic", "trackid", "adm", "sdp")
        for (detail in details) {
            assertTrue("the app's logger keeps the $detail detail: $appLog", synchronized(appLog) { appLog.any { "$secret $detail" in it.second } })
        }
        room.emitTelemetryEvent("e2e.checkpoint", mapOf("e2e.marker" to marker))
        return refusedTraces
    }

    private fun expectCallSpans(spans: List<OtlpFile.Span>, logs: List<OtlpFile.Log>) {
        // Connect: one span with the required checkpoints; the reconnect is its own span.
        val connect = spans.single("lk.connect")
        val checkpoints = listOf("ws_open", "signal", "join_recv", "pc_created", "engine", "pc_connected", "room_connected")
        assertEquals("in order: ${connect.events}", checkpoints, connect.events.filter { it in checkpoints })
        assertEquals("ok", connect.attributes["lk.outcome"])
        assertEquals("1", connect.attributes["lk.connect.attempt"])
        val reconnect = spans.single("lk.reconnect")
        assertEquals(reconnect.attributes.toString(), "subscriber_failed", reconnect.attributes["lk.reconnect.reason"])
        assertEquals("ok", reconnect.attributes["lk.outcome"])
        assertEquals(listOf("attempt 1 quick", "attempt 2 quick"), reconnect.events)
        assertEquals("2", reconnect.attributes["lk.reconnect.attempts"])

        // Publish, and the subscribe of a track the join announced: intent → subscribed → first media.
        val publishes = spans.filter { it.name == "lk.publish" }
        assertEquals("two publishes succeed, two fail: ${publishes.map { it.attributes }}", 2, publishes.count { it.attributes["lk.outcome"] != "ok" })
        val successful = publishes.filter { it.attributes["lk.outcome"] == "ok" }
        assertEquals(2, successful.size)
        val frameWarning = logs.single { it.body?.contains("frame metadata stamping processor") == true }
        assertEquals("Track has no frame metadata stamping processor.", frameWarning.body)
        assertEquals(SEVERITY_WARN, frameWarning.severity)
        assertEquals(successful.single { it.attributes["lk.track_source"] == "SOURCE_CAMERA" }.spanId, frameWarning.spanId)
        val published = successful.single { it.attributes["lk.track_source"] == "SOURCE_MICROPHONE" }
        assertEquals(TestData.LOCAL_AUDIO_TRACK.sid, published.attributes["lk.track_id"])
        assertEquals("SOURCE_MICROPHONE", published.attributes["lk.track_source"])
        val subscribes = spans.filter { it.name == "lk.subscribe" }.associateBy { it.attributes["lk.track_id"] }
        val audio = checkNotNull(subscribes[TestData.REMOTE_AUDIO_TRACK.sid]) { "${subscribes.keys}" }
        assertEquals(audio.attributes.toString(), "ok", audio.attributes["lk.outcome"])
        assertEquals(TestData.REMOTE_PARTICIPANT.identity, audio.attributes["lk.pii.remote_participant_identity"])
        assertEquals(listOf("subscribed", "first_media"), audio.events)
        // The announced camera never arrives: its intent is a span too, ended by the disconnect.
        val video = checkNotNull(subscribes[TestData.REMOTE_VIDEO_TRACK.sid]) { "${subscribes.keys}" }
        assertEquals(video.attributes.toString(), "cancelled", video.attributes["lk.outcome"])
    }

    private fun expectMediaWindows(logs: List<OtlpFile.Log>, marker: String) {
        // RTC windows, each track in its direction: the inbound counters as reported, the outbound
        // growth between the two polls, over a window measured in seconds.
        val windows = logs.filter { it.eventName == "lk.rtc.stats.sample" }
        val media = listOf(
            Triple(TestData.LOCAL_AUDIO_TRACK.sid, "outbound", "1200" to "12"),
            Triple(TestData.REMOTE_AUDIO_TRACK.sid, "inbound", "2400" to "20"),
        )
        for ((sid, direction, counters) in media) {
            val track = windows.filter { it.attributes["lk.track_id"] == sid && it.attributes["lk.track.direction"] == direction }
            assertTrue("$direction media $counters: ${windows.map { it.attributes }}", track.any { it.attributes["lk.rtc.bytes"] to it.attributes["lk.rtc.packets"] == counters })
            assertTrue("$direction windows: ${track.map { it.attributes["lk.rtc.window_ms"] }}", track.all { it.attributes["lk.rtc.window_ms"]!!.toLong() in 1..60_000 })
        }
        assertTrue("windows carry the correlation attribute", windows.all { it.attributes["app.call_id"] == marker })
    }

    private fun expectSessionLogs(otlp: OtlpFile, logs: List<OtlpFile.Log>, traceId: String, marker: String, unknownSid: String): String {
        // App data and SDK records.
        assertTrue(logs.any { it.eventName == "custom.e2e.checkpoint" && it.attributes["e2e.marker"] == marker && it.attributes["app.call_id"] == marker })
        assertFalse(otlp.logs.any { it.attributes["app.removed"] != null })
        // The server's SID stays in the app's logger: the export carries the fixed message.
        val handler = logs.singleOrNull { it.body == "Received an unpublished track response for an unknown or non-published track" }
        assertTrue("a Room handler's warning: the Room's session, no span: $handler", handler != null && handler.spanId.isEmpty() && handler.severity == SEVERITY_WARN)
        assertTrue("the SID only in the app's logger", synchronized(appLog) { appLog.any { unknownSid in it.second } })
        assertFalse("the SID never exported", otlp.logs.any { it.body?.contains(unknownSid) == true })
        assertEquals("roomname", handler!!.attributes["lk.pii.room_name"])
        assertEquals(TestData.LOCAL_PARTICIPANT.identity, handler.attributes["lk.pii.participant_identity"])
        val process = otlp.logs.singleOrNull { it.body == "$marker process" }
        assertTrue("outside any Room: the process scope", process != null && process.traceId != traceId)
        assertEquals("this process's records are Android's", ANDROID, process!!.resource["service.name"])
        assertTrue("log records are warnings and errors only", otlp.logs.filter { it.eventName.isEmpty() }.all { it.severity >= SEVERITY_WARN })

        // The session ends once, never on a reconnect.
        val ended = logs.filter { it.eventName == "lk.room.disconnected" }
        assertEquals(ended.map { it.attributes }.toString(), listOf("CLIENT_INITIATED"), ended.map { it.attributes["lk.disconnect_reason"] })
        return process.traceId
    }

    private fun expectDeviceEvents(otlp: OtlpFile, processTrace: String, diagnostics: String) {
        // Device: the state's initial values, what Robolectric can drive, and what it can only post.
        // Only this process's session (the marker's trace) from an Android SDK: another producer
        // writing to the same collector, Android or not, cannot satisfy these.
        val device = otlp.logs.filter { it.eventName.startsWith("lk.device.") && it.traceId == processTrace && it.resource["service.name"] == ANDROID }
        for (event in listOf("thermal", "low_power", "network", "battery", "memory", "app_state").map { "lk.device.$it.changed" } + DEVICE_EVENTS) {
            assertTrue("$event: ${device.map { it.eventName }} ($diagnostics)", device.any { it.eventName == event })
        }
        fun sequence(event: String, key: String) = device.filter { it.eventName == event }.sortedBy { it.timeNs }.map { it.attributes[key] }
        assertEquals("pressure rises and ends", listOf("normal", "critical", "normal"), sequence("lk.device.memory.changed", "lk.device.memory.pressure"))
        assertEquals(listOf("foreground", "background", "foreground"), sequence("lk.device.app_state.changed", "lk.device.app_state"))
        val battery = device.filter { it.eventName == "lk.device.battery.changed" }.map { it.attributes["lk.device.battery.level"] to it.attributes["lk.device.battery.charging"] }
        assertTrue("the sticky battery state, 42% and charging: $battery", ("42" to "true") in battery)
        val captures = device.filter { it.eventName == "lk.device.capture.failed" }.sortedBy { it.timeNs }
            .map { it.attributes["lk.device.capture.device"] to it.attributes["lk.device.capture.reason"] }
        assertEquals(
            listOf(
                "camera" to "disconnected",
                "microphone" to "other",
                "microphone" to "permission_denied",
                "microphone" to "permission_denied",
                "microphone" to "permission_denied",
                "microphone" to "permission_denied",
                "camera" to "permission_denied",
                "camera" to "permission_denied",
            ),
            captures,
        )
    }

    private fun expectDiagnostics(otlp: OtlpFile, logs: List<OtlpFile.Log>, traceId: String, marker: String, secret: String, refusedTraces: List<String>) {
        // The canary: a stable message with its severity and the Room's trace, the secret nowhere in the export.
        val rpc = logs.singleOrNull { it.body == "RPC handler returned an unexpected error" }
        assertTrue("the RPC handler's warning: ${logs.map { it.body }}", rpc != null && rpc.severity == SEVERITY_WARN)
        // The other canaries: each path's fixed message reached the collector, its detail did not.
        val fixed = listOf(
            "$marker throwable: IllegalStateException",
            "Failed to create AudioRecord for screen share audio capture",
            "Websocket failure",
            "Failed to validate connection",
            "Ignoring a region url that could not be parsed",
        )
        for (body in fixed) {
            assertTrue("exported: $body in ${otlp.logs.map { it.body }}", otlp.logs.any { it.body == body })
        }
        // Each forced failure keeps its level in both places: the app's logger and the collector.
        fun appLevels(detail: String) = synchronized(appLog) { appLog.filter { detail in it.second }.map { it.first }.toSet() }
        for ((detail, level) in listOf(
            "$secret rpcid" to LoggingLevel.ERROR,
            "$secret streamid" to LoggingLevel.ERROR,
            "$secret ackid" to LoggingLevel.ERROR,
            "$secret topic" to LoggingLevel.WARN,
            "$secret websocket" to LoggingLevel.ERROR,
            "Record audio permissions not granted" to LoggingLevel.WARN,
            "Error during reconnection." to LoggingLevel.WARN,
        )) {
            assertEquals("the app's logger: $detail", setOf(level), appLevels(detail))
        }
        // The reconnect's network error: the websocket's error, then the reconnect's warning with its cause.
        assertEquals(setOf(LoggingLevel.ERROR, LoggingLevel.WARN), appLevels("$secret reconnect"))
        fun severities(body: String) = otlp.logs.filter { it.body == body }.map { it.severity }
        for (n in 1..2) assertEquals(listOf(SEVERITY_ERROR), severities("Response received for an unexpected RPC request (occurrence $n)"))
        assertEquals(listOf(SEVERITY_ERROR), severities("Ack received for an unexpected RPC request (occurrence 1)"))
        assertEquals(List(15) { LoggingLevel.ERROR }, synchronized(appLog) { appLog.filter { "$secret agent-value" in it.second }.map { it.first } })
        for (kind in listOf("input", "output", "sdk state")) {
            val unknown = otlp.logs.filter { it.body?.startsWith("Unknown agent $kind value") == true }.sortedBy { it.timeNs }
            assertEquals(
                listOf(1, 2, 4).map { Triple(traceId, SEVERITY_ERROR, "Unknown agent $kind value (occurrence $it)") },
                unknown.map { Triple(it.traceId, it.severity, it.body) }
            )
        }
        val peerDiagnostics = otlp.logs.filter { it.body?.contains("unexpected RPC request") == true || it.body?.contains("no handler for its topic") == true }
        assertEquals(List(5) { traceId }, peerDiagnostics.map { it.traceId })
        assertEquals(listOf(SEVERITY_WARN), severities("Received a byte stream with no handler for its topic (occurrence 1)"))
        assertEquals(listOf(SEVERITY_WARN), severities("Received a text stream with no handler for its topic (occurrence 1)"))
        val failures = otlp.logs.filter { it.body == "Websocket failure" }
        assertEquals(List(3) { SEVERITY_ERROR }, failures.map { it.severity })
        assertEquals((refusedTraces + traceId).sorted(), failures.map { it.traceId }.sorted())
        assertEquals(listOf(SEVERITY_ERROR), otlp.logs.filter { it.traceId == refusedTraces.first() && it.body == "Failed to validate connection" }.map { it.severity })
        assertEquals(emptyList<Int>(), otlp.logs.filter { it.body?.startsWith("Error during reconnection.") == true }.map { it.severity })
        assertEquals(listOf(SEVERITY_WARN), severities("Record audio permissions not granted, microphone recording will not be used."))
        val doublings = listOf(1, 2, 4, 8, 16, 32, 64)
        val unsupported = otlp.logs.filter { it.body?.startsWith("Unsupported audio format: $UNSUPPORTED_FORMAT") == true }
        assertEquals(
            doublings.map { "Unsupported audio format: $UNSUPPORTED_FORMAT (occurrence $it)" to SEVERITY_WARN },
            unsupported.sortedBy { it.timeNs }.map { it.body to it.severity }
        )
        assertTrue(otlp.logs.none { it.body?.contains("candidate", ignoreCase = true) == true && it.body.contains("SUBSCRIBER") })
        assertEquals(
            "the app sees every unsupported buffer at WARN",
            100,
            synchronized(appLog) { appLog.count { it.first == LoggingLevel.WARN && "Unsupported audio format" in it.second } }
        )
    }

    private fun expectPublishFailures(otlp: OtlpFile, spans: List<OtlpFile.Span>, traceId: String) {
        val publishes = spans.filter { it.name == "lk.publish" }
        // The publishes that failed: ERROR in both, each the SDK's, on this Room's trace and under
        // one of the failed publish spans, from this Android process.
        val failedPublishes = publishes.filter { it.attributes["lk.outcome"] != "ok" }.map { it.spanId }.toSet()
        for (body in listOf("Failed to get the track id to publish: IllegalStateException", "Failed to add the track on the server: DuplicateTrackException")) {
            val record = otlp.logs.singleOrNull { it.body == body }
            assertTrue("$body: ${record?.let { listOf(it.severity, it.traceId, it.spanId, it.attributes, it.resource) }}", record != null && record.severity == SEVERITY_ERROR)
            assertEquals("$body: this Room's trace", traceId, record!!.traceId)
            assertTrue("$body: under a failed publish span $failedPublishes", record.spanId in failedPublishes)
            assertEquals("$body: the SDK's", "sdk", record.attributes["lk.log.source"])
            assertEquals("$body: this process", ANDROID, record.resource["service.name"])
        }
        assertEquals("each failed publish has its own record", 2, otlp.logs.filter { it.spanId in failedPublishes && it.severity == SEVERITY_ERROR }.map { it.spanId }.toSet().size)
    }

    /**
     * App, server and network text in the SDK's real warning paths, each detail starting with
     * [secret]: an exception's message, an app's screen-audio configurator, a refused websocket
     * handshake's error and status, and a region url that does not parse.
     */
    private suspend fun TestScope.appTextCanaries(marker: String, secret: String): List<String> {
        LKLog.w(IllegalStateException("$secret throwable")) { "$marker throwable" }

        val projection = mock(MediaProjection::class.java) { call ->
            // The hidden IMediaProjection AudioPlaybackCaptureConfiguration asks whether audio may be captured.
            if (call.method.name == "getProjection") {
                mock(call.method.returnType) { inner -> if (inner.method.name == "canProjectAudio") true else RETURNS_DEFAULTS.answer(inner) }
            } else {
                RETURNS_DEFAULTS.answer(call)
            }
        }
        val capturer = ScreenAudioCapturer(projection) { throw IllegalArgumentException("$secret configurator") }
        assertFalse(capturer.initAudioRecord(AudioFormat.ENCODING_PCM_16BIT, 1, 16_000))

        // Other Rooms (their own traces), refused at the handshake. Network text names addresses:
        // synthetic ones here, as a device's LAN address and port would appear.
        val address = "/198.51.100.7 (port 4371) from /192.0.2.16 (port 60704)"
        val validationFailed = refusedHandshake(secret) { throw SocketTimeoutException("$secret validation failed to connect to $address") }
        val validationAnswered = refusedHandshake(secret) { request ->
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(401).message("")
                .body("$secret body 198.51.100.7:4371".toResponseBody()).build()
        }

        assertFalse(isTrustedRegionUrl("https://region host/$secret region"))
        return listOf(validationFailed, validationAnswered)
    }

    /**
     * Answers the peer sends for requests this client never made: a response and an ack by packet,
     * a response by data stream (v2), and a data stream on a topic without a handler. The IDs and
     * the topic are the peer's text: [secret] marks them.
     */
    private suspend fun TestScope.peerAnswers(channel: MockDataChannel, secret: String) {
        fun packet(build: LivekitModels.DataPacket.Builder.() -> Unit) =
            LivekitModels.DataPacket.newBuilder().setParticipantIdentity(TestData.REMOTE_PARTICIPANT.identity).apply(build).build().toDataChannelBuffer()
        channel.simulateBufferReceived(packet { rpcResponse = LivekitModels.RpcResponse.newBuilder().setRequestId("$secret rpcid").setPayload("x").build() })
        channel.simulateBufferReceived(packet { rpcAck = LivekitModels.RpcAck.newBuilder().setRequestId("$secret ackid").build() })
        for ((topic, attributes) in listOf(
            RPC_RESPONSE_DATA_STREAM_TOPIC to mapOf(RpcRequestAttrs.REQUEST_ID to "$secret streamid"),
            "$secret topic" to emptyMap(),
            "$secret byte-topic" to emptyMap()
        )) {
            val id = UUID.randomUUID().toString()
            channel.simulateBufferReceived(
                packet {
                    streamHeader = DataStream.Header.newBuilder().setStreamId(id).setTopic(topic).putAllAttributes(attributes)
                        .apply {
                            if (topic == "$secret byte-topic") {
                                setByteHeader(DataStream.ByteHeader.getDefaultInstance())
                            } else {
                                setTextHeader(DataStream.TextHeader.newBuilder().setOperationType(DataStream.OperationType.CREATE))
                            }
                        }.build()
                },
            )
            channel.simulateBufferReceived(packet { streamChunk = DataStream.Chunk.newBuilder().setStreamId(id).setChunkIndex(0).setContent(ByteString.copyFromUtf8("x")).build() })
            channel.simulateBufferReceived(packet { streamTrailer = DataStream.Trailer.newBuilder().setStreamId(id).build() })
        }
        // Streams cross into the Rust core and back on its threads.
        awaitCondition(10_000, "the data streams' warnings") {
            synchronized(appLog) { listOf("streamid", "topic", "byte-topic").all { d -> appLog.any { "$secret $d" in it.second } } }
        }

        // This client's own call, answered before its ack: that ack, and a repeated response, are
        // late answers to a settled request. The app still sees them at ERROR.
        val publisher = (component.rtcEngine().getPublisherPeerConnection() as MockPeerConnection)
            .dataChannels[RTCEngine.RELIABLE_DATA_CHANNEL_LABEL] as MockDataChannel
        val sent = publisher.sentBuffers.size
        component.rtcEngine().client.serverVersion = Semver("1.8.0") // the mock's resume answer carries no server info
        val call = async { room.localParticipant.performRpc(Participant.Identity(TestData.REMOTE_PARTICIPANT.identity), "late", "x") }
        testScheduler.runCurrent()
        val id = publisher.sentBuffers.drop(sent).map { LivekitModels.DataPacket.parseFrom(ByteString.copyFrom(it.data.duplicate())) }
            .single { it.hasRpcRequest() }.rpcRequest.id
        channel.simulateBufferReceived(packet { rpcResponse = LivekitModels.RpcResponse.newBuilder().setRequestId(id).setPayload("y").build() })
        testScheduler.advanceUntilIdle()
        assertEquals("y", call.await())
        channel.simulateBufferReceived(packet { rpcAck = LivekitModels.RpcAck.newBuilder().setRequestId(id).build() })
        channel.simulateBufferReceived(packet { rpcResponse = LivekitModels.RpcResponse.newBuilder().setRequestId(id).setPayload("y").build() })
        testScheduler.advanceUntilIdle()
        channel.simulateBufferReceived(
            packet { rpcResponse = LivekitModels.RpcResponse.newBuilder().setRequestId(id).setError(LivekitModels.RpcError.getDefaultInstance()).build() }
        )
        testScheduler.advanceUntilIdle()
        assertEquals(List(3) { LoggingLevel.ERROR }, synchronized(appLog) { appLog.filter { id in it.second }.map { it.first } })
    }

    /**
     * Synthetic sentinels through each bridge's real entry: WebRTC's log callback at error and
     * warning, with its console logging off and on; SDK info, and an SDK warning with the
     * console off; the audio device module's playout callbacks and SDP attributes the parser
     * rejects, each detail starting with [secret].
     */
    private fun bridgeSentinels(marker: String, secret: String) {
        val webRtcLogging = LiveKit.enableWebRTCLogging
        try {
            LiveKit.enableWebRTCLogging = false
            // A native line and a Java reporter's: only where each was logged is exported.
            onWebRtcLog("(sentinel.cc:42): $marker webrtc-error $secret webrtc 198.51.100.7", Logging.Severity.LS_ERROR, "libjingle")
            onWebRtcLog("$marker webrtc-error $secret webrtc-java", Logging.Severity.LS_ERROR, "SentinelJava")
            onWebRtcLog("$marker webrtc-warning", Logging.Severity.LS_WARNING, "sentinel.cc")
            LiveKit.enableWebRTCLogging = true
            onWebRtcLog("$marker webrtc-console", Logging.Severity.LS_WARNING, "sentinel.cc")
        } finally {
            LiveKit.enableWebRTCLogging = webRtcLogging
        }
        LKLog.i { "$marker sdk-info" }
        val console = LKLog.loggingLevel
        LKLog.loggingLevel = LoggingLevel.OFF
        try {
            LKLog.w { "$marker sdk-console-off" }
        } finally {
            LKLog.loggingLevel = console
        }
        // WebRTC's own playout reporter: it logs the platform text through WebRTC's logger, then
        // calls the module's callback. Both reach the bridges as on a device.
        upstreamPlayoutError("$secret adm runtime 198.51.100.7") {
            // The public Java logger, open to any code: any tag and text, even shaped like a native line.
            Logging.e("$secret-tag", "($secret-site:7): $marker webrtc-error app")
        }
        val sdp = "v=0\r\no=- 0 0 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n" +
            "a=rtpmap:$secret sdp\r\na=fmtp:$secret-sdp\r\na=extmap:$secret sdp\r\n"
        val media = SdpFactory.getInstance().createSessionDescription(sdp).getMediaDescriptions(true).filterIsInstance<MediaDescription>().single()
        assertEquals(0, media.getRtps().size + media.getFmtps().size + media.getExts().size)
    }

    /**
     * Calls `WebRtcAudioTrack.reportWebRtcAudioTrackError`, WebRTC's playout error reporter, with
     * [detail] and this SDK's callback, then [alsoLog], its logger injected as [io.livekit.android.dagger.RTCModule] does.
     */
    private fun upstreamPlayoutError(detail: String, alsoLog: () -> Unit) {
        withWebRtcLogger(Loggable(::onWebRtcLog)) {
            val reporter = Class.forName("livekit.org.webrtc.audio.WebRtcAudioTrack")
            val app = ApplicationProvider.getApplicationContext<Application>()
            val audio = app.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
            val track = reporter.declaredConstructors.single { it.parameterCount == 8 }.apply { isAccessible = true }
                .newInstance(app, audio, null, audioTrackErrors(), null, null, false, false)
            reporter.getDeclaredMethod("reportWebRtcAudioTrackStartError", JavaAudioDeviceModule.AudioTrackStartErrorCode::class.java, String::class.java)
                .apply { isAccessible = true }.invoke(track, JavaAudioDeviceModule.AudioTrackStartErrorCode.AUDIO_TRACK_START_EXCEPTION, "$detail start")
            reporter.getDeclaredMethod("reportWebRtcAudioTrackError", String::class.java).apply { isAccessible = true }.invoke(track, detail)
            alsoLog()
        }
    }

    private fun withWebRtcLogger(logger: Loggable, block: () -> Unit) {
        val logging = Logging::class.java
        logging.getDeclaredMethod("injectLoggable", Loggable::class.java, Logging.Severity::class.java).apply { isAccessible = true }
            .invoke(null, logger, Logging.Severity.LS_VERBOSE)
        try {
            block()
        } finally {
            logging.getDeclaredMethod("deleteInjectedLoggable").apply { isAccessible = true }.invoke(null)
        }
    }

    /** One off-camera bind failure for each logger configuration, including a callback that throws. */
    private suspend fun expectCameraBindFailures(secret: String, before: OtlpFile) {
        val rawBind = IllegalArgumentException("$secret camera")
        val loggerFailure = IllegalStateException("WebRTC logger failed")
        val webRtcOnly = mutableListOf<Triple<String, Logging.Severity, String>>()
        val localLevel = LKLog.loggingLevel
        val thrownByLogger = try {
            LKLog.loggingLevel = LoggingLevel.OFF
            runCatching {
                withWebRtcLogger(Loggable { message, severity, tag ->
                    if (severity == Logging.Severity.LS_ERROR) {
                        webRtcOnly += Triple(tag, severity, message)
                        throw loggerFailure
                    }
                }) { CameraXFailureControl.failOffCameraThread(context, rawBind) {} }
            }.exceptionOrNull()
        } finally {
            LKLog.loggingLevel = localLevel
        }
        val bridgedBind = IllegalStateException("$secret bridged camera")
        val sessionFailure = IllegalArgumentException("session callback failed")
        val bridgeEnabled = LiveKit.enableWebRTCLogging
        try {
            LiveKit.enableWebRTCLogging = true
            withWebRtcLogger(Loggable(::onWebRtcLog)) {
                val thrown = assertThrows(IllegalArgumentException::class.java) {
                    CameraXFailureControl.failOffCameraThread(context, bridgedBind) { throw sessionFailure }
                }
                assertSame(sessionFailure, thrown)
            }
        } finally {
            LiveKit.enableWebRTCLogging = bridgeEnabled
        }

        fun webRtcErrors(file: OtlpFile) = file.logs.count { it.attributes["lk.log.source"] == "webrtc" && it.severity == SEVERITY_ERROR }
        val otlp = flushed { file -> file.logs.any { it.body == "Failed to open camera: IllegalStateException" } }
        assertEquals(webRtcErrors(before), webRtcErrors(otlp))
        assertEquals(listOf(Triple("CameraXSession", Logging.Severity.LS_ERROR, "Error: Failed to open camera: $rawBind")), webRtcOnly)
        assertSame(loggerFailure, thrownByLogger)
        val localCamera = synchronized(appLog) { appLog.filter { it.second.contains("$secret bridged camera") } }
        assertEquals(
            listOf(
                LoggingLevel.ERROR to "Failed to open camera $bridgedBind",
                LoggingLevel.ERROR to "CameraXSession: Error: Failed to open camera: $bridgedBind null",
            ),
            localCamera,
        )
        for (error in listOf(rawBind, bridgedBind)) {
            assertEquals(listOf(SEVERITY_ERROR), otlp.logs.filter { it.body == "Failed to open camera: ${error.javaClass.simpleName}" }.map { it.severity })
        }
        // A separate public error with the very same tag and text still qualifies.
        withWebRtcLogger(Loggable(::onWebRtcLog)) {
            Logging.e("CameraXSession", "Error: Failed to open camera: $bridgedBind")
        }
        assertEquals(webRtcErrors(before) + 1, webRtcErrors(flushed { webRtcErrors(it) > webRtcErrors(before) }))
    }

    /** Each bridge's threshold and route, in the collector and the app's logger. */
    private fun expectBridges(otlp: OtlpFile, marker: String, secret: String, processTrace: String) {
        fun exported(body: String) = otlp.logs.filter { it.body == body }
        // A native line, a Java reporter, two playout failures and an app's Logging.e.
        val webRtc = otlp.logs.filter { it.attributes["lk.log.source"] == "webrtc" }
        assertEquals(
            "WebRTC's errors: ERROR on the process trace",
            List(5) { Triple(SEVERITY_ERROR, processTrace, Telemetry.WEBRTC_ERROR) },
            webRtc.map { Triple(it.severity, it.traceId, it.body) }
        )
        assertEquals("never a WebRTC tag or site", emptyList<String>(), webRtc.mapNotNull { it.attributes["lk.log.logger"] ?: it.attributes["code.file.path"] })
        assertTrue("no WebRTC text exported", otlp.logs.none { it.body?.contains("$marker webrtc") == true })
        for (body in listOf("webrtc-warning", "webrtc-console", "sdk-info")) {
            assertEquals("below the floor, never exported: $body", emptyList<Int>(), exported("$marker $body").map { it.severity })
        }
        assertEquals("the console's level never gates the export", listOf(SEVERITY_WARN), exported("$marker sdk-console-off").map { it.severity })
        fun app(text: String) = synchronized(appLog) { appLog.filter { text in it.second }.map { it.first } }
        assertEquals("WebRTC's console logging off", emptyList<LoggingLevel>(), app("$marker webrtc-error") + app("$marker webrtc-warning"))
        // The upstream reporter's full text: the app's logger at ERROR, through the module's callback.
        assertEquals(listOf(LoggingLevel.ERROR), app("onWebRtcAudioTrackError: $secret adm runtime"))
        assertEquals("WebRTC's console logging on", listOf(LoggingLevel.WARN), app("$marker webrtc-console"))
        assertEquals("below the app's level", emptyList<LoggingLevel>(), app("$marker sdk-info") + app("$marker sdk-console-off"))
        // The audio device module and SDP parser: their level, the native or peer text only locally.
        assertEquals(listOf(LoggingLevel.ERROR, LoggingLevel.ERROR), app("$secret adm"))
        assertTrue("the reporter's address never exported", otlp.logs.none { it.body?.contains("198.51.100.7") == true })
        assertEquals(emptyList<Int>(), exported("onWebRtcAudioTrackStartError: AUDIO_TRACK_START_EXCEPTION").map { it.severity })
        assertEquals(emptyList<Int>(), exported("onWebRtcAudioTrackError").map { it.severity })
        assertEquals(
            "the rejected attributes, at WARN in the app's logger",
            listOf(LoggingLevel.WARN, LoggingLevel.WARN, LoggingLevel.WARN),
            synchronized(appLog) { appLog.filter { "could not parse" in it.second && secret in it.second }.map { it.first } },
        )
        for (attribute in listOf("rtpmap", "fmtp", "extmap")) {
            assertEquals(listOf(SEVERITY_WARN), exported("Could not parse an SDP $attribute attribute").map { it.severity })
        }
        // The publishes that failed: ERROR in the app's logger too.
        assertEquals(listOf(LoggingLevel.ERROR), app("$secret trackid"))
        assertEquals(listOf(LoggingLevel.ERROR), app("Failed to add track"))
    }

    /** A Room of its own whose websocket handshake the server refuses, while the validation request gets [validation]. */
    private suspend fun TestScope.refusedHandshake(secret: String, validation: (Request) -> Response): String {
        val other = DaggerTestLiveKitComponent.factory().create(context, TestCoroutinesModule(coroutineRule.dispatcher))
        val otherRoom = other.roomFactory().create(context)
        val trace = checkNotNull(otherRoom.telemetryScope).traceId()
        TestWebModule.answer = validation
        try {
            val attempt = launch { runCatching { otherRoom.connect(TestData.EXAMPLE_URL, "token") } }
            otherRoom::state.flow.first { it == Room.State.CONNECTING }
            testScheduler.runCurrent()
            val ws = other.websocketFactory()
            val refused = Response.Builder().request(ws.request).code(403).protocol(Protocol.HTTP_1_1).message("$secret status 198.51.100.7").build()
            val error = IOException("$secret websocket failed to connect to /198.51.100.7:4371")
            ws.listener.onFailure(ws.ws, error, refused)
            val actual = synchronized(appLog) { appLog.last { it.second.contains(error.toString()) } }
            assertEquals(LoggingLevel.ERROR, actual.first)
            assertTrue(actual.second == "websocket failure: $refused $error" || actual.second == "websocket failure: $secret body 198.51.100.7:4371 $error")
            attempt.join()
            return trace
        } finally {
            TestWebModule.answer = null
        }
    }

    private suspend fun expectOptOut(marker: String, secret: String) {
        // Opt-out: what was not yet sent is deleted, nothing is collected afterwards. The control:
        // the same Room's event, flushed before the opt-out, ships.
        val pending = newRoom()
        pending.emitTelemetryEvent("$marker.shipped")
        val shipped: (OtlpFile) -> Boolean = { file -> file.logs.any { it.eventName == "custom.$marker.shipped" } }
        assertTrue("before the opt-out a Room's event ships", shipped(flushed(shipped)))
        pending.emitTelemetryEvent("$marker.pending")
        LiveKit.disableTelemetry()
        assertNull("the opt-out is in effect when it returns", telemetryScope())
        pending.emitTelemetryEvent("$marker.after")
        val later = newRoom()
        assertNull("a Room created after the opt-out collects nothing", later.telemetryScope)
        later.emitTelemetryEvent("$marker.later")
        val names = flushed().logs.map { it.eventName }
        for (event in listOf("pending", "after", "later")) {
            assertFalse("$event: deleted or never collected, never uploaded", "custom.$marker.$event" in names)
        }
        withTimeout(20_000) { Telemetry.cleanUpFinished.await() } // the opt-out never waits for it
        assertFalse("app text never reaches the collector, the opt-out's flush included", capture.readText().contains(secret))
        assertEquals("the on-disk cache is purged", emptyList<String>(), Telemetry.storageDirectory(context).list()?.toList().orEmpty())
    }

    /** Ships what the core holds and reads back what the collector wrote since the pipeline started. */
    private suspend fun flushed(until: (OtlpFile) -> Boolean = { true }): OtlpFile {
        for (attempt in 1..5) {
            withContext(Dispatchers.IO) {
                // Each flush uploads a few batches: repeat until none is left.
                for (i in 0 until 10) {
                    telemetryFlush()
                    if ((telemetryStats()?.cachedBatches ?: 0uL) == 0uL) break
                }
            }
            Thread.sleep(2000) // the collector's file write
            assertTrue("$capture: this run's collector writes LK_TELEMETRY_CAPTURE", capture.isFile)
            val file = OtlpFile(capture, since = startNs)
            if (until(file) && !file.partial) return file
            if (attempt == 5) {
                assertFalse("$capture: the collector's last write never completed", file.partial)
                return file
            }
        }
        error("unreachable")
    }

    /** OS changes Robolectric can drive through the real callbacks, and events posted where it cannot. */
    private fun postDeviceChanges() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        TelemetryCameraEvents.onCameraDisconnected()
        // A capture start fails, and the audio device module calls back twice for it: one record.
        // The prewarmer stands in for the module, which the mocks do not run, on the Room's own
        // capture as the SDK wires a real module's.
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val capture = room.localParticipant.microphoneCapture
        val track = room.localParticipant.getOrCreateDefaultAudioTrack()
        LocalAudioTrack::class.java.getDeclaredField("audioRecordPrewarmer").apply { isAccessible = true }.set(
            track,
            object : AudioRecordPrewarmer {
                override fun prewarm(options: LocalAudioTrackOptions) = repeat(2) { capture.failed() }
                override fun stop() {}
            }.reportingTo(capture),
        )
        track.prewarm() // permitted: `other`
        track.stopPrewarm()
        // Without the permissions: a track allocated and never started reports nothing, nor does a
        // late callback of the earlier start; each start of the cached track reports its denial.
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        room.localParticipant.createAudioTrack()
        capture.failed()
        repeat(2) {
            val cached = room.localParticipant.getOrCreateDefaultAudioTrack()
            assertTrue("the cached track", cached === track)
            cached.prewarm()
            cached.stopPrewarm()
        }
        // Another Room's module starting alongside an open start of this Room's: one denial each,
        // whatever order their callbacks come in.
        val other = newRoom().localParticipant.microphoneCapture
        capture.starting()
        other.starting()
        repeat(2) {
            capture.failed()
            other.failed()
        }
        repeat(2) { assertTrue(runCatching { room.localParticipant.createVideoTrack() }.exceptionOrNull() is SecurityException) }
        // No audio switch in the mocks (NoAudioHandler): posted the way its listeners would.
        Telemetry.deviceEvent(DeviceEvent.AudioRouteChanged(listOf(AudioOutput.SPEAKER), AudioRouteReason.UNKNOWN))
        Telemetry.deviceEvent(DeviceEvent.AudioInterruption(began = true))
        Thread.sleep(500)
    }

    /** Another Room, from its own component as each [LiveKit.create] would: Rooms of one component share singletons. */
    private fun newRoom() = DaggerTestLiveKitComponent.factory().create(context, TestCoroutinesModule(coroutineRule.dispatcher)).roomFactory().create(context)

    private fun setMediaCounters(received: Long, sent: Long) {
        val inbound = mapOf("kind" to "audio", "trackIdentifier" to REMOTE_TRACK_ID, "bytesReceived" to BigInteger.valueOf(received), "packetsReceived" to received / 120)
        getSubscriberPeerConnection().statsReport = report(RTCStats(0, "inbound-rtp", "IN", inbound))
        getPublisherPeerConnection().statsReport = report(
            RTCStats(0, "media-source", "MS", mapOf("kind" to "audio", "trackIdentifier" to TestData.LOCAL_TRACK_PUBLISHED.trackPublished.cid)),
            RTCStats(0, "outbound-rtp", "OUT", mapOf("kind" to "audio", "mediaSourceId" to "MS", "bytesSent" to BigInteger.valueOf(sent), "packetsSent" to sent / 100)),
        )
    }

    private fun okio.ByteString.isAddTrack() = LivekitRtc.SignalRequest.parseFrom(toByteArray()).hasAddTrack()

    private fun report(vararg stats: RTCStats) = RTCStatsReport(System.currentTimeMillis() * 1000L, stats.associateBy { it.id })

    private fun List<OtlpFile.Span>.single(name: String) =
        filter { it.name == name }.also { assertEquals("one $name: ${map { span -> span.name }}", 1, it.size) }.first()

    companion object {
        private const val FRAME_METADATA_TRACK_NAME = "LK_TEST_FRAME_METADATA_TRACK_CANARY"
        private const val ANDROID = "livekit-client-android"
        private const val REMOTE_TRACK_ID = "remote_audio"
        private const val SEVERITY_WARN = 13
        private const val SEVERITY_ERROR = 17
        private const val UNSUPPORTED_FORMAT = 77
        private val DEVICE_EVENTS = listOf("lk.device.capture.failed", "lk.device.audio_route.changed", "lk.device.audio.interruption")
    }
}

/**
 * What the collector wrote: OTLP/JSON, one export request per line, from [since] (Unix nanoseconds)
 * on. A line that does not parse fails the read, except a last line still being written.
 */
class OtlpFile(file: File, since: Long) {
    class Log(
        val eventName: String,
        val body: String?,
        val traceId: String,
        val spanId: String,
        val severity: Int,
        val attributes: Map<String, String>,
        val resource: Map<String, String>,
        val timeNs: Long,
    )

    /** [events] are the span's checkpoints (`ws_open`, `first_media`, `attempt 1 quick`, ...). */
    class Span(val name: String, val traceId: String, val spanId: String, val attributes: Map<String, String>, val events: List<String>)

    val logs = mutableListOf<Log>()
    val spans = mutableListOf<Span>()

    /** The file ends in a line without its newline: the collector's write in progress, read next time. */
    val partial: Boolean

    init {
        val text = file.readText()
        val complete = text.substring(0, text.lastIndexOf('\n') + 1)
        partial = complete.length < text.length
        for ((index, line) in complete.split('\n').withIndex()) {
            if (line.isEmpty()) continue
            // Every complete line must parse: a broken one is corruption, never skipped.
            val request = try {
                Json.parseToJsonElement(line).jsonObject
            } catch (e: IllegalArgumentException) {
                throw AssertionError("${file.path} line ${index + 1} is not an OTLP/JSON request: ${line.take(200)}", e)
            }
            for (resource in request.array("resourceLogs").map { it.jsonObject }) {
                val described = attributes(resource["resource"]?.jsonObject?.get("attributes"))
                for (scope in resource.array("scopeLogs").map { it.jsonObject }) {
                    for (r in scope.array("logRecords").map { it.jsonObject }) {
                        val time = r.long("timeUnixNano")
                        if (time < since) continue
                        logs += Log(
                            eventName = r.string("eventName") ?: "",
                            body = r["body"]?.jsonObject?.string("stringValue"),
                            traceId = r.string("traceId") ?: "",
                            spanId = r.string("spanId") ?: "",
                            severity = r["severityNumber"]?.jsonPrimitive?.intOrNull ?: 0,
                            attributes = attributes(r["attributes"]),
                            resource = described,
                            timeNs = time,
                        )
                    }
                }
            }
            for (scope in request.children("resourceSpans", "scopeSpans")) {
                for (s in scope.array("spans").map { it.jsonObject }) {
                    if (s.long("startTimeUnixNano") < since) continue
                    spans += Span(
                        name = s.string("name") ?: "",
                        traceId = s.string("traceId") ?: "",
                        spanId = s.string("spanId") ?: "",
                        attributes = attributes(s["attributes"]),
                        events = s.array("events").mapNotNull { it.jsonObject.string("name") },
                    )
                }
            }
        }
    }

    private fun JsonObject.children(resources: String, scopes: String) = array(resources).flatMap { it.jsonObject.array(scopes) }.map { it.jsonObject }

    private fun JsonObject.array(key: String): List<JsonElement> = this[key]?.jsonArray ?: emptyList()

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.long(key: String): Long = string(key)?.toLongOrNull() ?: 0L

    /** OTLP/JSON attributes (`[{key, value: {stringValue | intValue | boolValue | doubleValue}}]`) as strings. */
    private fun attributes(value: JsonElement?): Map<String, String> =
        (value?.jsonArray ?: emptyList()).mapNotNull { pair ->
            val entry = pair.jsonObject
            val key = entry.string("key") ?: return@mapNotNull null
            val any = entry["value"]?.jsonObject ?: return@mapNotNull null
            val text = any.string("stringValue")
                ?: any.string("intValue")
                ?: any["boolValue"]?.jsonPrimitive?.booleanOrNull?.toString()
                ?: any.string("doubleValue")
                ?: return@mapNotNull null
            key to text
        }.toMap()
}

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

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.protobuf.CodedInputStream
import com.google.protobuf.WireFormat
import io.livekit.android.ConnectOptions
import io.livekit.android.audio.AudioHandler
import io.livekit.android.events.RoomEvent
import io.livekit.android.room.ReconnectType
import io.livekit.android.room.Room
import io.livekit.android.room.participant.LocalParticipant
import io.livekit.android.room.track.RemoteTrackPublication
import io.livekit.android.test.MockE2ETest
import io.livekit.android.test.mock.MockAudioStreamTrack
import io.livekit.android.test.mock.MockMediaStream
import io.livekit.android.test.mock.MockRtpReceiver
import io.livekit.android.test.mock.TestData
import io.livekit.android.test.mock.createMediaStreamId
import io.livekit.android.test.mock.room.track.createMockLocalAudioTrack
import io.livekit.android.test.util.toDataChannelBuffer
import io.livekit.android.util.LKLog
import io.livekit.android.util.LoggingLevel
import io.livekit.android.util.flow
import io.livekit.ffi.telemetryConfigure
import io.livekit.ffi.telemetryFlush
import io.livekit.ffi.telemetryStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext
import livekit.LivekitModels.DataPacket
import livekit.LivekitModels.DataStream
import livekit.LivekitRtc
import livekit.org.webrtc.RTCStats
import livekit.org.webrtc.RTCStatsReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uniffi.livekit_telemetry.ExportRequest
import uniffi.livekit_telemetry.ExportResponse
import uniffi.livekit_telemetry.Sdk
import uniffi.livekit_telemetry.TelemetryConfig
import uniffi.livekit_telemetry.TelemetryResource
import uniffi.livekit_telemetry.TelemetryTransport
import java.net.URI
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext

/**
 * One Room reused across two LiveKit Cloud projects, on the real core with an in-memory sink per
 * project: each project's records carry only its own room and participant, under its own token.
 * Its own class: the pipeline is process-wide, and every test class runs in its own JVM.
 */
@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
class TelemetryProjectSwitchTest : MockE2ETest() {
    @get:Rule
    val pipeline = object : ExternalResource() {
        override fun before() {
            // An endpoint override sends every project's records to one collector: nothing to tell apart.
            assumeTrue("LK_TELEMETRY_ENDPOINT unset", System.getenv("LK_TELEMETRY_ENDPOINT") == null)
            // The pipeline is process-wide: configured once per JVM, and each test uses its own projects.
            if (configured) return
            configured = true
            val app = ApplicationProvider.getApplicationContext<Application>()
            val transport = object : TelemetryTransport {
                override suspend fun send(request: ExportRequest): ExportResponse {
                    val uri = URI(request.url)
                    val project = projects.singleOrNull { it.host == uri.host && uri.scheme == "https" }
                    val auth = request.headers.entries.singleOrNull { it.key.equals("Authorization", true) }?.value
                    synchronized(misrouted) {
                        if (project == null || auth != "Bearer ${project.token}") misrouted += "${uri.host} ${auth?.takeLast(8)}"
                    }
                    val gzip = request.headers.entries.any { it.key.equals("Content-Encoding", true) && it.value.contains("gzip") }
                    val body = if (gzip) GZIPInputStream(request.body.inputStream()).readBytes() else request.body
                    project?.records?.let { synchronized(it) { it += Otlp.records(body, spans = "/logs" !in uri.path) } }
                    return ExportResponse(200u, emptyMap(), ByteArray(0))
                }
            }
            val sdk = TelemetryResource(Sdk.ANDROID, "test", "android", "test", "test")
            telemetryConfigure(TelemetryConfig(sdk = sdk, storageDir = Telemetry.storageDirectory(app).path), transport, emptyList())
            Telemetry.installed = true
        }
    }

    @Test
    fun aStreamHandlerFinishingAfterRoomReuseOnlyLogsLocally() = runTest {
        val a = projects[6]
        val b = projects[7]
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val local = CopyOnWriteArrayList<Throwable?>()
        val logger = LKLog.logger
        val level = LKLog.loggingLevel
        val previous = IllegalStateException("previous handler")
        val current = IllegalStateException("current handler")
        LKLog.logger = object : LKLog.Logger {
            override fun log(priority: LoggingLevel, t: Throwable?, message: String) {
                if (priority == LoggingLevel.ERROR && message == "Unhandled exception when invoking stream handler!") local += t
            }
        }
        LKLog.loggingLevel = LoggingLevel.ERROR
        try {
            room.registerTextStreamHandler("test") { reader, _ ->
                if (reader.info.id == "old") {
                    entered.countDown()
                    check(resume.await(15, TimeUnit.SECONDS))
                    throw previous
                }
                throw current
            }
            fun sendHeader(id: String) {
                val header = DataStream.Header.newBuilder().setStreamId(id).setTopic("test").setTextHeader(DataStream.TextHeader.getDefaultInstance())
                val packet = DataPacket.newBuilder().setParticipantIdentity(TestData.REMOTE_PARTICIPANT.identity).setStreamHeader(header).build()
                val channel = openIncomingDataChannel()
                channel.simulateBufferReceived(packet.toDataChannelBuffer())
                val trailer = packet.toBuilder().setStreamTrailer(DataStream.Trailer.newBuilder().setStreamId(id)).build()
                channel.simulateBufferReceived(trailer.toDataChannelBuffer())
            }
            val options = ConnectOptions(singlePeerConnection = singlePeerConnection)
            connectTo(a, event = false, options = options) { joinAs(a, others = true) }
            connectPeerConnection()
            sendHeader("old")
            awaitCondition(message = "A's stream handler entered") { entered.count == 0L }
            room.disconnect()
            awaitEndedSession()
            connectTo(b, event = false, options = options) { joinAs(b, others = true) }
            connectPeerConnection()
            resume.countDown()
            sendHeader("current")
            awaitCondition(message = "both app diagnostics arrived") { local.size == 2 }
            // The console callback precedes export. Wait for the handler jobs before flushing.
            val streams = Room::class.java.getDeclaredField("dataStreams").apply { isAccessible = true }.get(room)
            val workers = streams.javaClass.getDeclaredField("coroutineScope").apply { isAccessible = true }.get(streams) as CoroutineScope
            val jobs = workers.coroutineContext.job.children.toList()
            jobs.joinAll()
            room.disconnect()
            flush()
            assertEquals(setOf(previous, current), local.toSet())
            fun failures(p: Project) = synchronized(p.records) { p.records.filter { it.body == "Stream handler failed" }.map { it.identity } }
            assertEquals(emptyList<Pair<String?, String?>>(), failures(a))
            assertEquals(listOf(b.identity), failures(b))
        } finally {
            resume.countDown()
            LKLog.logger = logger
            LKLog.loggingLevel = level
        }
    }

    @Test
    fun aReusedRoomNeverCarriesThePreviousProjectsIdentity() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_SOFT_RECONNECT)
        val (a, b) = projects
        // App code that CONNECTING runs synchronously, the failed join included: it records for the attempt starting.
        var connecting = ""
        val handler = object : AudioHandler {
            override fun start() = room.emitTelemetryEvent("switch.$connecting.handler")
            override fun stop() {}
        }
        Room::class.java.getDeclaredField("audioHandler").apply { isAccessible = true }.set(room, handler)
        connecting = "a"

        // Project A: a call, ended by the app.
        connectTo(a) { joinAs(a) }
        connectPeerConnection()
        room.emitTelemetryEvent("switch.a.joined")
        room.disconnect()

        // Project B: joined, then an ordinary quick reconnect, then the end.
        connecting = "b"
        connectTo(b) { joinAs(b) }
        connectPeerConnection()
        room.emitTelemetryEvent("switch.b.joined")
        disconnectPeerConnection()
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        connectPeerConnection()
        testScheduler.advanceUntilIdle()
        room.emitTelemetryEvent("switch.b.reconnected")
        room.disconnect()

        // Project A again: the join fails (no local participant in the server's answer). Last: the
        // mocks cannot connect a Room again after a failed join.
        connecting = "a"
        connectTo(a, fails = true) { joinAs(a, participant = false) }
        flush()

        assertEquals("each project's uploads go to its host with its token", emptyList<String>(), misrouted)
        val aRecords = synchronized(a.records) { a.records.toList() }
        val bRecords = synchronized(b.records) { b.records.toList() }
        fun List<Otlp.Record>.named(name: String) = filter { it.name == name }.also { assertTrue("$name in ${map { r -> r.name }}", it.isNotEmpty()) }
        val none = null to null

        // Before a join, a record carries no room or participant: not the previous project's.
        for (record in aRecords.named("custom.switch.a.connecting") + bRecords.named("custom.switch.b.connecting") + aRecords.named("custom.switch.a.connecting.failed")) {
            assertEquals(record.toString(), none, record.identity)
        }
        // The handler's records: each attempt's own project, no identity yet, never the other sink.
        assertEquals(listOf(none, none), aRecords.named("custom.switch.a.handler").map { it.identity })
        assertEquals(listOf(none), bRecords.named("custom.switch.b.handler").map { it.identity })
        assertEquals(emptyList<String>(), (aRecords.filter { it.name == "custom.switch.b.handler" } + bRecords.filter { it.name == "custom.switch.a.handler" }).map { it.name })
        // Nothing of one project's reaches the other's sink.
        assertTrue("A's sink: ${aRecords.filter { it.identity != none && it.identity != a.identity }}", aRecords.all { it.identity == none || it.identity == a.identity })
        assertTrue("B's sink: ${bRecords.filter { it.identity != none && it.identity != b.identity }}", bRecords.all { it.identity == none || it.identity == b.identity })
        // Each session's own identity from its join on, its final disconnect and an ordinary reconnect included.
        for (record in aRecords.named("custom.switch.a.joined")) assertEquals(record.toString(), a.identity, record.identity)
        for (record in listOf("custom.switch.b.joined", "lk.reconnect", "custom.switch.b.reconnected").flatMap { bRecords.named(it) }) {
            assertEquals(record.toString(), b.identity, record.identity)
        }
        assertEquals(listOf(b.identity), bRecords.named("lk.room.disconnected").map { it.identity })
        assertEquals("A's call, then its failed join", setOf(a.identity, none), aRecords.named("lk.room.disconnected").map { it.identity }.toSet())
        val connects = aRecords.named("lk.connect").groupBy { it.attributes["lk.outcome"] == "ok" }
        assertEquals("A's joined attempt", listOf(a.identity), connects[true].orEmpty().map { it.identity })
        assertEquals("A's failed attempt", listOf(none), connects[false].orEmpty().map { it.identity })
    }

    /**
     * Attempt A's launch is held at its dispatch while the app disconnects and attempt B starts:
     * when A's caller returns, B's real core span is still open.
     */
    @Test
    fun anOlderAttemptNeverEndsANewerAttemptsSpan() = runTest {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = AtomicBoolean(true)
        val jobs = LinkedBlockingQueue<Runnable>()
        val held = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                jobs.add(block)
                if (first.compareAndSet(true, false)) {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
            }
        }
        Room::class.java.getDeclaredField("ioDispatcher").apply { isAccessible = true }.set(room, held)
        val a = projects[2]
        val callerA = launch(Dispatchers.Default) { runCatching { room.connect("wss://${a.host}", a.token) } }
        try {
            assertTrue("attempt A dispatched", entered.await(5, TimeUnit.SECONDS))
            val spanA = checkNotNull(component.rtcEngine().connectSpan)
            room.disconnect()
            assertTrue("the app's disconnect ends A", spanA.isEnded())
            val callerB = launch(start = CoroutineStart.UNDISPATCHED) { runCatching { room.connect("wss://${a.host}", a.token) } }
            try {
                // B can suspend joining A's cancelled scope. Finish A's queued job, keeping its
                // caller held in dispatch until B has enqueued its own connect job.
                jobs.take().run()
                awaitCondition(message = "attempt B dispatched") { jobs.isNotEmpty() }
                val spanB = checkNotNull(component.rtcEngine().connectSpan)
                assertTrue("B is its own attempt", spanB !== spanA && !spanB.isEnded())
                release.countDown()
                awaitCondition(5_000, "A's caller returned") { callerA.isCompleted }
                assertFalse("A's completion leaves B open", spanB.isEnded())
                assertEquals(Room.State.CONNECTING, room.state)
            } finally {
                callerB.cancel()
                room.disconnect()
                jobs.poll()?.run()
            }
        } finally {
            release.countDown()
            callerA.cancel()
        }
    }

    /**
     * A poll's report is read while the app unsubscribes, resubscribes and a late subscribed event
     * for the retired attachment arrives: one physical attachment completes one subscribe.
     */
    @Test
    fun aRetiredAttachmentNeverCompletesANewerSubscribe() = runTest {
        val b = projects[3]
        connectTo(b, event = false) { joinAs(b, others = true) }
        connectPeerConnection()
        val participant = room.remoteParticipants.values.single()
        val mediaId = "retired-media"
        room.onAddTrack(
            MockRtpReceiver.create(),
            MockAudioStreamTrack(id = mediaId),
            arrayOf(MockMediaStream(id = createMediaStreamId(TestData.REMOTE_PARTICIPANT.sid, TestData.REMOTE_AUDIO_TRACK.sid))),
        )
        val publication = participant.trackPublications[TestData.REMOTE_AUDIO_TRACK.sid] as RemoteTrackPublication
        val rtc = checkNotNull(component.rtcEngine().client.rtcTelemetry)
        val subscriber = getSubscriberPeerConnection()
        fun report(fields: Map<String, Any>) = RTCStatsReport(System.currentTimeMillis() * 1000L, mapOf("IN" to RTCStats(0, "inbound-rtp", "IN", fields)))
        val initial = mapOf<String, Any>("kind" to "audio", "trackIdentifier" to mediaId, "bytesReceived" to 1200L, "packetsReceived" to 10L)
        subscriber.statsReport = report(initial)
        withContext(Dispatchers.Default) { rtc.recordPeerStats() } // the control: the first subscribe gets its media

        val old = checkNotNull(publication.track)
        val fired = AtomicBoolean(false)
        val grown = initial + mapOf("bytesReceived" to 2400L, "packetsReceived" to 20L)
        // Read while the poll converts the report, after it took its attachments.
        val racing = object : Map<String, Any> by grown {
            override val entries: Set<Map.Entry<String, Any>>
                get() {
                    if (fired.compareAndSet(false, true)) {
                        val transitions = thread {
                            publication.setSubscribed(false)
                            publication.setSubscribed(true)
                            rtc.onEvent(RoomEvent.TrackSubscribed(room, old, publication, participant))
                        }
                        transitions.join(5_000)
                        check(!transitions.isAlive) { "the transitions did not finish" }
                    }
                    return grown.entries
                }
        }
        subscriber.statsReport = report(racing)
        withContext(Dispatchers.Default) { rtc.recordPeerStats() }
        assertTrue("the interleaving ran", fired.get())
        room.disconnect()
        flush()

        val subscribes = synchronized(b.records) { b.records.filter { it.name == "lk.subscribe" && it.attributes["lk.track_id"] == publication.sid } }
        assertEquals("both subscribe attempts: $subscribes", 2, subscribes.size)
        assertEquals("completed: $subscribes", 1, subscribes.count { it.attributes["lk.outcome"] == "ok" && "first_media" in it.events })
        assertTrue("the retired attachment's late subscribed event: $subscribes", subscribes.single { "first_media" !in it.events }.events.none { it == "subscribed" })
    }

    /**
     * A publish waits for the server's answer when the app disconnects: a stop, so a debug line,
     * nothing exported and a cancelled span. The publish still fails as before.
     */
    @Test
    fun aDisconnectStopsAPendingPublishWithoutAnError() = runTest {
        val p = projects[4]
        val (published, failure, appLog) = pendingPublishEndedBy(p) { room.disconnect() }
        flush()

        assertFalse(published)
        assertEquals("pending track aborted", failure.cause?.message)
        assertTrue("the stop carries its cancellation: ${failure.chain()}", failure.chain().any { it is CancellationException })
        assertEquals(listOf(LoggingLevel.DEBUG), appLog.levels("Add track stopped by Room.disconnect()"))
        assertEquals(emptyList<LoggingLevel>(), appLog.levels("Failed to add track"))
        val records = synchronized(p.records) { p.records.toList() }
        assertEquals(records.filter { "track" in it.body }.map { it.body }.toString(), 0, records.count { "track" in it.body })
        assertEquals(listOf("cancelled" to null), records.publishes())
    }

    /** The control: the same pending publish ended by a server leave stays an error, exported, with a failed span. */
    @Test
    fun aServerLeaveFailsAPendingPublishWithAnError() = runTest {
        val p = projects[5]
        val (published, failure, appLog) = pendingPublishEndedBy(p) { simulateMessageFromServer(TestData.LEAVE) }
        flush()

        assertFalse(published)
        assertEquals("pending track aborted", failure.cause?.message)
        assertTrue("a server leave carries none: ${failure.chain()}", failure.chain().none { it is CancellationException })
        assertEquals(emptyList<LoggingLevel>(), appLog.levels("Add track stopped by Room.disconnect()"))
        assertEquals(listOf(LoggingLevel.ERROR), appLog.levels("Failed to add track"))
        val records = synchronized(p.records) { p.records.toList() }
        assertEquals(1, records.count { it.body == "Failed to add the track on the server: PublishException" })
        assertEquals(listOf("error" to "PublishException"), records.publishes())
    }

    /**
     * Connects to [project], publishes a microphone while the server holds back its answer, then
     * runs [end]: the publish's result, the exception its listener got, and what the app's logger saw.
     */
    private suspend fun TestScope.pendingPublishEndedBy(project: Project, end: () -> Unit): Triple<Boolean, Exception, List<Pair<LoggingLevel, String>>> {
        val appLog = mutableListOf<Pair<LoggingLevel, String>>()
        val appLogger = LKLog.logger
        val consoleLevel = LKLog.loggingLevel
        LKLog.logger = object : LKLog.Logger {
            override fun log(priority: LoggingLevel, t: Throwable?, message: String) {
                synchronized(appLog) { appLog += priority to message }
            }
        }
        LKLog.loggingLevel = LoggingLevel.VERBOSE
        // The mock server answers an AddTrack at once: held back, so the publish stays pending.
        val holdAddTrack: (LivekitRtc.SignalRequest) -> Boolean = { it.hasAddTrack() }
        wsFactory.registerSignalRequestHandler(holdAddTrack)
        val failures = mutableListOf<Exception>()
        val listener = object : LocalParticipant.PublishListener {
            override fun onPublishFailure(exception: Exception) {
                synchronized(failures) { failures += exception }
            }
        }
        try {
            connectTo(project, event = false) { joinAs(project) }
            connectPeerConnection()
            val publish = async { room.localParticipant.publishAudioTrack(createMockLocalAudioTrack(), publishListener = listener) }
            awaitCondition(5_000, "the publish asks the server") {
                testScheduler.runCurrent()
                wsFactory.ws.sentRequests.any { LivekitRtc.SignalRequest.parseFrom(it.toByteArray()).hasAddTrack() }
            }
            end()
            val published = publish.await()
            return Triple(published, synchronized(failures) { failures.single() }, synchronized(appLog) { appLog.toList() })
        } finally {
            wsFactory.unregisterSignalRequestHandler(holdAddTrack)
            LKLog.logger = appLogger
            LKLog.loggingLevel = consoleLevel
        }
    }

    private fun Throwable.chain() = generateSequence(this) { it.cause }.toList()

    private fun List<Pair<LoggingLevel, String>>.levels(text: String) = filter { it.second == text }.map { it.first }

    /** Each publish span's outcome and error type. */
    private fun List<Otlp.Record>.publishes() = filter { it.name == "lk.publish" }.map { it.attributes["lk.outcome"] to it.attributes["error.type"] }

    private suspend fun flush() = withContext(Dispatchers.IO) {
        repeat(10) {
            telemetryFlush()
            if ((telemetryStats()?.cachedBatches ?: 0uL) == 0uL) return@withContext
        }
    }

    /** Starts [Room.connect] to [project], records an event while it is connecting, then lets [server] answer. */
    private suspend fun TestScope.connectTo(
        project: Project,
        fails: Boolean = false,
        event: Boolean = true,
        options: ConnectOptions = ConnectOptions(),
        server: suspend () -> Unit,
    ) {
        val job = coroutineRule.scope.launch {
            val result = runCatching { room.connect("wss://${project.host}", project.token, options) }
            assertEquals("connect to ${project.host} fails: $result", fails, result.isFailure)
        }
        room::state.flow.first { it == Room.State.CONNECTING }
        testScheduler.runCurrent() // the attempt's websocket exists
        if (event) room.emitTelemetryEvent(if (fails) "switch.${project.key}.connecting.failed" else "switch.${project.key}.connecting")
        server()
        job.join()
    }

    private fun joinAs(project: Project, participant: Boolean = true, others: Boolean = false) {
        wsFactory.listener.onOpen(wsFactory.ws, createOpenResponse(wsFactory.request))
        val join = TestData.JOIN.join.toBuilder()
            .setParticipant(TestData.JOIN.join.participant.toBuilder().setIdentity(project.participant))
            .setRoom(TestData.JOIN.join.room.toBuilder().setName(project.room))
            .apply { if (!participant) clearParticipant() }
            .apply { if (others) addOtherParticipants(TestData.REMOTE_PARTICIPANT) }
        simulateMessageFromServer(TestData.JOIN.toBuilder().setJoin(join).build())
    }
}

/** The pipeline's state: one per JVM, as the pipeline is. */
private var configured = false
private val projects = listOf(Project("a"), Project("b"), Project("cancel"), Project("stats"), Project("stop"), Project("leave"), Project("oldstream"), Project("newstream"))
private val misrouted = mutableListOf<String>()

private class Project(val key: String) {
    val host = "switch-$key.livekit.cloud"
    val participant = "switch-participant-$key"
    val room = "switch-room-$key"
    val identity = participant to room
    val records = mutableListOf<Otlp.Record>()

    /** Unsigned: the core reads the grant and expiry, the transport here checks it came back. */
    val token = listOf("""{"alg":"HS256"}""", """{"exp":${System.currentTimeMillis() / 1000 + 3600},"observability":{"write":true}}""")
        .joinToString(".", postfix = ".$key") { Base64.getUrlEncoder().withoutPadding().encodeToString(it.toByteArray()) }
}

/** The records in an OTLP/protobuf logs or traces export: each log's event name or span's name, and its string attributes. */
private object Otlp {
    /** [events] are a span's event names (`subscribed`, `first_media`), empty for a log. */
    /** [body] is a log's string body, empty for a span. */
    data class Record(val name: String, val attributes: Map<String, String>, val events: List<String>, val body: String = "") {
        val identity get() = attributes["lk.pii.participant_identity"] to attributes["lk.pii.room_name"]
    }

    // ExportLogsServiceRequest / ExportTraceServiceRequest: resource_* = 1 → scope_* = 2 → log_records / spans = 2.
    fun records(body: ByteArray, spans: Boolean): List<Record> = fields(body, 1).flatMap { fields(it, 2) }.flatMap { fields(it, 2) }.map { record ->
        val all = all(record)
        // A log record's attributes are field 6 and its event_name 12; a span's attributes 9 and its name 5.
        val name = all.firstOrNull { it.first == if (spans) 5 else 12 }?.second?.toStringUtf8() ?: ""
        val attributes = all.filter { it.first == if (spans) 9 else 6 }.mapNotNull { (_, kv) ->
            val key = fields(kv.toByteArray(), 1).firstOrNull()?.decodeToString() ?: return@mapNotNull null
            val value = fields(kv.toByteArray(), 2).firstOrNull()?.let { fields(it, 1).firstOrNull()?.decodeToString() } ?: return@mapNotNull null
            key to value
        }.toMap()
        // A span's events are field 11, each event's name its field 2.
        val events = if (spans) all.filter { it.first == 11 }.mapNotNull { (_, event) -> fields(event.toByteArray(), 2).firstOrNull()?.decodeToString() } else emptyList()
        // A log record's body is field 5, an AnyValue whose string_value is its field 1.
        val body = if (spans) "" else all.firstOrNull { it.first == 5 }?.let { (_, value) -> fields(value.toByteArray(), 1).firstOrNull()?.decodeToString() } ?: ""
        Record(name, attributes, events, body)
    }

    private fun fields(message: ByteArray, number: Int) = all(message).filter { it.first == number }.map { it.second.toByteArray() }

    /** Every length-delimited field of [message], other wire types skipped. */
    private fun all(message: ByteArray): List<Pair<Int, com.google.protobuf.ByteString>> {
        val input = CodedInputStream.newInstance(message)
        val out = mutableListOf<Pair<Int, com.google.protobuf.ByteString>>()
        while (true) {
            val tag = input.readTag()
            if (tag == 0) return out
            if (WireFormat.getTagWireType(tag) == WireFormat.WIRETYPE_LENGTH_DELIMITED) out += WireFormat.getTagFieldNumber(tag) to input.readBytes() else input.skipField(tag)
        }
    }
}

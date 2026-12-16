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

@file:Suppress("unused")

package io.livekit.android.room

import android.content.Context
import android.net.ConnectivityManager.NetworkCallback
import android.net.Network
import androidx.annotation.VisibleForTesting
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import io.livekit.android.ConnectOptions
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.RoomOptions
import io.livekit.android.Version
import io.livekit.android.audio.AudioHandler
import io.livekit.android.audio.AudioProcessingController
import io.livekit.android.audio.AudioRecordPrewarmer
import io.livekit.android.audio.AudioSwitchHandler
import io.livekit.android.audio.AuthedAudioProcessingController
import io.livekit.android.audio.CommunicationWorkaround
import io.livekit.android.audio.startPreconnectAudioJob
import io.livekit.android.dagger.InjectionNames
import io.livekit.android.e2ee.E2EEManager
import io.livekit.android.e2ee.E2EEOptions
import io.livekit.android.events.BroadcastEventBus
import io.livekit.android.events.DisconnectReason
import io.livekit.android.events.ParticipantEvent
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.memory.CloseableManager
import io.livekit.android.renderer.TextureViewRenderer
import io.livekit.android.room.datastream.DataStreamOptions
import io.livekit.android.room.datastream.DataStreams
import io.livekit.android.room.datastream.incoming.IncomingDataStreamManager
import io.livekit.android.room.datatrack.DataTrackSid
import io.livekit.android.room.datatrack.IncomingDataTrackEvent
import io.livekit.android.room.datatrack.IncomingDataTrackManager
import io.livekit.android.room.datatrack.RemoteDataTrack
import io.livekit.android.room.framemetadata.FrameMetadataManager
import io.livekit.android.room.framemetadata.FrameTransformerInstaller
import io.livekit.android.room.metrics.collectMetrics
import io.livekit.android.room.network.NetworkCallbackManagerFactory
import io.livekit.android.room.network.ReconnectPolicy
import io.livekit.android.room.participant.AudioTrackPublishDefaults
import io.livekit.android.room.participant.ConnectionQuality
import io.livekit.android.room.participant.LocalParticipant
import io.livekit.android.room.participant.Participant
import io.livekit.android.room.participant.ParticipantListener
import io.livekit.android.room.participant.RemoteParticipant
import io.livekit.android.room.participant.RpcHandler
import io.livekit.android.room.participant.VideoTrackPublishDefaults
import io.livekit.android.room.participant.addDataTrack
import io.livekit.android.room.participant.detachDataTracks
import io.livekit.android.room.participant.publishTracksInfo
import io.livekit.android.room.participant.unpublishDataTrack
import io.livekit.android.room.participant.unpublishDataTracks
import io.livekit.android.room.provisions.LKObjects
import io.livekit.android.room.rpc.RPC_REQUEST_DATA_STREAM_TOPIC
import io.livekit.android.room.rpc.RPC_RESPONSE_DATA_STREAM_TOPIC
import io.livekit.android.room.rpc.RpcClientManager
import io.livekit.android.room.rpc.RpcManager
import io.livekit.android.room.rpc.RpcServerManager
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.LocalAudioTrackOptions
import io.livekit.android.room.track.LocalTrackPublication
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.LocalVideoTrackOptions
import io.livekit.android.room.track.RemoteAudioTrack
import io.livekit.android.room.track.RemoteTrackPublication
import io.livekit.android.room.track.RemoteVideoTrack
import io.livekit.android.room.track.Track
import io.livekit.android.room.track.TrackPublication
import io.livekit.android.room.types.toSDKType
import io.livekit.android.room.util.ConnectionWarmer
import io.livekit.android.telemetry.RTCTelemetry
import io.livekit.android.telemetry.Telemetry
import io.livekit.android.telemetry.end
import io.livekit.android.telemetry.guarded
import io.livekit.android.telemetry.observeForTelemetry
import io.livekit.android.telemetry.telemetry
import io.livekit.android.util.FlowObservable
import io.livekit.android.util.LKLog
import io.livekit.android.util.flow
import io.livekit.android.util.flowDelegate
import io.livekit.android.util.invoke
import io.livekit.android.util.rethrowIfCancellationSignal
import io.livekit.android.webrtc.getFilteredStats
import io.livekit.android.webrtc.peerconnection.executeBlockingOnRTCThread
import io.livekit.ffi.TelemetryScope
import io.livekit.ffi.TelemetrySpan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import livekit.LivekitModels
import livekit.LivekitRtc
import livekit.org.webrtc.EglBase
import livekit.org.webrtc.FrameCryptor
import livekit.org.webrtc.MediaStream
import livekit.org.webrtc.MediaStreamTrack
import livekit.org.webrtc.RTCStatsCollectorCallback
import livekit.org.webrtc.RendererCommon
import livekit.org.webrtc.RtpReceiver
import livekit.org.webrtc.SurfaceViewRenderer
import livekit.org.webrtc.audio.AudioDeviceModule
import uniffi.livekit_telemetry.RoomIdentity
import uniffi.livekit_telemetry.SpanName
import uniffi.livekit_telemetry.SpanOutcome
import uniffi.livekit_telemetry.SpanStep
import uniffi.livekit_telemetry.TelemetryReconnectReason
import java.net.URI
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Named
import kotlin.time.Duration

class Room
@AssistedInject
constructor(
    @Assisted private val context: Context,
    internal val engine: RTCEngine,
    private val eglBase: EglBase,
    localParticipantFactory: LocalParticipant.Factory,
    private val defaultsManager: DefaultsManager,
    @Named(InjectionNames.DISPATCHER_DEFAULT)
    private val defaultDispatcher: CoroutineDispatcher,
    @Named(InjectionNames.DISPATCHER_IO)
    private val ioDispatcher: CoroutineDispatcher,
    /**
     * The [AudioHandler] for setting up the audio as need.
     *
     * By default, this is an instance of [AudioSwitchHandler].
     *
     * This can be substituted for your own custom implementation through
     * [LiveKitOverrides.audioOptions] when creating the room with [LiveKit.create].
     *
     * @see [audioSwitchHandler]
     * @see [AudioSwitchHandler]
     */
    val audioHandler: AudioHandler,
    private val closeableManager: CloseableManager,
    private val e2EEManagerFactory: E2EEManager.Factory,
    private val communicationWorkaround: CommunicationWorkaround,
    val audioProcessingController: AudioProcessingController,
    /**
     * A holder for objects that are used internally within LiveKit.
     */
    val lkObjects: LKObjects,
    networkCallbackManagerFactory: NetworkCallbackManagerFactory,
    private val audioDeviceModule: AudioDeviceModule,
    private val regionUrlProviderFactory: RegionUrlProvider.Factory,
    private val connectionWarmer: ConnectionWarmer,
    private val audioRecordPrewarmer: AudioRecordPrewarmer,
    private val incomingDataStreamManager: IncomingDataStreamManager,
    private val dataStreams: DataStreams,
    private val incomingDataTrackManager: IncomingDataTrackManager,
    private val rpcClientManager: RpcClientManager,
    private val rpcServerManager: RpcServerManager,
    private val remoteParticipantFactory: RemoteParticipant.Factory,
    private val frameMetadataManager: FrameMetadataManager,
    private val frameTransformerInstaller: FrameTransformerInstaller,
) : RTCEngine.Listener, ParticipantListener, RpcManager, IncomingDataStreamManager by incomingDataStreamManager {

    private lateinit var coroutineScope: CoroutineScope
    private val eventBus = BroadcastEventBus<RoomEvent>()
    val events = eventBus.readOnly()

    /**
     * This Room's session in the telemetry pipeline, one trace for the Room's lifetime; null after
     * [LiveKit.disableTelemetry][io.livekit.android.LiveKit.disableTelemetry].
     */
    @VisibleForTesting
    internal var telemetryScope: TelemetryScope? = Telemetry.scope(context)
    private val rtcTelemetry = telemetryScope?.let { RTCTelemetry(this, it) }

    /** Removes this Room's audio route and focus listeners: an app-supplied handler can outlive it. */
    private val stopAudioTelemetry = telemetryScope?.let { audioSwitchHandler?.observeForTelemetry() }

    /** Counts [connect] calls, under [stateLock]: an attempt knows whether a newer one started. */
    @Volatile
    private var connectAttempts = 0

    /**
     * The connect attempt that wants the audio handler running, or null: set by [connect] and
     * cleared with [State.DISCONNECTED], under [stateLock]; applied by [syncAudioHandler].
     */
    @Volatile
    private var audioClaim: AudioClaim? = null

    /** What the audio handler was last told, by the thread inside [syncAudioHandler]. */
    @Volatile
    private var audioStarted = false
    private val audioSyncing = AtomicBoolean(false)

    /** The user-initiated connect, open from [connect] to [onEngineConnected]; the engine stamps its checkpoints. */
    @Volatile
    private var connectSpan: TelemetrySpan? = null
        set(value) {
            field = value
            engine.connectSpan = value
        }

    private val connectSpanLock = Any()

    /**
     * Takes [span] for its one terminal effect: non-null only while it is still [connectSpan], which
     * it then clears. Every path that ends the connect span claims it here, so none ends it twice.
     */
    private fun claimConnectSpan(span: TelemetrySpan?): TelemetrySpan? = synchronized(connectSpanLock) {
        span?.takeIf { it === connectSpan }?.also { connectSpan = null }
    }

    /**
     * Records an app event in this Room's telemetry, exported as `custom.<name>` next to the SDK's
     * own records, with this Room's correlation attributes.
     *
     * ```
     * room.emitTelemetryEvent("checkout.started", mapOf("cart.items" to "3"))
     * ```
     *
     * Names and keys up to 128 bytes, values up to 1024 bytes, at most 64 attributes and no `lk.`
     * keys; anything else is dropped, never truncated.
     */
    @JvmOverloads
    fun emitTelemetryEvent(name: String, attributes: Map<String, String> = emptyMap()) {
        guarded { telemetryScope?.emitCustom(name, attributes) }
    }

    /**
     * Sets a correlation attribute on every telemetry record this Room captures from now on, to
     * match them with your own data (an order id, a tenant); `null` removes it.
     *
     * ```
     * room.setTelemetryAttribute("app.order_id", order.id)
     * ```
     *
     * Same limits as [emitTelemetryEvent], at most 64 per Room.
     */
    fun setTelemetryAttribute(key: String, value: String?) {
        guarded { telemetryScope?.setAttribute(key, value) }
    }

    init {
        engine.listener = this
        engine.telemetryScope = telemetryScope
        engine.rtcTelemetry = rtcTelemetry
        // Register SDK-internal text-stream handlers for the RPC v2 transport. These reserve
        // the topics `lk.rpc_request` and `lk.rpc_response` from user-level handler registration.
        incomingDataStreamManager.registerTextStreamHandler(RPC_REQUEST_DATA_STREAM_TOPIC) { receiver, fromIdentity ->
            coroutineScope.launch {
                rpcServerManager.handleIncomingDataStream(receiver, fromIdentity)
            }
        }
        incomingDataStreamManager.registerTextStreamHandler(RPC_RESPONSE_DATA_STREAM_TOPIC) { receiver, fromIdentity ->
            coroutineScope.launch {
                rpcClientManager.handleIncomingDataStreamResponse(receiver, fromIdentity)
            }
        }

        // Wire each manager's clientProtocol lookup via the remote-participants store.
        val getRemoteClientProtocol: (Participant.Identity) -> Int = { id ->
            remoteParticipants[id]?.clientProtocol
                ?: ClientProtocolVersion.DEFAULT.value
        }
        rpcClientManager.getRemoteClientProtocol = getRemoteClientProtocol
        rpcServerManager.getRemoteClientProtocol = getRemoteClientProtocol

        // The data stream core decides per-recipient whether a v2 framing is safe, so give it a
        // live view of the room. Lambdas rather than a Room reference, which would be a DI cycle.
        dataStreams.remoteClientProtocol = getRemoteClientProtocol
        dataStreams.remoteIdentities = { remoteParticipants.keys.toList() }
        dataStreams.remoteCapabilities = { id -> remoteParticipants[id]?.capabilities ?: emptyList() }
        dataStreams.maxPayloadByteLength = { dataStreamOptions.maxPayloadByteLength }
    }

    enum class State {
        CONNECTING,
        CONNECTED,
        DISCONNECTED,
        RECONNECTING,
    }

    /**
     * @suppress
     */
    enum class SimulateScenario {
        SPEAKER_UPDATE,
        NODE_FAILURE,
        MIGRATION,
        SERVER_LEAVE,
        SERVER_LEAVE_FULL_RECONNECT,
    }

    @Serializable
    @JvmInline
    value class Sid(val sid: String)

    /**
     * The session id of the room.
     *
     * Note: the sid may not be populated immediately upon [connect],
     * so using the suspend function [getSid] or listening to the flow
     * `room::sid.flow` is highly advised.
     */
    @FlowObservable
    @get:FlowObservable
    var sid: Sid? by flowDelegate(null)
        private set

    /**
     * Gets the sid of the room.
     *
     * If the sid is not yet available, will suspend until received.
     */
    suspend fun getSid(): Sid {
        return this@Room::sid.flow
            .filterNotNull()
            .first()
    }

    @FlowObservable
    @get:FlowObservable
    var name: String? by flowDelegate(null)
        private set

    @FlowObservable
    @get:FlowObservable
    var state: State by flowDelegate(State.DISCONNECTED) { new, old ->
        if (new != old) {
            when (new) {
                State.DISCONNECTED -> {
                    // Applied by syncAudioHandler, outside stateLock: the handler is app code.
                    audioClaim = null
                    audioRecordPrewarmer.stop()
                }

                else -> {}
            }
        }
    }
        private set

    @FlowObservable
    @get:FlowObservable
    var metadata: String? by flowDelegate(null)
        private set

    @FlowObservable
    @get:FlowObservable
    var isRecording: Boolean by flowDelegate(false)
        private set

    /**
     * @suppress
     */
    @VisibleForTesting
    var enableMetrics: Boolean = true

    /**
     *  end-to-end encryption manager
     */
    var e2eeManager: E2EEManager? = null

    /**
     * Automatically manage quality of subscribed video tracks, subscribe to the
     * an appropriate resolution based on the size of the video elements that tracks
     * are attached to.
     *
     * Also observes the visibility of attached tracks and pauses receiving data
     * if they are not visible.
     *
     * Defaults to false.
     */
    var adaptiveStream: Boolean = false

    /**
     *  audio processing is enabled
     */
    var audioProcessorIsEnabled: Boolean = false

    /**
     * Dynamically pauses video layers that are not being consumed by any subscribers,
     * significantly reducing publishing CPU and bandwidth usage.
     *
     * Defaults to false.
     *
     * Will be enabled if SVC codecs (i.e. VP9/AV1) are used. Multi-codec simulcast
     * requires dynacast.
     */
    var dynacast: Boolean
        get() = localParticipant.dynacast
        set(value) {
            localParticipant.dynacast = value
        }

    /**
     * Options for end-to-end encryption. Must be setup prior to [connect].
     *
     * If null, e2ee will be disabled.
     *
     * To use AES-256-GCM frame keys instead of the default AES-128-GCM, pass a key size to the
     * key provider. All participants in the room must use the same key size.
     * ```
     * val keyProvider = BaseKeyProvider(keySize = KeyProviderKeySize.BITS_256)
     * keyProvider.setSharedKey("my-shared-key")
     * room.e2eeOptions = E2EEOptions(keyProvider = keyProvider)
     * ```
     *
     * Example — shared-key encryption with key-index rotation:
     * ```
     * val keyProvider = BaseKeyProvider()
     * keyProvider.setSharedKey("my-secret", keyIndex = 0)
     * room.e2eeOptions = E2EEOptions(keyProvider = keyProvider)
     * room.connect(url, token)
     *
     * // Later, after distributing the next key out-of-band. Installing it
     * // switches local encryption to index 1, including tracks already published:
     * keyProvider.setSharedKey("next-secret", keyIndex = 1)
     *
     * // Switch back to a key that is already installed:
     * keyProvider.setSharedKeyIndex(0)
     * ```
     * In per-participant mode, `keyProvider.setKey(key, localIdentity, index)` and
     * `keyProvider.setKeyIndex(localIdentity, index)` do the same for the local
     * participant's own tracks; keys installed for remote participants never change
     * what the local participant sends with.
     *
     * Custom providers can implement [io.livekit.android.e2ee.KeyIndexObservable]
     * to opt into the same live re-stamping.
     */
    var e2eeOptions: E2EEOptions? = null

    /**
     * Room-wide data stream settings. Must be set up prior to [connect].
     */
    var dataStreamOptions: DataStreamOptions = DataStreamOptions()

    /**
     * Default options to use when creating an audio track.
     */
    var audioTrackCaptureDefaults: LocalAudioTrackOptions by defaultsManager::audioTrackCaptureDefaults

    /**
     * Default options to use when publishing an audio track.
     */
    var audioTrackPublishDefaults: AudioTrackPublishDefaults by defaultsManager::audioTrackPublishDefaults

    /**
     * Default options to use when creating a video track.
     */
    var videoTrackCaptureDefaults: LocalVideoTrackOptions by defaultsManager::videoTrackCaptureDefaults

    /**
     * Default options to use when publishing a video track.
     */
    var videoTrackPublishDefaults: VideoTrackPublishDefaults by defaultsManager::videoTrackPublishDefaults

    /**
     * Default options to use when creating a screen share track.
     */
    var screenShareTrackCaptureDefaults: LocalVideoTrackOptions by defaultsManager::screenShareTrackCaptureDefaults

    /**
     * Default options to use when publishing a screen share track.
     */
    var screenShareTrackPublishDefaults: VideoTrackPublishDefaults by defaultsManager::screenShareTrackPublishDefaults

    /**
     * [ReconnectPolicy] to use when reconnecting to the server.
     */
    var reconnectPolicy: ReconnectPolicy by engine::reconnectPolicy

    /**
     * The local participant.
     */
    val localParticipant: LocalParticipant = localParticipantFactory.create(dynacast = false).apply {
        internalListener = this@Room
        telemetryScope = this@Room.telemetryScope
    }

    private var mutableRemoteParticipants by flowDelegate(emptyMap<Participant.Identity, RemoteParticipant>())

    @FlowObservable
    @get:FlowObservable
    val remoteParticipants: Map<Participant.Identity, RemoteParticipant>
        get() = mutableRemoteParticipants

    /**
     * A convenience getter for the audio handler as a [AudioSwitchHandler].
     *
     * Will return null if [audioHandler] is not a [AudioSwitchHandler].
     */
    val audioSwitchHandler: AudioSwitchHandler?
        get() = audioHandler as? AudioSwitchHandler

    val serverInfo: ServerInfo?
        get() = engine.serverInfo

    private val sidToIdentity = mutableMapOf<Participant.Sid, Participant.Identity>()

    private var mutableActiveSpeakers by flowDelegate(emptyList<Participant>())

    @FlowObservable
    @get:FlowObservable
    val activeSpeakers: List<Participant>
        get() = mutableActiveSpeakers

    @Volatile
    private var hasLostConnectivity: Boolean = false
    private var connectOptions: ConnectOptions = ConnectOptions()

    private var stateLock = Mutex()

    private var regionUrlProvider: RegionUrlProvider? = null
    private var regionUrl: String? = null

    private val transcriptionReceivedTimes = mutableMapOf<String, Long>()

    internal var isPrerecording by defaultsManager::isPrerecording

    private fun getCurrentRoomOptions(): RoomOptions =
        RoomOptions(
            adaptiveStream = adaptiveStream,
            dynacast = dynacast,
            e2eeOptions = e2eeOptions,
            audioTrackCaptureDefaults = audioTrackCaptureDefaults,
            videoTrackCaptureDefaults = videoTrackCaptureDefaults,
            audioTrackPublishDefaults = audioTrackPublishDefaults,
            videoTrackPublishDefaults = videoTrackPublishDefaults,
            screenShareTrackCaptureDefaults = screenShareTrackCaptureDefaults,
            screenShareTrackPublishDefaults = screenShareTrackPublishDefaults,
            dataStreamOptions = dataStreamOptions,
        )

    /**
     * prepareConnection should be called as soon as the page is loaded, in order
     * to speed up the connection attempt. This function will
     * - perform DNS resolution and pre-warm the DNS cache
     * - establish TLS connection and cache TLS keys
     *
     * The next [connect] to the same server can reuse that connection for its signal
     * WebSocket, and then skips the TCP and TLS handshakes. Reuse is best effort: it needs the
     * warmed connection to still be in the shared connection pool. OkHttp's default idle timeout
     * is five minutes, and a server close, pool eviction or custom pool settings can shorten it.
     *
     * With LiveKit Cloud, it will also determine the best edge data center for
     * the current client to connect to if a token is provided.
     */
    suspend fun prepareConnection(url: String, token: String? = null) {
        if (state != State.DISCONNECTED) {
            LKLog.i { "Room is not in disconnected state, ignoring prepareConnection call." }
            return
        }
        LKLog.d { "preparing connection to $url" }

        try {
            val urlActual = URI(url)
            if (urlActual.isLKCloud() && token != null) {
                val regionUrlProvider = regionUrlProviderFactory.create(urlActual, token)
                this.regionUrlProvider = regionUrlProvider

                val regionUrl = regionUrlProvider.getNextBestRegionUrl()
                // we will not replace the regionUrl if an attempt had already started
                // to avoid overriding regionUrl after a new connection attempt had started
                if (regionUrl != null && state == State.DISCONNECTED) {
                    this.regionUrl = regionUrl
                    connectionWarmer.fetch(regionUrl).close()
                    LKLog.d { "prepared connection to $regionUrl" }
                }
            } else {
                connectionWarmer.fetch(url).close()
            }
        } catch (e: Exception) {
            e.rethrowIfCancellationSignal()
            LKLog.e(e) { "Error while preparing connection:" }
        }
    }

    /**
     * Connect to a LiveKit Room.
     *
     * @param url
     * @param token
     * @param options
     *
     * @throws IllegalStateException when connect is attempted while the room is not disconnected.
     * @throws Exception when connection fails
     */
    @Throws(Exception::class)
    suspend fun connect(url: String, token: String, options: ConnectOptions = ConnectOptions()) = coroutineScope {
        if (state != State.DISCONNECTED) {
            throw IllegalStateException("Room.connect attempted while room is not disconnected!")
        }
        val roomOptions: RoomOptions
        // This attempt's own span, number and scope: a later attempt replaces the fields, never these.
        val attempt: TelemetrySpan?
        val attemptNumber: Int
        val attemptScope: CoroutineScope
        val attemptTelemetry: Job
        val audioStarted: CompletableDeferred<Unit>
        stateLock.withLock {
            if (state != State.DISCONNECTED) {
                throw IllegalStateException("Room.connect attempted while room is not disconnected!")
            }
            if (::coroutineScope.isInitialized) {
                val job = coroutineScope.coroutineContext.job
                coroutineScope.cancel()
                job.join()
            }

            // Telemetry first: CONNECTING runs app code (the audio handler, state observers), and
            // what it records belongs to this attempt.
            engine.disconnectReasonForTelemetry = null // this attempt's own, if it ends early
            // A reused Room may join another project: the last session's room and participant
            // stay on its own records (its disconnect is already queued), never on this attempt's.
            guarded { telemetryScope?.setRoom(RoomIdentity()) }
            // One connect() = one attempt; reconnect cycles get their own spans. Opened before the
            // server below: an open `lk.connect` holds cached uploads, so none leaves mid-connect.
            attempt = guarded { telemetryScope?.start(SpanName.Connect, null) }
            connectSpan = attempt
            attemptNumber = ++connectAttempts
            audioStarted = AudioClaim(attemptNumber).also { audioClaim = it }.started
            // The Room's destination and grant from the start, so an attempt failing before the join still uploads.
            guarded { telemetryScope?.setServer(url, token) }

            state = State.CONNECTING
            connectOptions = options

            attemptScope = CoroutineScope(defaultDispatcher + SupervisorJob() + Telemetry.currentScope.asContextElement(telemetryScope))
            coroutineScope = attemptScope
            // Its own job: a cancelled caller stops this attempt's stats without touching the Room's state.
            attemptTelemetry = Job(attemptScope.coroutineContext.job)
            rtcTelemetry?.start(attemptScope + attemptTelemetry)

            roomOptions = getCurrentRoomOptions()

            // Setup local participant.
            localParticipant.reinitialize(options)
            setupLocalParticipantEventHandling()
            setupIncomingDataTrackEventHandling()

            if (roomOptions.e2eeOptions != null) {
                e2eeManager = e2EEManagerFactory.create(roomOptions.e2eeOptions.keyProvider).apply {
                    frameTransformerFactory = frameTransformerInstaller.factory
                    setup(this@Room) { event ->
                        coroutineScope.launch {
                            emitWhenConnected(event)
                        }
                    }
                }
                engine.e2EEManager = e2eeManager
            }
        }
        // CONNECTING starts the audio handler, app code: outside the lock, which a synchronous
        // disconnect() from it takes. Another thread may still run an older attempt's start:
        // this attempt goes on once the handler runs for it, and fails with what its own start threw.
        try {
            syncAudioHandler()
            audioStarted.await()
        } catch (e: Exception) {
            endAttempt(e, attemptNumber, attempt, attemptTelemetry)
        }

        // Use an empty coroutineExceptionHandler since we want to
        // rethrow all throwables from the connect job.
        val emptyCoroutineExceptionHandler = CoroutineExceptionHandler { _, _ -> }
        val connectJob = attemptScope.launch(
            ioDispatcher + emptyCoroutineExceptionHandler + Telemetry.currentSpan.asContextElement(attempt),
        ) {
            if (audioProcessingController is AuthedAudioProcessingController) {
                audioProcessingController.authenticate(url, token)
            }

            // Don't use URL equals.
            if (regionUrlProvider?.serverUrl.toString() != url) {
                regionUrl = null
                regionUrlProvider = null
            }

            val urlObj = URI(url)
            if (urlObj.isLKCloud()) {
                if (regionUrlProvider == null) {
                    regionUrlProvider = regionUrlProviderFactory.create(urlObj, token)
                } else {
                    regionUrlProvider?.token = token
                }

                // trigger the first fetch without waiting for a response
                // if initial connection fails, this will speed up picking regional url
                // on subsequent runs
                launch {
                    try {
                        regionUrlProvider?.fetchRegionSettings()
                    } catch (e: Exception) {
                        e.rethrowIfCancellationSignal()
                        LKLog.w(e) { "could not fetch region settings" }
                    }
                }
            }

            var nextUrl: String? = regionUrl ?: url
            regionUrl = null

            // Attempted regions are scoped to this failover cycle, since the provider is reused
            // across connects. Captured locally as prepareConnection can replace the field.
            val cycleRegionUrlProvider = regionUrlProvider

            try {
                while (nextUrl != null) {
                    val connectUrl = nextUrl
                    nextUrl = null
                    try {
                        engine.regionUrlProvider = cycleRegionUrlProvider
                        engine.join(connectUrl, token, options, roomOptions)
                    } catch (e: Exception) {
                        e.rethrowIfCancellationSignal()

                        nextUrl = cycleRegionUrlProvider?.getNextBestRegionUrl()
                        if (nextUrl != null) {
                            LKLog.d(e) { "Connection to $connectUrl failed, retrying with another region: $nextUrl" }
                        } else {
                            throw e // rethrow since no more regions to try.
                        }
                    }
                }
            } finally {
                cycleRegionUrlProvider?.clearAttemptedRegions()
            }

            ensureActive()
            networkCallbackManager.registerCallback()
            if (options.audio) {
                var cancelPreconnect: (() -> Unit)? = null

                if (audioTrackPublishDefaults.preconnect) {
                    cancelPreconnect = startPreconnectAudioJob(roomScope = attemptScope)
                }
                // Enable through setMicrophoneEnabled rather than publishing directly,
                // so that this serializes with any concurrent enable calls from the app
                // once the room state flips to CONNECTED.
                if (!localParticipant.setMicrophoneEnabled(true)) {
                    cancelPreconnect?.invoke()
                }
            }
            ensureActive()
            if (options.video) {
                localParticipant.setCameraEnabled(true)
            }

            attemptScope.launch {
                if (enableMetrics) {
                    collectMetrics(room = this@Room, rtcEngine = engine)
                }
            }
        }

        val outerHandler = coroutineContext.job.invokeOnCompletion { cause ->
            // Cancel connect job if invoking coroutine is cancelled.
            if (cause is CancellationException) {
                connectJob.cancel(cause)
            }
        }

        var error: Throwable? = null
        connectJob.invokeOnCompletion { cause ->
            outerHandler.dispose()
            error = cause
            // Here, not after join(): a cancelled caller leaves join() before this attempt ends,
            // and an open `lk.connect` holds uploads. Only this attempt's span, if nothing ended it first.
            if (cause != null) claimConnectSpan(attempt)?.let { guarded { it.end(cause) } }
        }
        try {
            connectJob.join()
        } catch (e: CancellationException) {
            // A cancelled caller leaves join() before its attempt ends.
            endAttempt(e, attemptNumber, attempt, attemptTelemetry)
        }
        error?.let { endAttempt(it, attemptNumber, attempt, attemptTelemetry) }
    }

    /**
     * Ends attempt [attemptNumber] of [connect], which failed with [e], and throws [e]. A failure
     * disconnects, unless a disconnect or a newer attempt came first. A cancelled caller leaves the
     * Room's state as it is, as before telemetry: only the attempt's [span] and [telemetry] end.
     */
    private fun endAttempt(e: Throwable, attemptNumber: Int, span: TelemetrySpan?, telemetry: Job): Nothing {
        if (e is CancellationException) {
            claimConnectSpan(span)?.let { guarded { it.end(e) } }
            telemetry.cancel()
        } else {
            handleDisconnect(DisconnectReason.JOIN_FAILURE, attemptNumber)
        }
        throw e
    }

    /**
     * Disconnect from the room.
     */
    fun disconnect() {
        if (state == State.DISCONNECTED) {
            return
        }
        // Only the app's own disconnect stops a pending publish: a failed join, a server leave or a
        // lost connection fails it.
        engine.stopPendingPublishes(CancellationException("Room.disconnect()"))
        engine.client.sendLeave()
        handleDisconnect(DisconnectReason.CLIENT_INITIATED)
    }

    /**
     * Copies all the options to the Room object.
     *
     * Any null values in [options] will not overwrite existing values.
     * To clear existing values on the Room object, explicitly set the value
     * directly instead of using this method.
     */
    fun setRoomOptions(options: RoomOptions) {
        options.audioTrackCaptureDefaults?.let {
            audioTrackCaptureDefaults = it
        }
        options.videoTrackCaptureDefaults?.let {
            videoTrackCaptureDefaults = it
        }

        options.audioTrackPublishDefaults?.let {
            audioTrackPublishDefaults = it
        }
        options.videoTrackPublishDefaults?.let {
            videoTrackPublishDefaults = it
        }
        options.screenShareTrackCaptureDefaults?.let {
            screenShareTrackCaptureDefaults = it
        }
        options.screenShareTrackPublishDefaults?.let {
            screenShareTrackPublishDefaults = it
        }
        options.reconnectPolicy?.let {
            reconnectPolicy = it
        }
        adaptiveStream = options.adaptiveStream
        dynacast = options.dynacast
        e2eeOptions = options.e2eeOptions
        dataStreamOptions = options.dataStreamOptions
    }

    /**
     * Release all resources held by this object.
     *
     * Once called, this room object must not be used to connect to a server and a new one
     * must be created.
     */
    fun release() {
        disconnect()
        stopAudioTelemetry?.invoke()
        closeableManager.close()
    }

    /**
     * @suppress
     */
    override fun onJoinResponse(response: LivekitRtc.JoinResponse) {
        LKLog.i { "Connected to server, server version: ${response.serverVersion}, client version: ${Version.CLIENT_VERSION}" }

        if (response.room.sid != null) {
            sid = Sid(response.room.sid)
        } else {
            sid = null
        }
        name = response.room.name
        metadata = response.room.metadata

        if (e2eeManager != null && !response.sifTrailer.isEmpty) {
            e2eeManager!!.keyProvider().setSifTrailer(response.sifTrailer.toByteArray())
        }

        if (response.room.activeRecording != isRecording) {
            isRecording = response.room.activeRecording
            eventBus.postEvent(RoomEvent.RecordingStatusChanged(this, isRecording), coroutineScope)
        }

        if (!response.hasParticipant()) {
            throw RoomException.ConnectException("server didn't return a local participant")
        }

        localParticipant.updateFromInfo(response.participant)
        localParticipant.setEnabledPublishCodecs(response.enabledPublishCodecsList)
        updateTelemetryRoom()

        // A replaced attempt's JOIN completes this session (main behavior): the tracks it announced are not this session's to trace.
        val replacedJoin = !engine.client.lastJoinCurrent
        if (response.otherParticipantsList.isNotEmpty()) {
            response.otherParticipantsList.forEach { info ->
                getOrCreateRemoteParticipant(Participant.Identity(info.identity), info, replacedJoin)
            }
        }
    }

    /** The room and local participant on every telemetry record of this session from now on. */
    private fun updateTelemetryRoom() {
        // A replaced attempt's JOIN completed this session (main behavior): its room and participant are not this session's.
        if (!engine.client.lastJoinCurrent) return
        guarded {
            telemetryScope?.setRoom(
                RoomIdentity(
                    sid = sid?.sid?.takeIf { it.isNotEmpty() },
                    name = name,
                    participantSid = localParticipant.sid.value.takeIf { it.isNotEmpty() },
                    participantIdentity = localParticipant.identity?.value,
                ),
            )
        }
    }

    private fun setupLocalParticipantEventHandling() {
        coroutineScope.launch {
            localParticipant.events.collect {
                when (it) {
                    is ParticipantEvent.TrackPublished -> emitWhenConnected(
                        RoomEvent.TrackPublished(
                            room = this@Room,
                            publication = it.publication,
                            participant = it.participant,
                        ),
                    )

                    is ParticipantEvent.LocalTrackPublicationFailed -> emitWhenConnected(
                        RoomEvent.TrackPublicationFailed(
                            room = this@Room,
                            track = it.track,
                            participant = it.participant,
                            e = it.e,
                        ),
                    )

                    is ParticipantEvent.TrackUnpublished -> emitWhenConnected(
                        RoomEvent.TrackUnpublished(
                            room = this@Room,
                            publication = it.publication,
                            participant = it.participant,
                        ),
                    )

                    is ParticipantEvent.ParticipantPermissionsChanged -> emitWhenConnected(
                        RoomEvent.ParticipantPermissionsChanged(
                            room = this@Room,
                            participant = it.participant,
                            newPermissions = it.newPermissions,
                            oldPermissions = it.oldPermissions,
                        ),
                    )

                    is ParticipantEvent.MetadataChanged -> {
                        emitWhenConnected(
                            RoomEvent.ParticipantMetadataChanged(
                                this@Room,
                                it.participant,
                                it.prevMetadata,
                            ),
                        )
                    }

                    is ParticipantEvent.AttributesChanged -> {
                        emitWhenConnected(
                            RoomEvent.ParticipantAttributesChanged(
                                this@Room,
                                it.participant,
                                it.changedAttributes,
                                it.oldAttributes,
                            ),
                        )
                    }

                    is ParticipantEvent.NameChanged -> {
                        emitWhenConnected(
                            RoomEvent.ParticipantNameChanged(
                                this@Room,
                                it.participant,
                                it.name,
                            ),
                        )
                    }

                    is ParticipantEvent.StateChanged -> {
                        RoomEvent.ParticipantStateChanged(
                            this@Room,
                            it.participant,
                            it.newState,
                            it.oldState,
                        )
                    }

                    else -> {
                        // do nothing
                    }
                }
            }
        }
    }

    private fun setupIncomingDataTrackEventHandling() {
        coroutineScope.launch {
            incomingDataTrackManager.events.collect { event ->
                when (event) {
                    is IncomingDataTrackEvent.TrackPublished -> attachRemoteDataTrack(event.track)
                    is IncomingDataTrackEvent.TrackUnpublished -> unpublishRemoteDataTrack(event.sid, event.track)
                }
            }
        }
    }

    private fun attachRemoteDataTrack(track: RemoteDataTrack) {
        val participant = remoteParticipants[track.publisherIdentity]
        if (participant == null) {
            LKLog.d { "Data track published by not-yet-known participant ${track.publisherIdentity}" }
            return
        }
        participant.addDataTrack(track)
    }

    private fun unpublishRemoteDataTrack(sid: DataTrackSid, track: RemoteDataTrack) {
        val participant = remoteParticipants[track.publisherIdentity] ?: return
        participant.unpublishDataTrack(sid)
        eventBus.postEvent(RoomEvent.DataTrackUnpublished(this, participant, sid), coroutineScope)
    }

    /**
     * @suppress
     */
    override fun reattachRemoteDataTracks() {
        for (track in incomingDataTrackManager.snapshotRemoteTracks()) {
            attachRemoteDataTrack(track)
        }
    }

    private fun handleParticipantDisconnect(identity: Participant.Identity) {
        val newParticipants = mutableRemoteParticipants.toMutableMap()
        val removedParticipant = newParticipants.remove(identity) ?: return
        val unpublishedDataSids = removedParticipant.unpublishDataTracks()
        removedParticipant.trackPublications.values.toList().forEach { publication ->
            removedParticipant.unpublishTrack(publication.sid, true)
        }

        mutableRemoteParticipants = newParticipants
        for (sid in unpublishedDataSids) {
            eventBus.postEvent(RoomEvent.DataTrackUnpublished(this, removedParticipant, sid), coroutineScope)
        }
        eventBus.postEvent(RoomEvent.ParticipantDisconnected(this, removedParticipant), coroutineScope)

        localParticipant.handleParticipantDisconnect(identity)

        // Fail any stream they were midway through sending, so its reader raises instead of waiting
        // for chunks that will never arrive.
        dataStreams.abortStreamsFrom(identity)
    }

    fun getParticipantBySid(sid: String): Participant? {
        return getParticipantBySid(Participant.Sid(sid))
    }

    fun getParticipantBySid(sid: Participant.Sid): Participant? {
        if (sid == localParticipant.sid) {
            return localParticipant
        } else {
            return remoteParticipants[sidToIdentity[sid]]
        }
    }

    fun getParticipantByIdentity(identity: String): Participant? {
        return getParticipantByIdentity(Participant.Identity(identity))
    }

    fun getParticipantByIdentity(identity: Participant.Identity): Participant? {
        if (identity == localParticipant.identity) {
            return localParticipant
        } else {
            return remoteParticipants[identity]
        }
    }

    @Synchronized
    private fun getOrCreateRemoteParticipant(
        identity: Participant.Identity,
        info: LivekitModels.ParticipantInfo,
        replacedJoin: Boolean = false,
    ): RemoteParticipant {
        var participant = remoteParticipants[identity]
        if (participant != null) {
            return participant
        }

        participant = remoteParticipantFactory.create(info)
        participant.internalListener = this

        coroutineScope.launch {
            participant.events.collect {
                when (it) {
                    is ParticipantEvent.TrackPublished -> {
                        if (state == State.CONNECTED) {
                            eventBus.postEvent(
                                RoomEvent.TrackPublished(
                                    room = this@Room,
                                    publication = it.publication,
                                    participant = it.participant,
                                ),
                            )
                        }
                    }

                    is ParticipantEvent.DataTrackPublished -> eventBus.postEvent(
                        RoomEvent.DataTrackPublished(
                            room = this@Room,
                            participant = it.participant,
                            track = it.track,
                        ),
                    )

                    is ParticipantEvent.TrackStreamStateChanged -> eventBus.postEvent(
                        RoomEvent.TrackStreamStateChanged(
                            this@Room,
                            it.trackPublication,
                            it.streamState,
                        ),
                    )

                    is ParticipantEvent.TrackSubscriptionPermissionChanged -> eventBus.postEvent(
                        RoomEvent.TrackSubscriptionPermissionChanged(
                            this@Room,
                            it.participant,
                            it.trackPublication,
                            it.subscriptionAllowed,
                        ),
                    )

                    is ParticipantEvent.MetadataChanged -> {
                        emitWhenConnected(
                            RoomEvent.ParticipantMetadataChanged(
                                this@Room,
                                it.participant,
                                it.prevMetadata,
                            ),
                        )
                    }

                    is ParticipantEvent.AttributesChanged -> {
                        emitWhenConnected(
                            RoomEvent.ParticipantAttributesChanged(
                                this@Room,
                                it.participant,
                                it.changedAttributes,
                                it.oldAttributes,
                            ),
                        )
                    }

                    is ParticipantEvent.NameChanged -> {
                        emitWhenConnected(
                            RoomEvent.ParticipantNameChanged(
                                this@Room,
                                it.participant,
                                it.name,
                            ),
                        )
                    }

                    is ParticipantEvent.ParticipantPermissionsChanged -> eventBus.postEvent(
                        RoomEvent.ParticipantPermissionsChanged(
                            room = this@Room,
                            participant = it.participant,
                            newPermissions = it.newPermissions,
                            oldPermissions = it.oldPermissions,
                        ),
                    )

                    is ParticipantEvent.StateChanged -> {
                        eventBus.postEvent(
                            RoomEvent.ParticipantStateChanged(
                                room = this@Room,
                                participant = it.participant,
                                newState = it.newState,
                                oldState = it.oldState,
                            ),
                        )
                    }

                    else -> {
                        // do nothing
                    }
                }
            }
        }

        participant.updateFromInfo(info)
        // Marked before the map below makes them visible: an app observer may subscribe at once.
        if (replacedJoin) rtcTelemetry?.notThisSession?.addAll(participant.trackPublications.values)

        val newRemoteParticipants = mutableRemoteParticipants.toMutableMap()
        newRemoteParticipants[identity] = participant
        mutableRemoteParticipants = newRemoteParticipants
        sidToIdentity[participant.sid] = identity

        return participant
    }

    private fun handleActiveSpeakersUpdate(speakerInfos: List<LivekitModels.SpeakerInfo>) {
        val speakers = mutableListOf<Participant>()
        val seenSids = mutableSetOf<Participant.Sid>()
        val localParticipant = localParticipant
        speakerInfos.forEach { speakerInfo ->
            val speakerSid = Participant.Sid(speakerInfo.sid)
            seenSids.add(speakerSid)

            val participant = getParticipantBySid(speakerSid) ?: return@forEach
            participant.audioLevel = speakerInfo.level
            participant.isSpeaking = true
            speakers.add(participant)
        }

        if (!seenSids.contains(localParticipant.sid)) {
            localParticipant.audioLevel = 0.0f
            localParticipant.isSpeaking = false
        }
        remoteParticipants.values
            .filterNot { seenSids.contains(it.sid) }
            .forEach {
                it.audioLevel = 0.0f
                it.isSpeaking = false
            }

        mutableActiveSpeakers = speakers.toList()
        eventBus.postEvent(RoomEvent.ActiveSpeakersChanged(this, mutableActiveSpeakers), coroutineScope)
    }

    private fun handleSpeakersChanged(speakerInfos: List<LivekitModels.SpeakerInfo>) {
        val updatedSpeakers = mutableMapOf<Participant.Sid, Participant>()
        activeSpeakers.forEach { participant ->
            updatedSpeakers[participant.sid] = participant
        }

        speakerInfos.forEach { speaker ->
            val speakerSid = Participant.Sid(speaker.sid)
            val participant = getParticipantBySid(speakerSid) ?: return@forEach

            participant.audioLevel = speaker.level
            participant.isSpeaking = speaker.active

            if (speaker.active) {
                updatedSpeakers[speakerSid] = participant
            } else {
                updatedSpeakers.remove(speakerSid)
            }
        }

        val updatedSpeakersList = updatedSpeakers.values.toList()
            .sortedBy { it.audioLevel }

        mutableActiveSpeakers = updatedSpeakersList.toList()
        eventBus.postEvent(RoomEvent.ActiveSpeakersChanged(this, mutableActiveSpeakers), coroutineScope)
    }

    private fun reconnect() {
        if (state == State.RECONNECTING) {
            return
        }
        engine.reconnect(TelemetryReconnectReason.NETWORK_CHANGED)
    }

    /** Ends the session; with an [attempt] number, only while that [connect] attempt is still the latest. */
    private fun handleDisconnect(reason: DisconnectReason, attempt: Int? = null) {
        if (state == State.DISCONNECTED) {
            return
        }
        var ended: AudioClaim? = null
        runBlocking {
            stateLock.withLock {
                if (state == State.DISCONNECTED || (attempt != null && attempt != connectAttempts)) {
                    return@runBlocking
                }
                ended = audioClaim
                networkCallbackManager.unregisterCallback()
                hasLostConnectivity = false

                state = State.DISCONNECTED
                guarded {
                    claimConnectSpan(connectSpan)?.run { if (reason == DisconnectReason.CLIENT_INITIATED) cancel() else fail(reason.name) }
                    // Once per real session: never on a reconnect.
                    telemetryScope?.disconnected(engine.disconnectReasonForTelemetry ?: reason.telemetry)
                }
                cleanupRoom()
                engine.close()

                localParticipant.dispose()

                // Ensure all observers see the disconnected before closing scope.
                eventBus.postEvent(RoomEvent.Disconnected(this@Room, null, reason), coroutineScope).join()
                coroutineScope.cancel()
            }
        }
        // An attempt still waiting for its start ends here, outside stateLock: its caller resumes.
        ended?.started?.cancel()
        syncAudioHandler()
    }

    /** One [connect] attempt's claim on the audio handler. */
    private class AudioClaim(val attempt: Int) {
        /** Completes once the handler runs for this attempt, fails with what its start threw, or is cancelled when the attempt ends first. */
        val started = CompletableDeferred<Unit>()
    }

    /**
     * Brings the audio handler in line with [audioClaim], never under [stateLock]: its start and
     * stop are app code, which may call back into this Room (a synchronous [disconnect]) or wait
     * on a thread that does. One thread at a time runs them, in order, and applies every change
     * made meanwhile, by its own callbacks included, before it lets go: the last state wins.
     */
    private fun syncAudioHandler() {
        while (audioSyncing.compareAndSet(false, true)) {
            try {
                applyAudioClaim()
            } finally {
                audioSyncing.set(false)
            }
            // A change made after the last check, while the flag was still set, was left to this thread.
            val claim = audioClaim
            if (if (claim == null) !audioStarted else audioStarted && claim.started.isCompleted) return
        }
    }

    /** [syncAudioHandler]'s work, on the one thread that holds `audioSyncing`. */
    private fun applyAudioClaim() {
        while (true) {
            val claim = audioClaim
            when {
                claim == null && audioStarted -> {
                    audioStarted = false
                    stopAudioHandler()
                }
                claim == null -> return
                // Whichever attempt's start it was, the handler now runs for the latest one.
                audioStarted -> {
                    claim.started.complete(Unit)
                    return
                }
                else -> startAudioHandler(claim)
            }
        }
    }

    /**
     * Starts the audio handler for [claim]. A start that throws is unwound and fails that attempt
     * as a failed join, unless a newer one replaced it meanwhile, and its [connect] throws the exception.
     */
    @Suppress("TooGenericExceptionCaught") // app code: whatever it throws fails the attempt
    private fun startAudioHandler(claim: AudioClaim) {
        try {
            audioHandler.start()
            communicationWorkaround.start()
            audioStarted = true
        } catch (e: Exception) {
            stopAudioHandler()
            claim.started.completeExceptionally(e)
            handleDisconnect(DisconnectReason.JOIN_FAILURE, claim.attempt)
        }
    }

    /** The audio handler's stop is app code: what it throws is logged, and the workaround still stops. */
    @Suppress("TooGenericExceptionCaught")
    private fun stopAudioHandler() {
        try {
            audioHandler.stop()
        } catch (e: Exception) {
            LKLog.e(e) { "The audio handler failed to stop" }
        }
        communicationWorkaround.stop()
    }

    /**
     * Removes all participants and tracks from the room.
     */
    private fun cleanupRoom() {
        e2eeManager?.dispose()
        e2eeManager = null
        localParticipant.cleanup()
        remoteParticipants.keys.toMutableSet() // copy keys to avoid concurrent modifications.
            .forEach { sid -> handleParticipantDisconnect(sid) }

        // The loop above only reaches calls addressed to a participant the room knows about.
        // Sweep up anything else, so no caller is left waiting on a room that has gone.
        localParticipant.failAllPendingRpcs()

        sid = null
        metadata = null
        name = null
        isRecording = false
        sidToIdentity.clear()
        incomingDataStreamManager.clearOpenStreams()
        frameMetadataManager.cleanup()
    }

    private suspend fun sendSyncState() {
        // Whether we're sending subscribed tracks or tracks to unsubscribe.
        val sendUnsub = connectOptions.autoSubscribe
        val participantTracksList = mutableListOf<LivekitModels.ParticipantTracks>()
        for (participant in remoteParticipants.values) {
            val builder = LivekitModels.ParticipantTracks.newBuilder()
            builder.participantSid = participant.sid.value
            for (trackPub in participant.trackPublications.values) {
                val remoteTrackPub = (trackPub as? RemoteTrackPublication) ?: continue

                // Use isDesired (subscription intent) instead of isSubscribed (actual state)
                // to avoid race condition during quick reconnect where tracks aren't attached yet.
                if (remoteTrackPub.isDesired != sendUnsub) {
                    builder.addTrackSids(remoteTrackPub.sid)
                }
            }

            if (builder.trackSidsCount > 0) {
                participantTracksList.add(builder.build())
            }
        }

        // backwards compatibility for protocol version < 6
        val trackSids = participantTracksList.map { it.trackSidsList }
            .flatten()

        val subscription = LivekitRtc.UpdateSubscription.newBuilder()
            .setSubscribe(!sendUnsub)
            .addAllParticipantTracks(participantTracksList)
            .addAllTrackSids(trackSids)
            .build()
        val publishedTracks = localParticipant.publishTracksInfo()
        engine.sendSyncState(subscription, publishedTracks)
    }

    /**
     * Sends a simulated scenario for the server to use.
     *
     * To be used for internal testing purposes only.
     * @suppress
     */
    fun sendSimulateScenario(scenario: LivekitRtc.SimulateScenario) {
        engine.client.sendSimulateScenario(scenario)
    }

    /**
     * Sends a simulated scenario for the server to use.
     *
     * To be used for internal testing purposes only.
     * @suppress
     */
    fun sendSimulateScenario(scenario: SimulateScenario) {
        val builder = LivekitRtc.SimulateScenario.newBuilder()
        when (scenario) {
            SimulateScenario.SPEAKER_UPDATE -> builder.speakerUpdate = 5
            SimulateScenario.NODE_FAILURE -> builder.nodeFailure = true
            SimulateScenario.MIGRATION -> builder.migration = true
            SimulateScenario.SERVER_LEAVE -> builder.serverLeave = true
            SimulateScenario.SERVER_LEAVE_FULL_RECONNECT -> builder.leaveRequestFullReconnect = true
        }
        sendSimulateScenario(builder.build())
    }

    /**
     * @suppress
     */
    @AssistedFactory
    interface Factory {
        fun create(context: Context): Room
    }

    // ------------------------------------- General Utility functions -------------------------------------//

    /**
     * Control muting/unmuting all audio output.
     *
     * Note: using this mute will only mute local audio output, and will still receive the data from
     * remote audio tracks. Consider turning off [ConnectOptions.autoSubscribe] and manually unsubscribing
     * if you need more fine-grained control over the data usage.
     **/
    fun setSpeakerMute(muted: Boolean) {
        audioDeviceModule.setSpeakerMute(muted)
    }

    /**
     * Control muting/unmuting the audio input.
     *
     * Note: using this mute will only zero the microphone audio data, and will still send data to
     * remote participants (although they will not hear anything). Consider using [TrackPublication.muted]
     * for more fine-grained control over the data usage.
     */
    fun setMicrophoneMute(muted: Boolean) {
        audioDeviceModule.setMicrophoneMute(muted)
    }

    // ------------------------------------- NetworkCallback -------------------------------------//
    private val networkCallbackManager = networkCallbackManagerFactory.invoke(
        object : NetworkCallback() {
            override fun onLost(network: Network) {
                // lost connection, flip to reconnecting
                hasLostConnectivity = true
            }

            override fun onAvailable(network: Network) {
                // only actually reconnect after connection is re-established
                if (!hasLostConnectivity) {
                    return
                }
                LKLog.i { "network connection available, reconnecting" }
                reconnect()
                hasLostConnectivity = false
            }
        },
    )

    // ----------------------------------- RpcManager ------------------------------------//
    override fun registerRpcMethod(method: String, handler: RpcHandler) {
        localParticipant.registerRpcMethod(method, handler)
    }

    override fun unregisterRpcMethod(method: String) {
        localParticipant.unregisterRpcMethod(method)
    }

    override suspend fun performRpc(destinationIdentity: Participant.Identity, method: String, payload: String, responseTimeout: Duration, maxRoundTripLatency: Duration): String {
        return localParticipant.performRpc(destinationIdentity, method, payload, responseTimeout, maxRoundTripLatency)
    }

    // ----------------------------------- RTCEngine.Listener ------------------------------------//

    /**
     * @suppress
     */
    override fun onEngineConnected() {
        // Ended before the state's observers run: their app code may end this session and start the next one.
        guarded {
            claimConnectSpan(connectSpan)?.run {
                step(SpanStep.Engine)
                step(SpanStep.PcConnected)
                step(SpanStep.RoomConnected)
                end(SpanOutcome.OK, null)
            }
        }
        state = State.CONNECTED
        eventBus.postEvent(RoomEvent.Connected(this), coroutineScope)
    }

    /**
     * @suppress
     */
    override fun onEngineReconnected() {
        state = State.CONNECTED
        eventBus.postEvent(RoomEvent.Reconnected(this), coroutineScope)
    }

    /**
     * @suppress
     */
    override fun onEngineReconnecting() {
        state = State.RECONNECTING
        eventBus.postEvent(RoomEvent.Reconnecting(this), coroutineScope)
    }

    /**
     * @suppress
     */
    override fun onAddTrack(receiver: RtpReceiver, track: MediaStreamTrack, streams: Array<out MediaStream>) {
        if (streams.isEmpty()) {
            LKLog.i { "add track with empty streams?" }
            return
        }

        var (participantSid, streamId) = unpackStreamId(streams.first().id)
        var trackSid = track.id()

        if (streamId != null && streamId.startsWith("TR")) {
            trackSid = streamId
        }
        engine.getTrackSidForReceiver(receiver)?.let { trackSid = it }
        val participant = getParticipantBySid(participantSid) as? RemoteParticipant

        if (participant == null) {
            LKLog.e { "Tried to add a track for a participant that is not present. sid: $participantSid" }
            return
        }

        val statsGetter = engine.createStatsGetter(receiver)
        participant.addSubscribedMediaTrack(
            track,
            trackSid!!,
            autoManageVideo = adaptiveStream,
            statsGetter = statsGetter,
            receiver = receiver,
        )
    }

    /**
     * @suppress
     */
    override fun onUpdateParticipants(updates: List<LivekitModels.ParticipantInfo>) {
        for (info in updates) {
            val participantSid = Participant.Sid(info.sid)
            // LiveKit server doesn't send identity info prior to version 1.5.2 in disconnect updates
            // so we try to map an empty identity to an already known sID manually

            @Suppress("NAME_SHADOWING") var info = info
            if (info.identity.isNullOrBlank()) {
                info = with(info.toBuilder()) {
                    identity = sidToIdentity[participantSid]?.value ?: ""
                    build()
                }
            }

            val participantIdentity = Participant.Identity(info.identity)

            if (localParticipant.identity == participantIdentity) {
                localParticipant.updateFromInfo(info)
                continue
            }

            val isNewParticipant = !remoteParticipants.contains(participantIdentity)

            if (info.state == LivekitModels.ParticipantInfo.State.DISCONNECTED) {
                handleParticipantDisconnect(participantIdentity)
            } else {
                val participant = getOrCreateRemoteParticipant(participantIdentity, info)
                if (isNewParticipant) {
                    eventBus.postEvent(RoomEvent.ParticipantConnected(this, participant), coroutineScope)
                } else {
                    participant.updateFromInfo(info)
                    sidToIdentity[participantSid] = participantIdentity
                }
            }
        }
    }

    /**
     * @suppress
     */
    override fun onActiveSpeakersUpdate(speakers: List<LivekitModels.SpeakerInfo>) {
        handleActiveSpeakersUpdate(speakers)
    }

    /**
     * @suppress
     */
    override fun onRemoteMuteChanged(trackSid: String, muted: Boolean) {
        localParticipant.onRemoteMuteChanged(trackSid, muted)
    }

    /**
     * @suppress
     */
    override fun onRoomUpdate(update: LivekitModels.Room) {
        if (update.sid != null) {
            sid = Sid(update.sid)
            updateTelemetryRoom()
        }
        val oldMetadata = metadata
        metadata = update.metadata

        val oldIsRecording = isRecording
        isRecording = update.activeRecording

        if (oldMetadata != metadata) {
            eventBus.postEvent(RoomEvent.RoomMetadataChanged(this, metadata, oldMetadata), coroutineScope)
        }

        if (oldIsRecording != isRecording) {
            eventBus.postEvent(RoomEvent.RecordingStatusChanged(this, isRecording), coroutineScope)
        }
    }

    /**
     * @suppress
     */
    override fun onConnectionQuality(updates: List<LivekitRtc.ConnectionQualityInfo>) {
        updates.forEach { info ->
            val quality = ConnectionQuality.fromProto(info.quality)
            val participant = getParticipantBySid(info.participantSid) ?: return@forEach
            participant.connectionQuality = quality
            eventBus.postEvent(RoomEvent.ConnectionQualityChanged(this, participant, quality), coroutineScope)
        }
    }

    /**
     * @suppress
     */
    override fun onSpeakersChanged(speakers: List<LivekitModels.SpeakerInfo>) {
        handleSpeakersChanged(speakers)
    }

    /**
     * @suppress
     */
    override fun onUserPacket(packet: LivekitModels.UserPacket, kind: LivekitModels.DataPacket.Kind, encryptionType: LivekitModels.Encryption.Type, participantIdentity: String) {
        val participant = getParticipantBySid(packet.participantSid) as? RemoteParticipant
        val data = packet.payload.toByteArray()
        val topic = if (packet.hasTopic()) {
            packet.topic
        } else {
            null
        }

        val event = RoomEvent.DataReceived(this, data, participant, topic, encryptionType, participantIdentity)
        eventBus.postEvent(event, coroutineScope)
        participant?.onDataReceived(event)
    }

    /**
     * @suppress
     */
    override fun onDataStreamPacket(dp: LivekitModels.DataPacket, encryptionType: LivekitModels.Encryption.Type) {
        // Forwarded whole rather than destructured: the core re-decodes the packet itself, and v2
        // headers carry fields (inline content, compression) that only it interprets. The packet has
        // already been decrypted by the engine, which is what the core expects.
        //
        // The encryption goes with it: how the packet arrived is invisible to the core, which sees
        // only the decrypted bytes, so DataStreams holds every stream to the encryption its header
        // came in under.
        dataStreams.handleIncoming(dp, encryptionType)
    }

    /**
     * @suppress
     */
    override fun onTranscriptionReceived(transcription: LivekitModels.Transcription) {
        if (transcription.segmentsList.isEmpty()) {
            LKLog.d { "Received transcription segments are empty." }
            return
        }

        val participant = getParticipantByIdentity(transcription.transcribedParticipantIdentity)
        val publication = participant?.trackPublications?.get(transcription.trackId)
        val segments = transcription.segmentsList
            .map { it.toSDKType(firstReceivedTime = transcriptionReceivedTimes[it.id] ?: Date().time) }

        // Update receive times
        for (segment in segments) {
            if (segment.final) {
                transcriptionReceivedTimes.remove(segment.id)
            } else {
                transcriptionReceivedTimes[segment.id] = segment.firstReceivedTime
            }
        }

        val event = RoomEvent.TranscriptionReceived(
            room = this,
            transcriptionSegments = segments,
            participant = participant,
            publication = publication,
        )
        eventBus.tryPostEvent(event)
        participant?.onTranscriptionReceived(event)
        publication?.onTranscriptionReceived(event)
    }

    override fun onRpcPacketReceived(dp: LivekitModels.DataPacket) {
        localParticipant.handleDataPacket(dp)
    }

    /**
     * @suppress
     */
    override fun onStreamStateUpdate(streamStates: List<LivekitRtc.StreamStateInfo>) {
        for (streamState in streamStates) {
            val participant = getParticipantBySid(streamState.participantSid) ?: continue
            val track = participant.trackPublications[streamState.trackSid] ?: continue

            track.track?.streamState = Track.StreamState.fromProto(streamState.state)
        }
    }

    /**
     * @suppress
     */
    override fun onSubscribedQualityUpdate(subscribedQualityUpdate: LivekitRtc.SubscribedQualityUpdate) {
        localParticipant.handleSubscribedQualityUpdate(subscribedQualityUpdate)
    }

    override fun onRequestSubscribedCodecRefresh() {
        localParticipant.handleSubscribedCodecRefresh()
    }

    /**
     * @suppress
     */
    override fun onSubscriptionPermissionUpdate(subscriptionPermissionUpdate: LivekitRtc.SubscriptionPermissionUpdate) {
        val participant = getParticipantBySid(subscriptionPermissionUpdate.participantSid) as? RemoteParticipant ?: return
        participant.onSubscriptionPermissionUpdate(subscriptionPermissionUpdate)
    }

    /**
     * @suppress
     */
    override fun onSubscriptionError(subscriptionResponse: LivekitRtc.SubscriptionResponse) {
        val participant = remoteParticipants.values
            .firstOrNull { it.trackPublications.containsKey(subscriptionResponse.trackSid) } as? RemoteParticipant
            ?: return
        participant.onSubscriptionError(subscriptionResponse)
    }

    /**
     * @suppress
     */
    override fun onEngineDisconnected(reason: DisconnectReason) {
        LKLog.v { "engine did disconnect: $reason" }
        handleDisconnect(reason)
    }

    /**
     * @suppress
     */
    override fun onFailToConnect(error: Throwable) {
        // scope will likely be closed already here, so force it out of scope.
        eventBus.tryPostEvent(RoomEvent.FailedToConnect(this, error))
    }

    /**
     * @suppress
     */
    override suspend fun onSignalConnected(isResume: Boolean) {
        if (isResume) {
            // during resume reconnection, need to send sync state upon signal connection.
            sendSyncState()
        }
    }

    /**
     * @suppress
     */
    override fun onFullReconnecting() {
        localParticipant.prepareForFullReconnect()
        remoteParticipants.values.forEach { it.detachDataTracks() }
        remoteParticipants.keys.toMutableSet() // copy keys to avoid concurrent modifications.
            .forEach { identity -> handleParticipantDisconnect(identity) }
    }

    /**
     * @suppress
     */
    override suspend fun onPostReconnect(isFullReconnect: Boolean) {
        if (isFullReconnect) {
            localParticipant.republishTracks()
        } else {
            val remoteParticipants = remoteParticipants.values.toList()
            for (participant in remoteParticipants) {
                val pubs = participant.trackPublications.values.toList()
                for (pub in pubs) {
                    val remotePub = pub as? RemoteTrackPublication ?: continue
                    if (remotePub.subscribed) {
                        remotePub.sendUpdateTrackSettings.invoke()
                    }
                }
            }
        }
    }

    /**
     * @suppress
     */
    override fun onLocalTrackSubscribed(response: LivekitRtc.TrackSubscribed) {
        val publication = localParticipant.trackPublications[response.trackSid] as? LocalTrackPublication

        if (publication == null) {
            LKLog.w { "Could not find local track publication for subscribed event " }
            return
        }

        coroutineScope.launch {
            emitWhenConnected(RoomEvent.LocalTrackSubscribed(this@Room, publication, this@Room.localParticipant))
        }
        this.localParticipant.onLocalTrackSubscribed(publication)
    }

    /**
     * @suppress
     */
    override fun onLocalTrackUnpublished(trackUnpublished: LivekitRtc.TrackUnpublishedResponse) {
        localParticipant.handleLocalTrackUnpublished(trackUnpublished)
    }

    // ------------------------------- ParticipantListener --------------------------------//
    /**
     * This is called for both Local and Remote participants
     * @suppress
     */
    override fun onMetadataChanged(participant: Participant, prevMetadata: String?) {
    }

    /** @suppress */
    override fun onTrackMuted(publication: TrackPublication, participant: Participant) {
        eventBus.postEvent(RoomEvent.TrackMuted(this, publication, participant), coroutineScope)
    }

    /** @suppress */
    override fun onTrackUnmuted(publication: TrackPublication, participant: Participant) {
        eventBus.postEvent(RoomEvent.TrackUnmuted(this, publication, participant), coroutineScope)
    }

    /**
     * @suppress
     */
    override fun onTrackUnpublished(publication: RemoteTrackPublication, participant: RemoteParticipant) {
        engine.rtcTelemetry?.unpublished(publication.sid)
        eventBus.postEvent(RoomEvent.TrackUnpublished(this, publication, participant), coroutineScope)
    }

    /**
     * @suppress
     */
    override fun onTrackPublished(publication: LocalTrackPublication, participant: LocalParticipant) {
        val track = publication.track
        if (track != null) {
            val frameCryptor = e2eeManager?.addPublishedTrack(track, publication, participant, this)
            installSendTransformers(track, frameCryptor)
        }
        eventBus.postEvent(RoomEvent.TrackPublished(this, publication, participant), coroutineScope)
    }

    /**
     * @suppress
     */
    override fun onTrackUnpublished(publication: LocalTrackPublication, participant: LocalParticipant) {
        e2eeManager?.removePublishedTrack(publication.track!!, publication, participant, this)
        publication.track?.let { frameMetadataManager.removePublishedTrack(it) }
        engine.rtcTelemetry?.unpublished(publication.sid)
        eventBus.postEvent(RoomEvent.TrackUnpublished(this, publication, participant), coroutineScope)
    }

    /**
     * @suppress
     */
    override fun onTrackSubscribed(track: Track, publication: RemoteTrackPublication, participant: RemoteParticipant) {
        val frameCryptor = e2eeManager?.addSubscribedTrack(track, publication, participant, this)
        frameMetadataManager.addSubscribedTrack(track, publication)
        installReceiveTransformers(track, frameCryptor)
        eventBus.postEvent(RoomEvent.TrackSubscribed(this, track, publication, participant), coroutineScope)
    }

    /**
     * Installs a published track's cryptor and frame metadata transformer, whichever it has, on its
     * sender in a single install.
     *
     * It runs on the RTC thread, so it can't overlap the peer connection disposing the sender.
     * Callers must not hold the frame metadata manager's lock or a track's.
     */
    internal fun installSendTransformers(track: Track, frameCryptor: FrameCryptor?) {
        val sender = when (track) {
            is LocalVideoTrack -> track.sender
            is LocalAudioTrack -> track.sender
            else -> null
        } ?: return
        executeBlockingOnRTCThread(track.rtcThreadToken) {
            // Installs under the track's lock so an unpublish can't dispose the transformer in the
            // meantime. The chain is kept after that lock is released: the manager's lock is taken
            // before a track's, never after. setChain disposes the chain if the track was removed.
            val chain = if (track is LocalVideoTrack) {
                track.withFrameMetadataTransformer { frameTransformerInstaller.installSend(sender, frameCryptor, it) }
            } else {
                frameTransformerInstaller.installSend(sender, frameCryptor, null)
            }
            frameMetadataManager.setChain(track, chain)
        }
    }

    /**
     * Installs a subscribed track's frame metadata transformer and cryptor, whichever it has, on its
     * receiver in a single install.
     *
     * It runs on the RTC thread, so it can't overlap the peer connection disposing the receiver.
     * Callers must not hold the frame metadata manager's lock or a track's.
     */
    internal fun installReceiveTransformers(track: Track, frameCryptor: FrameCryptor?) {
        val receiver = when (track) {
            is RemoteVideoTrack -> track.receiver
            is RemoteAudioTrack -> track.receiver
            else -> null
        } ?: return
        executeBlockingOnRTCThread(track.rtcThreadToken) {
            frameMetadataManager.installReceive(track) { metadataTransformer ->
                frameTransformerInstaller.installReceive(receiver, metadataTransformer, frameCryptor)
            }
        }
    }

    /**
     * @suppress
     */
    override fun onTrackSubscriptionFailed(
        sid: String,
        exception: Exception,
        participant: RemoteParticipant,
    ) {
        engine.rtcTelemetry?.subscriptionFailed(sid, exception)
        eventBus.postEvent(RoomEvent.TrackSubscriptionFailed(this, sid, exception, participant), coroutineScope)
    }

    /**
     * @suppress
     */
    override fun onTrackUnsubscribed(
        track: Track,
        publication: RemoteTrackPublication,
        participant: RemoteParticipant,
    ) {
        e2eeManager?.removeSubscribedTrack(track, publication, participant, this)
        frameMetadataManager.removeSubscribedTrack(track)
        eventBus.postEvent(RoomEvent.TrackUnsubscribed(this, track, publication, participant), coroutineScope)
    }

    /**
     * Initialize a [SurfaceViewRenderer] for rendering a video from this room.
     */
    // TODO(@dl): can this be moved out of Room/SDK?
    fun initVideoRenderer(viewRenderer: SurfaceViewRenderer) {
        viewRenderer.init(eglBase.eglBaseContext, null)
        viewRenderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        viewRenderer.setEnableHardwareScaler(false)
    }

    /**
     * Initialize a [TextureViewRenderer] for rendering a video from this room.
     */
    // TODO(@dl): can this be moved out of Room/SDK?
    fun initVideoRenderer(viewRenderer: TextureViewRenderer) {
        viewRenderer.init(eglBase.eglBaseContext, null)
        viewRenderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        viewRenderer.setEnableHardwareScaler(false)
    }

    private suspend fun emitWhenConnected(event: RoomEvent) {
        if (state == State.CONNECTED) {
            eventBus.postEvent(event)
        }
    }

    /**
     * Get stats for the publisher peer connection.
     *
     * @see getSubscriberRTCStats
     * @see getFilteredStats
     */
    fun getPublisherRTCStats(callback: RTCStatsCollectorCallback) = engine.getPublisherRTCStats(callback)

    /**
     * Get stats for the subscriber peer connection.
     *
     * @see getPublisherRTCStats
     * @see getFilteredStats
     */
    fun getSubscriberRTCStats(callback: RTCStatsCollectorCallback) = engine.getSubscriberRTCStats(callback)

    // Debug options

    /**
     * @suppress
     */
    @VisibleForTesting
    fun setReconnectionType(reconnectType: ReconnectType) {
        engine.reconnectType = reconnectType
    }
}

sealed class RoomException(message: String? = null, cause: Throwable? = null) :
    Exception(message, cause) {
    /**
     * @param statusCode HTTP status of the rejected signal connection: the validate endpoint's
     * status when it reported an error, otherwise the websocket handshake's. Null when the
     * failure did not come with an HTTP response, such as a network error.
     */
    class ConnectException(message: String? = null, cause: Throwable? = null, val statusCode: Int? = null) :
        RoomException(message, cause) {
        internal var fromWebSocketFailure = false
    }
}

internal fun unpackStreamId(packed: String): Pair<String, String?> {
    val parts = packed.split('|')
    if (parts.size != 2) {
        return Pair(packed, null)
    }
    return Pair(parts[0], parts[1])
}

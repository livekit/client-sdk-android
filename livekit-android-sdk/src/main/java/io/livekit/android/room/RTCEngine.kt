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

package io.livekit.android.room

import android.os.SystemClock
import androidx.annotation.CheckResult
import androidx.annotation.VisibleForTesting
import com.google.protobuf.ByteString
import com.google.protobuf.InvalidProtocolBufferException
import com.vdurmont.semver4j.Semver
import io.livekit.android.ConnectOptions
import io.livekit.android.RoomOptions
import io.livekit.android.dagger.InjectionNames
import io.livekit.android.e2ee.DataPacketCryptorManager
import io.livekit.android.e2ee.E2EEManager
import io.livekit.android.e2ee.EncryptedPacket
import io.livekit.android.events.DisconnectReason
import io.livekit.android.events.convert
import io.livekit.android.room.datatrack.DataTrackPublishException
import io.livekit.android.room.datatrack.DataTrackPublisherChannel
import io.livekit.android.room.datatrack.IncomingDataTrackManager
import io.livekit.android.room.datatrack.OutgoingDataTrackManager
import io.livekit.android.room.network.DefaultReconnectPolicy
import io.livekit.android.room.network.ReconnectContext
import io.livekit.android.room.network.ReconnectPolicy
import io.livekit.android.room.participant.Participant
import io.livekit.android.room.participant.ParticipantTrackPermission
import io.livekit.android.room.track.TrackException
import io.livekit.android.room.util.MediaConstraintKeys
import io.livekit.android.room.util.waitUntilConnected
import io.livekit.android.telemetry.RTCTelemetry
import io.livekit.android.telemetry.Telemetry
import io.livekit.android.telemetry.guarded
import io.livekit.android.util.CloseableCoroutineScope
import io.livekit.android.util.Either
import io.livekit.android.util.FlowObservable
import io.livekit.android.util.LKLog
import io.livekit.android.util.LoggingLevel
import io.livekit.android.util.Repeats
import io.livekit.android.util.TTLMap
import io.livekit.android.util.flow
import io.livekit.android.util.flowDelegate
import io.livekit.android.util.isRight
import io.livekit.android.util.nullSafe
import io.livekit.android.util.rethrowIfCancellationSignal
import io.livekit.android.util.withCheckLock
import io.livekit.android.util.withDeadline
import io.livekit.android.webrtc.DataChannelManager
import io.livekit.android.webrtc.DataPacketBuffer
import io.livekit.android.webrtc.DataPacketItem
import io.livekit.android.webrtc.RTCStatsGetter
import io.livekit.android.webrtc.copy
import io.livekit.android.webrtc.isConnected
import io.livekit.android.webrtc.isDisconnected
import io.livekit.android.webrtc.peerconnection.RTCThreadToken
import io.livekit.android.webrtc.peerconnection.executeBlockingOnRTCThread
import io.livekit.android.webrtc.peerconnection.launchBlockingOnRTCThread
import io.livekit.android.webrtc.toProtoSessionDescription
import io.livekit.ffi.TelemetryScope
import io.livekit.ffi.TelemetrySpan
import io.livekit.ffi.telemetryDisconnectReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import livekit.LivekitModels
import livekit.LivekitModels.AudioTrackFeature
import livekit.LivekitRtc
import livekit.LivekitRtc.JoinResponse
import livekit.LivekitRtc.LeaveRequest
import livekit.LivekitRtc.ReconnectResponse
import livekit.org.webrtc.DataChannel
import livekit.org.webrtc.IceCandidate
import livekit.org.webrtc.MediaConstraints
import livekit.org.webrtc.MediaStream
import livekit.org.webrtc.MediaStreamTrack
import livekit.org.webrtc.PeerConnection
import livekit.org.webrtc.PeerConnection.PeerConnectionState
import livekit.org.webrtc.PeerConnection.RTCConfiguration
import livekit.org.webrtc.RTCStatsCollectorCallback
import livekit.org.webrtc.RTCStatsReport
import livekit.org.webrtc.RtpReceiver
import livekit.org.webrtc.RtpSender
import livekit.org.webrtc.RtpTransceiver
import livekit.org.webrtc.RtpTransceiver.RtpTransceiverInit
import livekit.org.webrtc.SessionDescription
import uniffi.livekit_telemetry.SpanName
import uniffi.livekit_telemetry.SpanOutcome
import uniffi.livekit_telemetry.SpanStep
import uniffi.livekit_telemetry.TelemetryReconnectReason
import java.nio.ByteBuffer
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton
import kotlin.coroutines.Continuation
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import uniffi.livekit_telemetry.DisconnectReason as FfiDisconnectReason

/**
 * @suppress
 */
@Singleton
class RTCEngine
@Inject
internal constructor(
    val client: SignalClient,
    private val pctFactory: PeerConnectionTransport.Factory,
    @Named(InjectionNames.DISPATCHER_IO)
    private val ioDispatcher: CoroutineDispatcher,
    private val rtcThreadToken: RTCThreadToken,
    private val dataPacketCryptorFactory: DataPacketCryptorManager.Factory,
    private val outgoingDataTrackManager: OutgoingDataTrackManager,
    private val incomingDataTrackManager: IncomingDataTrackManager,
) : SignalClient.Listener {
    internal var listener: Listener? = null

    /**
     * The Room's telemetry scope; null when telemetry is off. Bound on the engine's and the signal
     * client's coroutines, so the Room handlers they drive log under the Room's session.
     */
    internal var telemetryScope: TelemetryScope? = null
        set(value) {
            field = value
            client.telemetryScope = value
        }

    /**
     * The Room's open `lk.connect` span while the user-initiated connect runs; the checkpoints
     * are stamped here and in [SignalClient].
     */
    internal var connectSpan: TelemetrySpan? = null
        set(value) {
            field = value
            client.connectSpan = value
        }

    /** The Room's RTC instrument; the signal client hands it a manual subscribe's intent. */
    internal var rtcTelemetry: RTCTelemetry?
        get() = client.rtcTelemetry
        set(value) {
            client.rtcTelemetry = value
        }

    /** Why this session ended, for telemetry, when the SDK's enum says less: the server's Leave reason, or a reconnect that gave up. */
    @Volatile
    internal var disconnectReasonForTelemetry: FfiDisconnectReason? = null

    /**
     * When the current connection attempt began, taken at the top of [joinImpl]. Cleared once the
     * primary transport connects, so the attempt is timed exactly once.
     */
    private var connectStartedAtMs: Long? = null

    /**
     * Reflects the combined connection state of SignalClient and primary PeerConnection.
     */
    @FlowObservable
    @get:FlowObservable
    var connectionState: ConnectionState by flowDelegate(ConnectionState.DISCONNECTED) { newVal, oldVal ->
        if (newVal == oldVal) {
            return@flowDelegate
        }
        when (newVal) {
            ConnectionState.CONNECTED -> {
                signalSessionState = SignalSessionState(ended = false)
                if (oldVal != ConnectionState.RESUMING) {
                    recordConnectionSetupTime()
                }
                if (oldVal == ConnectionState.DISCONNECTED || oldVal == ConnectionState.CONNECTING) {
                    LKLog.d { "primary ICE connected" }
                    listener?.onEngineConnected()
                } else if (oldVal == ConnectionState.RECONNECTING) {
                    LKLog.d { "primary ICE reconnected" }
                    listener?.onEngineReconnected()
                } else if (oldVal == ConnectionState.RESUMING) {
                    listener?.onEngineResumed()
                }
            }

            ConnectionState.DISCONNECTED -> {
                LKLog.d { "primary ICE disconnected" }
                if (oldVal == ConnectionState.CONNECTED) {
                    reconnect(primaryFailureReason())
                }
            }

            else -> {
            }
        }
    }

    @Volatile
    internal var reconnectType: ReconnectType = ReconnectType.DEFAULT

    @Volatile
    private var reconnectingJob: Job? = null

    /**
     * Replaced at each signal session boundary. Sender handles retain the state that owned their
     * transceiver, so cleanup cannot mutate a publisher after that session ends.
     */
    @Volatile
    private var signalSessionState = SignalSessionState(ended = true)

    @Volatile
    private var fullReconnectOnNext = false

    /**
     * Whether the server has turned resume off for this client, from the `ClientConfiguration` on
     * the most recent join or reconnect response. A deployment that cannot serve resumes says so
     * here, and sending one anyway only earns a rejection.
     */
    @Volatile
    private var serverDisabledResume = false

    internal var reconnectPolicy: ReconnectPolicy = DefaultReconnectPolicy()

    private val pendingTrackResolvers: MutableMap<String, Continuation<LivekitModels.TrackInfo>> =
        mutableMapOf()

    internal var regionUrlProvider: RegionUrlProvider? = null
    private var sessionUrl: String? = null
    private var sessionToken: String? = null
    private var connectOptions: ConnectOptions? = null
    private var lastRoomOptions: RoomOptions? = null
    private var participantSid: String? = null
    private var localParticipantIdentity: String? = null

    internal val serverVersion: Semver?
        get() = client.serverVersion

    internal val serverInfo: ServerInfo?
        get() = client.serverInfo

    private var publisherObserver: PublisherTransportObserver? = null
    private val subscriberObserver = SubscriberTransportObserver(this, client, rtcThreadToken)

    // Publisher created ahead of a single peer connection join so its offer rides in the /rtc/v1
    // request. configure adopts it into the transport and clears it; until then close disposes
    // it, as does the next join.
    private var earlyPublisher: PeerConnectionTransport? = null
    private var earlyPublisherObserver: DuplexTransportObserver? = null

    internal var transport: Transport? = null
    private var reliableDataChannel: DataChannel? = null
    private var reliableDataChannelSub: DataChannel? = null
    private var lossyDataChannel: DataChannel? = null
    private var lossyDataChannelSub: DataChannel? = null
    private var dataTrackDataChannelSub: DataChannel? = null
    private val dataTrackPublisherChannel = DataTrackPublisherChannel(rtcThreadToken)
    private var reliableDataChannelManager: DataChannelManager? = null
    private var reliableBufferedAmountJob: Job? = null
    private var reliableDataChannelSubManager: DataChannelManager? = null
    private var lossyDataChannelManager: DataChannelManager? = null
    private var lossyDataChannelSubManager: DataChannelManager? = null

    private val reliableStateLock = Object()
    private var reliableDataSequence: Int = 1
    private val reliableMessageBuffer = DataPacketBuffer(RELIABLE_RETRY_AMOUNT)
    private val reliableReceivedState = TTLMap<String, Int>(RELIABLE_RECEIVE_STATE_TTL_MS)

    private var isSubscriberPrimary = false

    private val nonValidPayloads = Repeats()
    private val missingIceTransports = Repeats()

    @Volatile
    private var isClosed = true

    @Volatile
    private var hasPublished = false

    private var coroutineScope = CloseableCoroutineScope(SupervisorJob() + ioDispatcher)

    internal var e2EEManager: E2EEManager? = null
    private val dataPacketCryptorManager: DataPacketCryptorManager?
        get() = e2EEManager?.dataPacketCryptorManager

    /**
     * Note: If this lock is ever used in conjunction with the RTC thread,
     * this must be grabbed on the RTC thread to prevent deadlocks.
     */
    private var configurationLock = Mutex()

    /**
     * Prevents concurrent publisher negotiations which can cause ICE gathering
     * race conditions and connection failures.
     */
    private val negotiatePublisherMutex = Mutex()

    init {
        client.listener = this
    }

    suspend fun join(
        url: String,
        token: String,
        options: ConnectOptions,
        roomOptions: RoomOptions,
    ): JoinResponse {
        coroutineScope.close()
        coroutineScope = CloseableCoroutineScope(SupervisorJob() + ioDispatcher + Telemetry.currentScope.asContextElement(telemetryScope))
        sessionUrl = url
        sessionToken = token
        disconnectReasonForTelemetry = null
        updateTelemetryServer()
        connectOptions = options
        lastRoomOptions = roomOptions
        return joinImpl(url, token, options, roomOptions)
    }

    /**
     * Hands the time from the start of [joinImpl] to the primary transport connecting to the
     * publisher, which lowers the start bitrate hint for a slow connection. Runs for the initial
     * join and for a full reconnect, which both go through [joinImpl] and build a new publisher;
     * a resume keeps its peer connections and their estimator, so it never records one. The
     * publisher also knows when the attempt began, so a video offer created before this fires
     * (an app publishing as soon as the join completes) uses the time elapsed so far.
     */
    private fun recordConnectionSetupTime() {
        val startedAtMs = connectStartedAtMs ?: return
        connectStartedAtMs = null
        val setupTime = (SystemClock.elapsedRealtime() - startedAtMs).milliseconds
        LKLog.i { "connection setup took ${setupTime.inWholeMilliseconds} ms" }
        transport?.publisher?.setConnectionSetupTime(setupTime)
    }

    suspend fun joinImpl(
        url: String,
        token: String,
        options: ConnectOptions,
        roomOptions: RoomOptions,
    ): JoinResponse = coroutineScope {
        val startedAtMs = SystemClock.elapsedRealtime()
        connectStartedAtMs = startedAtMs
        if (connectionState == ConnectionState.DISCONNECTED) {
            connectionState = ConnectionState.CONNECTING
        }
        var effectiveOptions = options
        if (earlyPublisher != null) {
            closeEarlyPublisher()
        }
        if (effectiveOptions.singlePeerConnection) {
            val observer = DuplexTransportObserver(this@RTCEngine, client, rtcThreadToken)
            val publisher = pctFactory.create(
                makeRTCConfig(null, effectiveOptions),
                observer,
                observer,
                singlePeerConnection = true,
            )
            earlyPublisherObserver = observer
            earlyPublisher = publisher
            createPublisherDataChannels(publisher)
        }

        val offerValue = when (val earlyOffer = earlyPublisher?.createInitialOffer(getPublisherOfferConstraints())) {
            is Either.Left -> earlyOffer.value.sessionDescription.toProtoSessionDescription(earlyOffer.value.offerId)
            else -> null
        }

        val joinResponse = try {
            client.join(url, token, options, roomOptions, offerValue)
        } catch (e: RoomException.ConnectException) {
            // A server that predates /rtc/v1 answers that handshake with 404.
            if (!options.singlePeerConnection || e.statusCode != 404) {
                onError(e)
                throw e
            }
            LKLog.w { "server has no /rtc/v1 path, retrying on the legacy path with dual peer connections" }
            effectiveOptions = options.copy(singlePeerConnection = false)
            connectOptions = effectiveOptions
            closeEarlyPublisher()
            try {
                client.join(url, token, effectiveOptions, roomOptions)
            } catch (e: RoomException.ConnectException) {
                onError(e)
                throw e
            }
        }
        // A replaced attempt's JOIN completing this join is not this attempt's checkpoint.
        val joinSpan = connectSpan?.takeIf { client.lastJoinCurrent }
        guarded {
            joinSpan?.step(SpanStep.Signal)
            joinSpan?.step(SpanStep.JoinRecv)
        }
        ensureActive()

        // The session now lives at this url, which is not necessarily the one it started on: a
        // full reconnect may have failed over to another region. Record it so the next episode
        // starts from here. A resume names a participant that only exists on this node, so
        // resuming against the url the room was originally dialled with cannot succeed.
        sessionUrl = url

        // An absent ClientConfiguration yields the default instance, whose resumeConnection is
        // UNSET rather than DISABLED, so this needs no presence check.
        serverDisabledResume =
            joinResponse.clientConfiguration.resumeConnection == LivekitModels.ClientConfigSetting.DISABLED

        if (joinResponse.hasParticipant()) {
            localParticipantIdentity = joinResponse.participant.identity
        }
        // Participants first, then the original join bytes (Swift order): UniFFI discovers
        // tracks once publishers are registered, and re-encoding would drop newer fields.
        listener?.onJoinResponse(joinResponse)
        incomingDataTrackManager.handleSfuJoinResponse(
            client.lastJoinEncoded
                ?: LivekitRtc.SignalResponse.newBuilder()
                    .setJoin(joinResponse)
                    .build()
                    .toByteArray(),
        )
        listener?.reattachRemoteDataTracks()
        isClosed = false
        listener?.onSignalConnected(false)

        isSubscriberPrimary = !effectiveOptions.singlePeerConnection && joinResponse.subscriberPrimary

        configure(joinResponse, effectiveOptions)
        guarded { joinSpan?.step(SpanStep.PcCreated) }
        // The publisher created above needs the attempt's start time before its first offer, in
        // case video is published before the primary transport connects.
        transport?.publisher?.setConnectStartedAt(startedAtMs)

        // Subscriber-primary defers the publisher PC until something is published. After a full
        // reconnect `hasPublished` is still set, so re-negotiate here — otherwise the ICE wait
        // stalls and data-track republish never runs.
        if (transport?.shouldNegotiatePublisherOnJoin(hasPublished) == true) {
            negotiatePublisher()
        }

        client.onReadyForResponses()

        return@coroutineScope joinResponse
    }

    private suspend fun configure(joinResponse: JoinResponse, connectOptions: ConnectOptions) {
        launchBlockingOnRTCThread(rtcThreadToken) {
            configurationLock.withCheckLock(
                {
                    ensureActive()
                    if (transport != null) {
                        // already configured
                        return@launchBlockingOnRTCThread
                    }
                },
            ) {
                val publisherObserver = earlyPublisherObserver ?: PublisherTransportObserver(this@RTCEngine, client, rtcThreadToken)
                this@RTCEngine.publisherObserver = publisherObserver

                participantSid = if (joinResponse.hasParticipant()) {
                    joinResponse.participant.sid
                } else {
                    null
                }

                // Setup peer connections
                val rtcConfig = makeRTCConfig(Either.Left(joinResponse), connectOptions)

                val publisher = earlyPublisher?.also {
                    it.updateRTCConfig(rtcConfig)
                    hasPublished = true
                } ?: pctFactory.create(
                    rtcConfig,
                    publisherObserver,
                    publisherObserver,
                    singlePeerConnection = connectOptions.singlePeerConnection,
                )

                val connectionStateListener: PeerConnectionStateListener = { newState ->
                    LKLog.v { "onIceConnection new state: $newState" }
                    if (newState.isConnected()) {
                        connectionState = ConnectionState.CONNECTED
                    } else if (newState.isDisconnected()) {
                        connectionState = ConnectionState.DISCONNECTED
                    }
                }

                if (this@RTCEngine.isSubscriberPrimary) {
                    // in subscriber primary mode, server side opens sub data channels.
                    subscriberObserver.dataChannelListener = onDataChannel@{ dataChannel: DataChannel ->
                        when (dataChannel.label()) {
                            RELIABLE_DATA_CHANNEL_LABEL -> reliableDataChannelSub = dataChannel
                            LOSSY_DATA_CHANNEL_LABEL -> lossyDataChannelSub = dataChannel
                            DATA_TRACK_DATA_CHANNEL_LABEL -> dataTrackDataChannelSub = dataChannel
                            else -> return@onDataChannel
                        }
                        dataChannel.registerObserver(DataChannelObserver(dataChannel))
                    }

                    subscriberObserver.connectionChangeListener = connectionStateListener
                    // Also reconnect on publisher disconnect
                    publisherObserver.connectionChangeListener = { newState ->
                        if (newState.isDisconnected()) {
                            reconnect(TelemetryReconnectReason.PUBLISHER_FAILED)
                        }
                    }
                } else {
                    publisherObserver.connectionChangeListener = connectionStateListener
                }

                if (connectOptions.singlePeerConnection) {
                    transport = SinglePeerConnectionTransport(
                        publisher,
                        publisherObserver,
                    )
                } else {
                    val subscriber = runCatching { pctFactory.create(rtcConfig, subscriberObserver, null) }
                        .onFailure { publisher.close() }
                        .getOrThrow()

                    transport = DualPeerConnectionTransport(
                        publisher,
                        subscriber,
                        publisherObserver,
                        subscriberObserver,
                        joinResponse.subscriberPrimary,
                        joinResponse.fastPublish,
                    )
                }

                ensureActive()
                if (earlyPublisher == null) {
                    createPublisherDataChannels(publisher)
                }
                // The transport owns the publisher from here on.
                earlyPublisher = null
                earlyPublisherObserver = null
            }
        }
    }

    /**
     * @param builder an optional builder to include other parameters related to the track
     */
    suspend fun addTrack(
        cid: String,
        name: String,
        kind: LivekitModels.TrackType,
        stream: String?,
        builder: LivekitRtc.AddTrackRequest.Builder = LivekitRtc.AddTrackRequest.newBuilder(),
    ): LivekitModels.TrackInfo {
        synchronized(pendingTrackResolvers) {
            if (pendingTrackResolvers[cid] != null) {
                throw TrackException.DuplicateTrackException("Track with same ID $cid has already been published!")
            }
        }

        // Suspend until signal client receives message confirming track publication.
        return withDeadline(20.seconds) {
            suspendCancellableCoroutine { cont ->
                synchronized(pendingTrackResolvers) {
                    pendingTrackResolvers[cid] = cont
                }
                cont.invokeOnCancellation {
                    synchronized(pendingTrackResolvers) {
                        if (pendingTrackResolvers[cid] === cont) {
                            pendingTrackResolvers.remove(cid)
                        }
                    }
                }
                client.sendAddTrack(
                    cid = cid,
                    name = name,
                    type = kind,
                    stream = stream,
                    builder = builder,
                )
            }
        }
    }

    internal suspend fun createSenderTransceiver(
        rtcTrack: MediaStreamTrack,
        transInit: RtpTransceiverInit,
    ): SenderTransceiverHandle? {
        val sessionState = signalSessionState
        val publisher = transport?.publisher ?: return null
        val transceiver = publisher.withPeerConnection {
            addTransceiver(rtcTrack, transInit)
        } ?: return null
        return SenderTransceiverHandle(publisher, transceiver, sessionState)
    }

    fun updateSubscriptionPermissions(
        allParticipants: Boolean,
        participantTrackPermissions: List<ParticipantTrackPermission>,
    ) {
        client.sendUpdateSubscriptionPermissions(allParticipants, participantTrackPermissions)
    }

    fun updateMuteStatus(sid: String, muted: Boolean) {
        client.sendMuteTrack(sid, muted)
    }

    fun updateLocalAudioTrack(sid: String, features: Collection<AudioTrackFeature>) {
        client.sendUpdateLocalAudioTrack(sid, features)
    }

    fun close(reason: String = "Normal Closure") {
        if (isClosed) {
            // A join that ends before its response leaves the engine closed with the early
            // publisher still held.
            if (earlyPublisher != null) {
                executeBlockingOnRTCThread(rtcThreadToken) {
                    runBlocking {
                        configurationLock.withLock {
                            closeEarlyPublisher()
                        }
                    }
                }
            }
            return
        }
        LKLog.v { "Close - $reason" }
        isClosed = true
        reconnectingJob?.cancel()
        reconnectingJob = null
        coroutineScope.close()
        hasPublished = false
        sessionUrl = null
        sessionToken = null
        connectOptions = null
        lastRoomOptions = null
        participantSid = null
        localParticipantIdentity = null
        regionUrlProvider = null
        endSignalSession()
        abortPendingPublishTracks()
        closeResources(reason)
        outgoingDataTrackManager.close()
        incomingDataTrackManager.close()
        connectionState = ConnectionState.DISCONNECTED

        synchronized(reliableStateLock) {
            reliableDataSequence = 1
            reliableMessageBuffer.clear()
            reliableReceivedState.clear()
        }
    }

    private fun closeResources(reason: String) {
        executeBlockingOnRTCThread(rtcThreadToken) {
            runBlocking {
                configurationLock.withLock {
                    publisherObserver?.connectionChangeListener = null
                    subscriberObserver.connectionChangeListener = null
                    transport?.close()
                    transport = null
                    closeEarlyPublisher()
                    reliableDataChannelSubManager?.dispose()
                    reliableDataChannelSubManager = null
                    reliableDataChannelSub = null
                    lossyDataChannelSubManager?.dispose()
                    lossyDataChannelSubManager = null
                    lossyDataChannelSub = null
                    dataTrackDataChannelSub = null
                    isSubscriberPrimary = false
                }
            }
        }
        client.close(reason = reason)
    }

    /**
     * Marks the current signal session as finished, so publish cleanup that resumes afterwards
     * leaves the publisher alone.
     *
     * Precedes [abortPendingPublishTracks]: each abort unwinds a publish into that cleanup, and
     * on some paths the reconnect which would otherwise end the session only runs later, when
     * the socket closes.
     */
    private fun endSignalSession() {
        signalSessionState = SignalSessionState(ended = true)
    }

    /**
     * The app is disconnecting: ends the signal session and aborts each pending publish with
     * [cause] as its abort's cause, so the publish reports a stop, not a failure. Runs before the
     * leave request, as the server's answer to it and the closing socket abort without a cause.
     */
    internal fun stopPendingPublishes(cause: CancellationException) {
        endSignalSession()
        abortPendingPublishTracks(cause)
    }

    private fun abortPendingPublishTracks(cause: CancellationException? = null) {
        synchronized(pendingTrackResolvers) {
            pendingTrackResolvers.values.forEach {
                it.resumeWithException(TrackException.PublishException("pending track aborted", cause))
            }
            pendingTrackResolvers.clear()
        }
    }

    /**
     * reconnect Signal and PeerConnections
     */
    @VisibleForTesting(otherwise = VisibleForTesting.PACKAGE_PRIVATE)
    fun reconnect() = reconnect(TelemetryReconnectReason.DEBUG)

    /** Which peer connection failed, for telemetry: a single peer connection is the whole transport. */
    private fun primaryFailureReason() = when {
        connectOptions?.singlePeerConnection == true -> TelemetryReconnectReason.TRANSPORT_FAILED
        isSubscriberPrimary -> TelemetryReconnectReason.SUBSCRIBER_FAILED
        else -> TelemetryReconnectReason.PUBLISHER_FAILED
    }

    /** One reconnect cycle = one `lk.reconnect` span; attempts are its checkpoints. */
    @Synchronized
    @VisibleForTesting(otherwise = VisibleForTesting.PACKAGE_PRIVATE)
    internal fun reconnect(reason: TelemetryReconnectReason) {
        if (reconnectingJob?.isActive == true) {
            LKLog.d { "Reconnection is already in progress" }
            return
        }
        if (this.isClosed) {
            LKLog.d { "Skip reconnection - engine is closed" }
            return
        }
        var url = sessionUrl
        val token = sessionToken
        if (url == null || token == null) {
            LKLog.w { "couldn't reconnect, no url or no token" }
            return
        }
        val forceFullReconnect = fullReconnectOnNext
        fullReconnectOnNext = false
        endSignalSession()
        // A replaced attempt's close still reconnects, as before, but is not this session's reconnect to trace.
        val reconnectSpan = guarded { telemetryScope?.takeIf { client.isCurrentAttempt() }?.start(SpanName.Reconnect(reason), null) }
        val job = coroutineScope.launch(Telemetry.currentSpan.asContextElement(reconnectSpan)) {
            var hasResumedOnce = false
            var hasReconnectedOnce = false

            val reconnectStartTime = SystemClock.elapsedRealtime()
            val reconnectPolicy = this@RTCEngine.reconnectPolicy

            // Whether the next attempt may still resume. A resume keeps the peer connections, the
            // published tracks and the buffered reliable messages, so it is worth more than the
            // single try it used to get -- but only for as long as the server still has a
            // participant to resume onto. See [RESUME_WINDOW_MS].
            var mayResume = !forceFullReconnect

            for (retries in 0 until MAX_RECONNECT_RETRIES) {
                ensureActive()
                if (retries != 0) {
                    yield()
                }

                if (isClosed) {
                    LKLog.v { "RTCEngine closed, aborting reconnection" }
                    break
                }

                val reconnectContext = ReconnectContext(
                    retryCount = retries,
                    elapsedTime = (SystemClock.elapsedRealtime() - reconnectStartTime).milliseconds,
                )
                val startDelay = reconnectPolicy.getNextRetryDelay(reconnectContext)
                if (startDelay == null) {
                    LKLog.i { "cancelling reconnection due to policy." }
                    break
                }

                LKLog.i { "Reconnecting to signal, attempt ${retries + 1}" }
                delay(startDelay)

                // A `RECONNECT` leave that landed while this episode was running is the server
                // saying it has already dropped the participant, so there is nothing left to
                // resume onto. Read here rather than only at the start of the episode: the leave
                // routinely arrives *during* an attempt, which is how the server answers a resume
                // it cannot honour.
                if (fullReconnectOnNext) {
                    fullReconnectOnNext = false
                    mayResume = false
                }

                // The server can turn resume off for this client in its ClientConfiguration.
                // Checked each iteration so a setting that arrives on a reconnect response takes
                // effect too.
                if (mayResume && serverDisabledResume) {
                    LKLog.d { "Server disabled resume, using full reconnect." }
                    mayResume = false
                }

                // Past the server's window the participant is gone and a resume can only be
                // rejected, so stop spending attempts on it.
                if (mayResume && SystemClock.elapsedRealtime() - reconnectStartTime > RESUME_WINDOW_MS) {
                    LKLog.d { "Resume window elapsed, switching to full reconnect." }
                    mayResume = false
                }

                val isFullReconnect = when (reconnectType) {
                    ReconnectType.DEFAULT -> !mayResume
                    ReconnectType.FORCE_SOFT_RECONNECT -> false
                    ReconnectType.FORCE_FULL_RECONNECT -> true
                }
                guarded { reconnectSpan?.step(SpanStep.Attempt((retries + 1).toUInt(), isFullReconnect)) }

                // A resume names a participant that only exists on the node its session was
                // established on, so it has to go back to the same url. Failing over to another
                // region belongs to a full reconnect, which brings up a new session and can be
                // served anywhere. Mirrors client-sdk-js, where only restartConnection() takes a
                // region url while resumeConnection() always reuses the connected one.
                if (isFullReconnect && retries != 0) {
                    try {
                        url = regionUrlProvider?.getNextBestRegionUrl() ?: url
                    } catch (e: Exception) {
                        e.rethrowIfCancellationSignal()
                        LKLog.d(e) { "Exception while getting next best region url while reconnecting." }
                    }
                }

                var lastMessageSeq: Int? = null
                val connectOptions = connectOptions ?: ConnectOptions()
                if (isFullReconnect) {
                    LKLog.v { "Attempting full reconnect." }

                    if (!hasReconnectedOnce) {
                        hasReconnectedOnce = true
                        listener?.onEngineReconnecting()
                    }
                    connectionState = ConnectionState.RECONNECTING
                    try {
                        closeResources("Full Reconnecting")
                        listener?.onFullReconnecting()
                        joinImpl(url!!, token, connectOptions, lastRoomOptions ?: RoomOptions())
                    } catch (e: Exception) {
                        e.rethrowIfCancellationSignal()
                        logReconnectFailure(e)
                        // reconnect failed, retry.
                        continue
                    }
                } else {
                    if (!hasResumedOnce) {
                        hasResumedOnce = true
                        listener?.onEngineResuming()
                    }
                    connectionState = ConnectionState.RESUMING
                    LKLog.v { "Attempting soft reconnect." }
                    transport?.prepareForIceRestart()
                    try {
                        val response = client.reconnect(url!!, token, participantSid)
                        if (response is Either.Left) {
                            val reconnectResponse = response.value
                            val rtcConfig = makeRTCConfig(Either.Right(reconnectResponse), connectOptions)
                            transport?.updateRTCConfig(rtcConfig)
                            lastMessageSeq = reconnectResponse.lastMessageSeq
                            serverDisabledResume = reconnectResponse.clientConfiguration.resumeConnection ==
                                LivekitModels.ClientConfigSetting.DISABLED
                        } else {
                            LKLog.w { "Did not receive reconnect response" }
                        }
                        client.onReadyForResponses()
                    } catch (e: Exception) {
                        e.rethrowIfCancellationSignal()
                        logReconnectFailure(e)
                        // The signal socket failed, which says nothing about the peer connections:
                        // they are untouched, and unless the media transport failed too the server
                        // has not started the timer that drops the participant. So leave
                        // `mayResume` set and try to resume again -- the window check above is what
                        // bounds it.
                        //
                        // This helps for failures that surface quickly: a refused connection while
                        // a node drains, a DNS failure, a TLS error. A resume that hangs instead is
                        // unaffected, because SIGNAL_CONNECT_TIMEOUT matches RESUME_WINDOW_MS, so
                        // the window has already elapsed by the time it gives up.
                        continue
                    }

                    LKLog.v { "ws reconnected, restarting ICE" }
                    listener?.onSignalConnected(true)

                    // trigger publisher reconnect
                    // only restart publisher if it's needed
                    if (hasPublished) {
                        negotiatePublisher()
                    }
                }

                ensureActive()
                if (isClosed) {
                    LKLog.v { "RTCEngine closed, aborting reconnection" }
                    break
                }

                withTimeoutOrNull(MAX_ICE_CONNECT_TIMEOUT_MS.toLong()) {
                    // wait until publisher ICE connected
                    transport?.waitUntilConnected(hasPublished)
                }

                ensureActive()
                if (isClosed) {
                    LKLog.v { "RTCEngine closed, aborting reconnection" }
                    break
                }

                // The socket can come back and then close again while ICE is recovering. Media
                // connecting afterwards would otherwise finish this episode with no signalling at
                // all, and the close that killed it found this job still running and returned.
                // Recovering is a signal-level failure like any other, so the peer connections are
                // still worth resuming onto -- leave `mayResume` alone and take another attempt.
                // Mirrors the re-check client-sdk-js does before declaring a resume done.
                if (!client.isConnected) {
                    LKLog.w { "Signal connection severed during reconnect, retrying." }
                    continue
                }

                val connected = transport?.isConnected(hasPublished) == true
                if ((connectionState == ConnectionState.CONNECTED || connectionState == ConnectionState.RESUMING) && connected
                ) {
                    if (connectionState == ConnectionState.RESUMING) {
                        connectionState = ConnectionState.CONNECTED
                    }
                    if (lastMessageSeq != null) {
                        resendReliableMessagesForResume(lastMessageSeq).onFailure { e ->
                            LKLog.w(e) {
                                "Reliable data replay did not complete on resume; " +
                                    "buffered items remain queued for the next resume."
                            }
                        }
                    }
                    // Is connected, notify and return.
                    regionUrlProvider?.clearAttemptedRegions()
                    client.onPCConnected()
                    if (isFullReconnect) {
                        outgoingDataTrackManager.republishTracks()
                    }
                    incomingDataTrackManager.resendSubscriptionUpdates()
                    guarded { reconnectSpan?.end(SpanOutcome.OK, null) }
                    listener?.onPostReconnect(isFullReconnect)
                    return@launch
                }

                // The signal side came back but the media transport did not. An ICE restart has
                // already been tried on these peer connections and did not converge, so there is
                // nothing a further resume could recover -- rebuild them instead.
                if (!isFullReconnect) {
                    LKLog.d { "Resume reached signal but not media, escalating to full reconnect." }
                    mayResume = false
                }

                // Didn't manage to reconnect, check if should continue to next attempt.
                val curReconnectTime = SystemClock.elapsedRealtime() - reconnectStartTime
                if (curReconnectTime > MAX_RECONNECT_TIMEOUT) {
                    break
                }
            }

            val gaveUp = !isClosed // else disconnect() won
            guarded { if (gaveUp) reconnectSpan?.fail("ReconnectFailed") else reconnectSpan?.cancel() }
            if (gaveUp) disconnectReasonForTelemetry = FfiDisconnectReason.RECONNECT_FAILED
            close("Failed reconnecting")
            listener?.onEngineDisconnected(DisconnectReason.UNKNOWN_REASON)
        }

        reconnectingJob = job
        job.invokeOnCompletion { cause ->
            guarded { reconnectSpan?.takeIf { !it.isEnded() }?.cancel() }
            if (reconnectingJob == job) {
                reconnectingJob = null
            }
            // A `RECONNECT` leave can land while this job is finishing its post-reconnect work.
            // The socket close that follows finds the job still active and returns, so nothing
            // else would pick the request up. Dispatch it here, once the job is clear -- any
            // earlier and reconnect() would bail on the job that is making the call.
            if (cause == null && fullReconnectOnNext && !isClosed) {
                LKLog.d { "Full reconnect requested during recovery, dispatching." }
                reconnect(TelemetryReconnectReason.SIGNAL_DISCONNECTED)
            }
        }
    }

    internal fun negotiatePublisher() {
        // Mark intent to publish before checking Signal state so reconnect() can
        // re-trigger negotiation even if the first attempt occurs before Signal connects.
        hasPublished = true

        if (!client.isConnected) {
            return
        }

        coroutineScope.launch {
            negotiatePublisherMutex.withLock {
                transport?.publisher?.negotiate?.invoke(getPublisherOfferConstraints())
            }
        }
    }

    @CheckResult
    internal suspend fun sendData(dataPacket: LivekitModels.DataPacket): Result<Unit> {
        try {
            ensurePublisherConnected(dataPacket.kind)
        } catch (e: Exception) {
            e.rethrowIfCancellationSignal()
            return Result.failure(e)
        }

        fun sendDataImpl(dataPacket: LivekitModels.DataPacket): Result<Unit> {
            try {
                // Redeclare to make variable
                var dataPacket = dataPacket

                val e2EEManager = e2EEManager
                val dataEncryptionEnabled = e2EEManager?.isDataChannelEncryptionEnabled() ?: false
                if (dataEncryptionEnabled && e2EEManager != null) {
                    val encryptedPacketPayload = dataPacket.asEncryptedPacketPayload()
                    if (encryptedPacketPayload != null) {
                        // Never fall back to sending the packet unencrypted.
                        val encryptedData = e2EEManager.encrypt(encryptedPacketPayload.toByteArray())
                            ?: return Result.failure(IllegalStateException("failed to encrypt data packet, is a key set for the current key index?"))
                        dataPacket = with(dataPacket.toBuilder()) {
                            encryptedPacket = with(LivekitModels.EncryptedPacket.newBuilder()) {
                                encryptedValue = ByteString.copyFrom(encryptedData.payload)
                                iv = ByteString.copyFrom(encryptedData.iv)
                                keyIndex = encryptedData.keyIndex
                                encryptionType = LivekitModels.Encryption.Type.GCM
                                build()
                            }
                            build()
                        }
                    }
                }

                val isReliable = dataPacket.kind == LivekitModels.DataPacket.Kind.RELIABLE
                if (isReliable) {
                    dataPacket = dataPacket.toBuilder()
                        .setSequence(reliableDataSequence)
                        .build()
                }

                val packetBytes = dataPacket.toByteArray()

                if (packetBytes.size > MAX_DATA_PACKET_SIZE) {
                    return Result.failure(IllegalArgumentException("packet size (${packetBytes.size}) exceeds the max size (${MAX_DATA_PACKET_SIZE})"))
                }

                if (isReliable && this.connectionState == ConnectionState.RECONNECTING) {
                    reliableMessageBuffer.queue(DataPacketItem(ByteBuffer.wrap(packetBytes), dataPacket.sequence))
                    reliableDataSequence++
                    return Result.success(Unit)
                }
                val buf = DataChannel.Buffer(
                    ByteBuffer.wrap(packetBytes),
                    true,
                )
                val channel = dataChannelForKind(dataPacket.kind)
                    ?: throw RoomException.ConnectException("channel not established for ${dataPacket.kind.name}")

                if (!channel.send(buf)) {
                    return Result.failure(
                        RoomException.ConnectException("failed to send data packet for ${dataPacket.kind.name}"),
                    )
                }

                if (isReliable) {
                    // Wrap a fresh ByteBuffer so the queued item's position stays at 0; the
                    // ByteBuffer just sent has been drained by DataChannel.send.
                    reliableMessageBuffer.queue(DataPacketItem(ByteBuffer.wrap(packetBytes), dataPacket.sequence))
                    reliableDataSequence++
                    reliableMessageBuffer.trim(channel.bufferedAmount())
                }
            } catch (e: Exception) {
                e.rethrowIfCancellationSignal()
                return Result.failure(e)
            }
            return Result.success(Unit)
        }

        if (dataPacket.kind == LivekitModels.DataPacket.Kind.RELIABLE) {
            synchronized(reliableStateLock) {
                return sendDataImpl(dataPacket)
            }
        } else {
            return sendDataImpl(dataPacket)
        }
    }

    internal suspend fun resendReliableMessagesForResume(lastMessageSeq: Int): Result<Unit> {
        try {
            ensurePublisherConnected(LivekitModels.DataPacket.Kind.RELIABLE)
        } catch (e: Exception) {
            e.rethrowIfCancellationSignal()
            return Result.failure(e)
        }
        val channel = dataChannelForKind(LivekitModels.DataPacket.Kind.RELIABLE)
            ?: return Result.failure(NullPointerException("reliable channel not established!"))

        synchronized(reliableStateLock) {
            reliableMessageBuffer.popToSequence(lastMessageSeq)
            for (item in reliableMessageBuffer.getAll()) {
                // Send a duplicate so the underlying buffer keeps position=0 and survives
                // multiple resume attempts. DataChannel.send drains the buffer's position to
                // its limit; without duplicate(), the second replay would send empty bytes.
                if (!channel.send(DataChannel.Buffer(item.data.duplicate(), true))) {
                    return Result.failure(
                        RoomException.ConnectException(
                            "failed to replay reliable data packet at sequence ${item.sequence}",
                        ),
                    )
                }
            }
        }

        return Result.success(Unit)
    }

    internal suspend fun waitForBufferStatusLow(kind: LivekitModels.DataPacket.Kind) {
        try {
            ensurePublisherConnected(kind)
        } catch (e: Exception) {
            e.rethrowIfCancellationSignal()
            return
        }
        val manager = dataChannelManagerForKind(kind) ?: return
        manager.waitForBufferedAmountLow(DATA_CHANNEL_LOW_THRESHOLD.toLong())
    }

    @Throws(exceptionClasses = [RoomException.ConnectException::class])
    private suspend fun ensurePublisherConnected(kind: LivekitModels.DataPacket.Kind) {
        if (transport?.publisher == null) {
            throw RoomException.ConnectException("Publisher isn't setup yet! Is the room connected?")
        }

        // Only a subscriber-primary publisher is left unnegotiated by the join.
        if (isSubscriberPrimary &&
            transport?.publisher?.isConnected() != true &&
            transport?.publisher?.iceConnectionState() != PeerConnection.IceConnectionState.CHECKING
        ) {
            this.negotiatePublisher()
        }

        // Ensure data channel exists
        dataChannelForKind(kind) ?: throw RoomException.ConnectException("Publisher data channel not established for ${kind.name}; is the room connected?")

        val channelManager = dataChannelManagerForKind(kind)
            ?: throw RoomException.ConnectException("Publisher data channel manager not established for ${kind.name}; is the room connected?")
        if (channelManager.state == DataChannel.State.OPEN) {
            return
        }

        // wait until publisher ICE connected
        val endTime = SystemClock.elapsedRealtime() + MAX_ICE_CONNECT_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < endTime) {
            if (transport?.publisher?.isConnected() == true &&
                channelManager.state == DataChannel.State.OPEN
            ) {
                return
            }
            delay(50)
        }

        throw RoomException.ConnectException(
            "could not establish publisher connection: publisher state: ${publisherObserver?.connectionState}, channel state: ${channelManager.state}",
        )
    }

    /**
     * Negotiates the publisher if needed and waits until the `_data_track` channel is open.
     *
     * Data-track publish must not proceed until then: [sendDataTrackPackets] queues at most one
     * frame while the channel is not [DataChannel.State.OPEN].
     *
     * [DataTrackPublisherChannel] re-reads its manager each pass rather than capturing it, so a
     * publish in flight when a full reconnect swaps the transport waits for the replacement
     * channel instead of failing against a disposed one. A real [close] fails it as a disconnect.
     */
    @Throws(exceptionClasses = [DataTrackPublishException::class])
    internal suspend fun ensureDataTrackPublisherConnected() {
        // Always mark publish intent so a full reconnect's joinImpl renegotiates even if this
        // wait started against a torn-down publisher transport.
        if (isSubscriberPrimary) {
            val publisherTransport = transport?.publisher
            val iceChecking = publisherTransport?.iceConnectionState() ==
                PeerConnection.IceConnectionState.CHECKING
            if (publisherTransport?.isConnected() != true && !iceChecking) {
                negotiatePublisher()
            }
        }

        val opened = dataTrackPublisherChannel.awaitOpen(MAX_ICE_CONNECT_TIMEOUT_MS.toLong()) { isClosed }
        when (opened) {
            true -> return
            false -> throw DataTrackPublishException.Disconnected(
                "Lost the connection while establishing the publisher data track channel",
            )
            null -> throw DataTrackPublishException.Timeout(
                "Timed out establishing the publisher data track channel",
            )
        }
    }

    /**
     * Closes the early publisher when one is still unadopted, and the publisher's data channels
     * with it. The 404 fallback calls this so the legacy join starts from nothing, a join calls
     * it for the publisher of an earlier join that ended before its response, and close and
     * closeResources call it when tearing the connection down.
     */
    private suspend fun closeEarlyPublisher() {
        earlyPublisher?.close()
        earlyPublisher = null
        earlyPublisherObserver = null
        reliableBufferedAmountJob?.cancel()
        reliableBufferedAmountJob = null
        reliableDataChannelManager?.dispose()
        reliableDataChannelManager = null
        reliableDataChannel = null
        lossyDataChannelManager?.dispose()
        lossyDataChannelManager = null
        lossyDataChannel = null
        dataTrackPublisherChannel.detach()
    }

    /**
     * Creates the publisher's three data channels on [publisher]: reliable, lossy, and the
     * `_data_track` channel handed to [dataTrackPublisherChannel]. They are created before the
     * publisher's first offer, so that offer carries their `m=application` section.
     */
    private suspend fun createPublisherDataChannels(publisher: PeerConnectionTransport) {
        val reliableInit = DataChannel.Init()
        reliableInit.ordered = true
        reliableDataChannel = publisher.withPeerConnection {
            createDataChannel(
                RELIABLE_DATA_CHANNEL_LABEL,
                reliableInit,
            ).also { dataChannel ->
                val dataChannelManager = DataChannelManager(dataChannel, DataChannelObserver(dataChannel), rtcThreadToken)
                reliableDataChannelManager = dataChannelManager
                dataChannel.registerObserver(dataChannelManager)
                reliableBufferedAmountJob?.cancel()
                reliableBufferedAmountJob = coroutineScope.launch {
                    dataChannelManager::bufferedAmount.flow.collect { bufferedAmount ->
                        synchronized(reliableStateLock) {
                            reliableMessageBuffer.trim(bufferedAmount)
                        }
                    }
                }
            }
        }

        coroutineContext.ensureActive()
        val lossyInit = DataChannel.Init()
        lossyInit.ordered = false
        lossyInit.maxRetransmits = 0
        lossyDataChannel = publisher.withPeerConnection {
            createDataChannel(
                LOSSY_DATA_CHANNEL_LABEL,
                lossyInit,
            ).also { dataChannel ->
                lossyDataChannelManager = DataChannelManager(dataChannel, DataChannelObserver(dataChannel), rtcThreadToken)
                dataChannel.registerObserver(lossyDataChannelManager)
            }
        }

        coroutineContext.ensureActive()
        val dataTrackInit = DataChannel.Init()
        dataTrackInit.ordered = false
        dataTrackInit.maxRetransmits = 0
        publisher.withPeerConnection {
            createDataChannel(
                DATA_TRACK_DATA_CHANNEL_LABEL,
                dataTrackInit,
            ).also { dataChannel ->
                val dataChannelManager = DataChannelManager(
                    dataChannel,
                    DataChannelObserver(dataChannel),
                    rtcThreadToken,
                )
                dataChannel.registerObserver(dataChannelManager)
                dataTrackPublisherChannel.attach(dataChannelManager, coroutineScope)
            }
        }
    }

    private fun dataChannelManagerForKind(kind: LivekitModels.DataPacket.Kind): DataChannelManager? =
        when (kind) {
            LivekitModels.DataPacket.Kind.RELIABLE -> reliableDataChannelManager
            LivekitModels.DataPacket.Kind.LOSSY -> lossyDataChannelManager
            LivekitModels.DataPacket.Kind.UNRECOGNIZED -> throw IllegalArgumentException("Unknown data packet kind!")
        }

    private fun dataChannelForKind(kind: LivekitModels.DataPacket.Kind) =
        when (kind) {
            LivekitModels.DataPacket.Kind.RELIABLE -> reliableDataChannel
            LivekitModels.DataPacket.Kind.LOSSY -> lossyDataChannel
            LivekitModels.DataPacket.Kind.UNRECOGNIZED -> throw IllegalArgumentException("Unknown data packet kind!")
        }

    private fun getPublisherOfferConstraints(): MediaConstraints {
        return MediaConstraints().apply {
            with(mandatory) {
                transport?.publisherOfferConstraints?.let { addAll(it) }
                if (connectionState == ConnectionState.RECONNECTING || connectionState == ConnectionState.RESUMING) {
                    add(
                        MediaConstraints.KeyValuePair(
                            MediaConstraintKeys.ICE_RESTART,
                            MediaConstraintKeys.TRUE,
                        ),
                    )
                }
            }
        }
    }

    private fun makeRTCConfig(
        serverResponse: Either<JoinResponse, ReconnectResponse>?,
        connectOptions: ConnectOptions,
    ): RTCConfiguration {
        // Convert protobuf ice servers
        val serverIceServers = run {
            val servers = mutableListOf<PeerConnection.IceServer>()
            val responseServers = when (serverResponse) {
                is Either.Left -> serverResponse.value.iceServersList
                is Either.Right -> serverResponse.value.iceServersList
                null -> emptyList()
            }
            for (serverInfo in responseServers) {
                servers.add(serverInfo.toWebrtc())
            }

            if (servers.isEmpty() && serverResponse != null) {
                servers.addAll(SignalClient.DEFAULT_ICE_SERVERS)
            }
            servers
        }

        val rtcConfig = connectOptions.rtcConfig?.copy()?.apply {
            val mergedServers = iceServers.toMutableList()
            connectOptions.iceServers?.forEach { server ->
                if (!mergedServers.contains(server)) {
                    mergedServers.add(server)
                }
            }

            // Only use server-provided servers if user doesn't provide any.
            if (mergedServers.isEmpty()) {
                mergedServers.addAll(serverIceServers)
            }

            iceServers = mergedServers
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy =
                PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
            ?: RTCConfiguration(serverIceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy =
                    PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            }

        // WARP: SNAP (SCTP Negotiation Acceleration Protocol) puts this side's SCTP INIT parameters
        // into the SDP data m-section, letting a data channel skip SCTP's cookie exchange and saving
        // up to two round trips on setup. It's negotiated with the server and falls back to plain
        // SCTP when unsupported, so it's enabled unconditionally, even over a user-provided config.
        rtcConfig.enableSctpSnap = true

        val clientConfig = when (serverResponse) {
            is Either.Left -> {
                if (serverResponse.value.hasClientConfiguration()) {
                    serverResponse.value.clientConfiguration
                } else {
                    null
                }
            }

            is Either.Right -> {
                if (serverResponse.value.hasClientConfiguration()) {
                    serverResponse.value.clientConfiguration
                } else {
                    null
                }
            }

            null -> null
        }
        if (clientConfig != null) {
            if (clientConfig.forceRelay == LivekitModels.ClientConfigSetting.ENABLED) {
                rtcConfig.iceTransportsType = PeerConnection.IceTransportsType.RELAY
            }
        }

        return rtcConfig
    }

    internal interface Listener {
        fun onEngineConnected()
        fun onEngineReconnected()
        fun onEngineReconnecting()
        fun onEngineResuming() {}
        fun onEngineResumed() {}
        fun onEngineDisconnected(reason: DisconnectReason)
        fun onFailToConnect(error: Throwable)
        fun onJoinResponse(response: JoinResponse)
        fun reattachRemoteDataTracks() {}
        fun onAddTrack(receiver: RtpReceiver, track: MediaStreamTrack, streams: Array<out MediaStream>)
        fun onUpdateParticipants(updates: List<LivekitModels.ParticipantInfo>)
        fun onActiveSpeakersUpdate(speakers: List<LivekitModels.SpeakerInfo>)
        fun onRemoteMuteChanged(trackSid: String, muted: Boolean)
        fun onRoomUpdate(update: LivekitModels.Room)
        fun onConnectionQuality(updates: List<LivekitRtc.ConnectionQualityInfo>)
        fun onSpeakersChanged(speakers: List<LivekitModels.SpeakerInfo>)
        fun onUserPacket(packet: LivekitModels.UserPacket, kind: LivekitModels.DataPacket.Kind, encryptionType: LivekitModels.Encryption.Type, participantIdentity: String)
        fun onStreamStateUpdate(streamStates: List<LivekitRtc.StreamStateInfo>)
        fun onSubscribedQualityUpdate(subscribedQualityUpdate: LivekitRtc.SubscribedQualityUpdate)
        fun onRequestSubscribedCodecRefresh() {}
        fun onSubscriptionPermissionUpdate(subscriptionPermissionUpdate: LivekitRtc.SubscriptionPermissionUpdate)
        fun onSubscriptionError(subscriptionResponse: LivekitRtc.SubscriptionResponse)
        suspend fun onSignalConnected(isResume: Boolean)
        fun onFullReconnecting()
        suspend fun onPostReconnect(isFullReconnect: Boolean)
        fun onLocalTrackUnpublished(trackUnpublished: LivekitRtc.TrackUnpublishedResponse)
        fun onTranscriptionReceived(transcription: LivekitModels.Transcription)
        fun onLocalTrackSubscribed(trackSubscribed: LivekitRtc.TrackSubscribed)
        fun onRpcPacketReceived(dp: LivekitModels.DataPacket)
        fun onDataStreamPacket(dp: LivekitModels.DataPacket, encryptionType: LivekitModels.Encryption.Type)
    }

    companion object {

        /**
         * @suppress
         */
        @VisibleForTesting
        const val RELIABLE_DATA_CHANNEL_LABEL = "_reliable"

        /**
         * @suppress
         */
        @VisibleForTesting
        const val LOSSY_DATA_CHANNEL_LABEL = "_lossy"

        /**
         * Dedicated data channel for LiveKit data-track packets.
         *
         * @suppress
         */
        @VisibleForTesting
        const val DATA_TRACK_DATA_CHANNEL_LABEL = "_data_track"

        internal const val TARGET_DATA_PACKET_SIZE = 15 * 1024 // 15 KB

        /** A report WebRTC never delivers (its connection closed meanwhile) is skipped after this long. */
        private const val STATS_TIMEOUT_MS = 5_000L

        /**
         * Corresponds to the max-message-size in SDP. Attempting to send packets
         * over this size will cause the data channel to close, so this must be enforced
         * within the SDK. Note that [DataChannel.send] will still report true
         * even if a huge packet is sent, so it's not a usable signal.
         *
         * TODO: get max-message-size from SDP or equivalent from libwebrtc.
         */
        internal const val MAX_DATA_PACKET_SIZE = 64 * 1024 - 1 // 64 KB
        private const val MAX_RECONNECT_RETRIES = 30
        private const val MAX_RECONNECT_TIMEOUT = 60 * 1000

        /**
         * Maximum time from the start of a reconnect episode during which resume
         * is attempted. After this window, all attempts use full reconnect.
         *
         * When media transport fails, the server typically removes the participant
         * after roughly 20 seconds, including ICE timeouts. We use 10 seconds to
         * account for differences in when the client and server detect the failure.
         *
         * A shorter window may unnecessarily rebuild a resumable session, while
         * a longer window may result in a rejected resume attempt.
         *
         * Note: Signaling-only failures do not trigger server-side participant
         * cleanup, so the participant may remain resumable beyond this window.
         */
        private const val RESUME_WINDOW_MS = 10 * 1000
        private const val MAX_ICE_CONNECT_TIMEOUT_MS = 20000

        private const val DATA_CHANNEL_LOW_THRESHOLD = 2 * 1024 * 1024 // 2 MB

        private val RELIABLE_RECEIVE_STATE_TTL_MS = 30.seconds
        private val RELIABLE_RETRY_AMOUNT = (DATA_CHANNEL_LOW_THRESHOLD * 1.25).toLong()

        internal val CONN_CONSTRAINTS = MediaConstraints().apply {
            with(optional) {
                add(MediaConstraints.KeyValuePair("DtlsSrtpKeyAgreement", "true"))
            }
        }
    }

    // ---------------------------------- SignalClient.Listener --------------------------------------//

    override fun onServerAnswer(sessionDescription: SessionDescription, offerId: Int, midToTrackId: Map<String, String>) {
        LKLog.v { "received server answer: ${sessionDescription.type}, ${runBlocking { transport?.publisher?.signalingState() }}" }
        coroutineScope.launch {
            when (val outcome = transport?.applyServerAnswer(sessionDescription, offerId, midToTrackId).nullSafe()) {
                is Either.Left -> {
                    listener?.onRequestSubscribedCodecRefresh()
                }

                is Either.Right -> {
                    LKLog.e(null, telemetryMessage = "Error setting the remote description for an answer") { "error setting remote description for answer: ${outcome.value} " }
                    if (transport?.publisher?.hasPendingInitialOffer() == true) {
                        // The offer sent with the join request could not be applied, so this
                        // peer connection cannot be negotiated. Rejoin with a new one.
                        fullReconnectOnNext = true
                        reconnect(TelemetryReconnectReason.TRANSPORT_FAILED)
                    }
                }
            }
        }
    }

    override fun onServerOffer(sessionDescription: SessionDescription, offerId: Int) {
        LKLog.v { "received server offer: ${sessionDescription.type}, ${runBlocking { transport?.publisher?.signalingState() }}" }
        coroutineScope.launch {
            val answer = transport?.answerServerOffer(sessionDescription, offerId).nullSafe()
            if (answer.isRight()) {
                LKLog.e(null, telemetryMessage = "Failed to process a server offer") { "Failed to process server offer, ${answer.value}" }
                return@launch
            }
            if (isClosed) {
                return@launch
            }
            client.sendAnswer(answer.value, offerId)
        }
    }

    private fun logReconnectFailure(e: Exception) {
        if (e is RoomException.ConnectException && e.fromWebSocketFailure) {
            LKLog.appLog(LoggingLevel.WARN, e) { "Error during reconnection." }
        } else {
            LKLog.w(e) { "Error during reconnection." }
        }
    }

    override fun onTrickle(candidate: IceCandidate, target: LivekitRtc.SignalTarget) {
        LKLog.v { "received ice candidate from peer: $candidate, $target" }
        if (transport?.addIceCandidate(candidate, target) != true) {
            val message = { "received candidate for $target when we don't have one. ignoring." }
            if (isClosed || !client.isCurrentAttempt()) {
                LKLog.appLog(LoggingLevel.WARN, message = message)
            } else {
                missingIceTransports.log(LoggingLevel.WARN, "Received an ICE candidate without a transport for $target", telemetryScope, message)
            }
        }
    }

    override fun onLocalTrackPublished(response: LivekitRtc.TrackPublishedResponse) {
        val cid = response.cid ?: run {
            LKLog.e { "local track published with null cid?" }
            return
        }

        val track = response.track
        if (track == null) {
            LKLog.d { "local track published with null track info?" }
        }

        LKLog.v { "local track published $cid" }
        val cont = synchronized(pendingTrackResolvers) {
            pendingTrackResolvers.remove(cid)
        }
        if (cont == null) {
            LKLog.d { "missing track resolver for: $cid" }
            return
        }
        cont.resume(response.track)
    }

    override fun onLocalTrackSubscribed(trackSubscribed: LivekitRtc.TrackSubscribed) {
        listener?.onLocalTrackSubscribed(trackSubscribed)
    }

    override fun onParticipantUpdate(updates: List<LivekitModels.ParticipantInfo>, encoded: ByteArray) {
        listener?.onUpdateParticipants(updates)
        val identity = localParticipantIdentity
        if (identity != null) {
            incomingDataTrackManager.handleSfuParticipantUpdate(encoded, identity)
        }
        listener?.reattachRemoteDataTracks()
    }

    override fun onSpeakersChanged(speakers: List<LivekitModels.SpeakerInfo>) {
        listener?.onSpeakersChanged(speakers)
    }

    override fun onClose(reason: String, code: Int) {
        LKLog.i { "received close event: $reason, code: $code" }
        endSignalSession()
        abortPendingPublishTracks()
        reconnect(TelemetryReconnectReason.SIGNAL_DISCONNECTED)
    }

    override fun onRemoteMuteChanged(trackSid: String, muted: Boolean) {
        listener?.onRemoteMuteChanged(trackSid, muted)
    }

    override fun onRoomUpdate(update: LivekitModels.Room) {
        listener?.onRoomUpdate(update)
    }

    override fun onConnectionQuality(updates: List<LivekitRtc.ConnectionQualityInfo>) {
        listener?.onConnectionQuality(updates)
    }

    override fun onLeave(leave: LeaveRequest) {
        LKLog.d { "leave request received: reason = ${leave.reason.name}" }

        endSignalSession()
        abortPendingPublishTracks()

        if (leave.hasRegions()) {
            regionUrlProvider?.setServerReportedRegions(RegionSettings.fromProto(leave.regions))
        }

        when {
            leave.action == LeaveRequest.Action.RESUME -> {
                // resume will be triggered on close.
                // TODO: trigger immediately.
                fullReconnectOnNext = false
            }

            leave.action == LeaveRequest.Action.RECONNECT ||
                // canReconnect is deprecated protocol version >= 13
                leave.canReconnect -> {
                // resume will be triggered on close.
                // TODO: trigger immediately.
                fullReconnectOnNext = true
            }

            else -> {
                close()
                // A replaced attempt's LEAVE still ends the session, as before, but its reason is not this session's.
                disconnectReasonForTelemetry = guarded {
                    val number = if (client.isCurrentAttempt()) leave.reasonValue else LivekitModels.DisconnectReason.UNKNOWN_REASON_VALUE
                    telemetryDisconnectReason(number)
                }
                val disconnectReason = leave.reason.convert()
                listener?.onEngineDisconnected(disconnectReason)
            }
        }
    }

    // Signal error
    override fun onError(error: Throwable) {
        if (connectionState == ConnectionState.CONNECTING) {
            listener?.onFailToConnect(error)
        }
    }

    override fun onStreamStateUpdate(streamStates: List<LivekitRtc.StreamStateInfo>) {
        listener?.onStreamStateUpdate(streamStates)
    }

    override fun onSubscribedQualityUpdate(subscribedQualityUpdate: LivekitRtc.SubscribedQualityUpdate) {
        listener?.onSubscribedQualityUpdate(subscribedQualityUpdate)
    }

    override fun onSubscriptionPermissionUpdate(subscriptionPermissionUpdate: LivekitRtc.SubscriptionPermissionUpdate) {
        listener?.onSubscriptionPermissionUpdate(subscriptionPermissionUpdate)
    }

    override fun onSubscriptionError(subscriptionResponse: LivekitRtc.SubscriptionResponse) {
        listener?.onSubscriptionError(subscriptionResponse)
    }

    override fun onRefreshToken(token: String) {
        sessionToken = token
        regionUrlProvider?.token = token
        updateTelemetryServer()
    }

    /** Telemetry uploads with the Room's latest token, at join and on every refresh, to the URL the app gave. */
    private fun updateTelemetryServer() {
        val url = regionUrlProvider?.serverUrl?.toString() ?: sessionUrl ?: return
        val token = sessionToken ?: return
        guarded { telemetryScope?.setServer(url, token) }
    }

    override fun onLocalTrackUnpublished(trackUnpublished: LivekitRtc.TrackUnpublishedResponse) {
        listener?.onLocalTrackUnpublished(trackUnpublished)
    }

    override fun onPublishDataTrackResponse(encoded: ByteArray) {
        outgoingDataTrackManager.handleSfuPublishResponse(encoded)
    }

    override fun onUnpublishDataTrackResponse(encoded: ByteArray) {
        outgoingDataTrackManager.handleSfuUnpublishResponse(encoded)
    }

    override fun onRequestResponse(encoded: ByteArray) {
        outgoingDataTrackManager.handleSfuRequestResponse(encoded)
    }

    override fun onDataTrackSubscriberHandles(encoded: ByteArray) {
        incomingDataTrackManager.handleSubscriberHandles(encoded)
    }

    override fun onMediaSectionsRequirement(requirement: LivekitRtc.MediaSectionsRequirement) {
        coroutineScope.launch {
            transport?.handleMediaSectionsRequirement(requirement)
            // The server asks for an offer this way, including when it needs no new section.
            negotiatePublisher()
        }
    }

    /**
     * Forwards an encoded [LivekitRtc.SignalRequest] produced by a UniFFI data track manager.
     */
    internal fun sendDataTrackSignalRequest(requestBytes: ByteArray) {
        // Data-track publish / subscribe signaling requires the publisher PC / `_data_track` DC.
        if (!hasPublished) {
            negotiatePublisher()
        }
        client.sendEncodedRequest(requestBytes)
    }

    /**
     * Queues serialized data-track packets on the dedicated `_data_track` data channel.
     */
    internal fun sendDataTrackPackets(packets: List<ByteArray>) {
        dataTrackPublisherChannel.sendPackets(packets)
    }

    // --------------------------------- DataChannel.Observer ------------------------------------//

    fun onBufferedAmountChange(dataChannel: DataChannel, previousAmount: Long) {
    }

    fun onStateChange(dataChannel: DataChannel) {
    }

    fun onMessage(dataChannel: DataChannel, buffer: DataChannel.Buffer?) {
        if (buffer == null) {
            return
        }
        if (dataChannel.label() == DATA_TRACK_DATA_CHANNEL_LABEL) {
            incomingDataTrackManager.handlePacketReceived(ByteString.copyFrom(buffer.data).toByteArray())
            return
        }
        var dp = try {
            LivekitModels.DataPacket.parseFrom(ByteString.copyFrom(buffer.data))
        } catch (e: InvalidProtocolBufferException) {
            LKLog.w(e) { "Failed to parse data packet, dropping." }
            return
        }

        if (dp.sequence > 0 && dp.participantSid.isNotEmpty()) {
            synchronized(reliableStateLock) {
                val lastSeq = reliableReceivedState[dp.participantSid]
                if (lastSeq != null && dp.sequence <= lastSeq) {
                    // ignore duplicate or out-of-order packets in reliable channel
                    return
                }
                this.reliableReceivedState[dp.participantSid] = dp.sequence
            }
        }

        // Always decrypt if able, to allow for backward compatibility.
        val dataPacketCryptor = dataPacketCryptorManager
        var encryptionType = LivekitModels.Encryption.Type.NONE
        if (dp.hasEncryptedPacket() && dataPacketCryptor != null) {
            val encryptedPacket = EncryptedPacket(
                dp.encryptedPacket.encryptedValue.toByteArray(),
                dp.encryptedPacket.iv.toByteArray(),
                dp.encryptedPacket.keyIndex,
            )
            encryptionType = dp.encryptedPacket.encryptionType

            val decryptedData = dataPacketCryptor.decrypt(Participant.Identity(dp.participantIdentity), encryptedPacket)
            if (decryptedData == null) {
                LKLog.i { "Failed to decrypt data packet." }
                return
            }
            val payload = try {
                LivekitModels.EncryptedPacketPayload.parseFrom(decryptedData)
            } catch (e: InvalidProtocolBufferException) {
                LKLog.w(e) { "Failed to parse decrypted data packet, dropping." }
                return
            }

            dp = with(dp.toBuilder()) {
                setFromEncryptedPayload(payload) {
                    nonValidPayloads.log(LoggingLevel.WARN, scope = telemetryScope) { "Attempting to set from non-valid payload" }
                }
                build()
            }
        }

        when (dp.valueCase) {
            LivekitModels.DataPacket.ValueCase.SPEAKER -> {
                listener?.onActiveSpeakersUpdate(dp.speaker.speakersList)
            }

            LivekitModels.DataPacket.ValueCase.USER -> {
                listener?.onUserPacket(dp.user, dp.kind, encryptionType, dp.participantIdentity)
            }

            LivekitModels.DataPacket.ValueCase.SIP_DTMF -> {
                // TODO
            }

            LivekitModels.DataPacket.ValueCase.TRANSCRIPTION -> {
                listener?.onTranscriptionReceived(dp.transcription)
            }

            LivekitModels.DataPacket.ValueCase.METRICS -> {
                // TODO
            }

            LivekitModels.DataPacket.ValueCase.CHAT_MESSAGE -> {
                // TODO
            }

            LivekitModels.DataPacket.ValueCase.RPC_REQUEST,
            LivekitModels.DataPacket.ValueCase.RPC_ACK,
            LivekitModels.DataPacket.ValueCase.RPC_RESPONSE,
            -> {
                listener?.onRpcPacketReceived(dp)
            }

            LivekitModels.DataPacket.ValueCase.STREAM_HEADER,
            LivekitModels.DataPacket.ValueCase.STREAM_CHUNK,
            LivekitModels.DataPacket.ValueCase.STREAM_TRAILER,
            -> {
                listener?.onDataStreamPacket(dp, encryptionType)
            }

            LivekitModels.DataPacket.ValueCase.ENCRYPTED_PACKET -> {
                // should be handled above.
            }

            LivekitModels.DataPacket.ValueCase.VALUE_NOT_SET,
            null,
            -> {
                LKLog.v { "invalid value for data packet" }
            }
        }
    }

    private inner class DataChannelObserver(val dataChannel: DataChannel) : DataChannel.Observer {
        override fun onBufferedAmountChange(p0: Long) {
            this@RTCEngine.onBufferedAmountChange(dataChannel, p0)
        }

        override fun onStateChange() {
            this@RTCEngine.onStateChange(dataChannel)
        }

        override fun onMessage(p0: DataChannel.Buffer) {
            this@RTCEngine.onMessage(dataChannel, p0)
        }
    }

    suspend fun sendSyncState(
        subscription: LivekitRtc.UpdateSubscription,
        publishedTracks: List<LivekitRtc.TrackPublishedResponse>,
    ) {
        val dataChannelInfos = LivekitModels.DataPacket.Kind.entries
            .filterNot { it == LivekitModels.DataPacket.Kind.UNRECOGNIZED }
            .mapNotNull { kind -> dataChannelForKind(kind) }
            .map { dataChannel ->
                LivekitRtc.DataChannelInfo.newBuilder()
                    .setId(dataChannel.id())
                    .setLabel(dataChannel.label())
                    .build()
            }

        val dataChannelReceiveStates = synchronized(reliableStateLock) {
            this.reliableReceivedState.map { (participantSid, sequence) ->
                with(LivekitRtc.DataChannelReceiveState.newBuilder()) {
                    publisherSid = participantSid
                    lastSeq = sequence
                    build()
                }
            }
        }

        val publishDataTracks = outgoingDataTrackManager.publishResponsesForSyncState().mapNotNull { bytes ->
            try {
                LivekitRtc.PublishDataTrackResponse.parseFrom(bytes)
            } catch (e: Exception) {
                e.rethrowIfCancellationSignal()
                LKLog.w(e) { "Failed to parse PublishDataTrackResponse for sync state" }
                null
            }
        }

        val syncStateDescription = transport?.syncStateDescriptions()

        val syncState = with(LivekitRtc.SyncState.newBuilder()) {
            if (syncStateDescription?.answer != null) {
                setAnswer(syncStateDescription.answer)
            }
            if (syncStateDescription?.offer != null) {
                setOffer(syncStateDescription.offer)
            }
            setSubscription(subscription)
            addAllPublishTracks(publishedTracks)
            addAllPublishDataTracks(publishDataTracks)
            addAllDataChannels(dataChannelInfos)
            addAllDatachannelReceiveStates(dataChannelReceiveStates)
            build()
        }

        client.sendSyncState(syncState)
    }

    /** Runs [action] on the RTC thread, suspending rather than blocking the caller. */
    internal suspend fun <T> onRTCThread(action: () -> T): T? = launchBlockingOnRTCThread(rtcThreadToken) { action() }

    /**
     * Each peer connection's whole report, publisher first, suspending rather than blocking.
     * [request] makes each getStats() call, or refuses it (false): then no further one is made.
     */
    internal suspend fun peerStats(request: (() -> Unit) -> Boolean): List<RTCStatsReport> {
        val reports = mutableListOf<RTCStatsReport>()
        // One peer connection in single peer connection mode: its subscriber is its publisher.
        val connections = transport?.let { listOf(it.publisher, it.subscriber).distinct() }.orEmpty()
        for (connection in connections) {
            val report = CompletableDeferred<RTCStatsReport>()
            val requested = connection.withPeerConnection { request { getStats { report.complete(it) } } } ?: continue
            if (!requested) break
            withTimeoutOrNull(STATS_TIMEOUT_MS) { report.await() }?.let(reports::add)
        }
        return reports
    }

    fun getPublisherRTCStats(callback: RTCStatsCollectorCallback) {
        runBlocking {
            transport?.publisher?.withPeerConnection { getStats(callback) }
                ?: callback.onStatsDelivered(RTCStatsReport(0, emptyMap()))
        }
    }

    fun getSubscriberRTCStats(callback: RTCStatsCollectorCallback) {
        runBlocking {
            transport?.subscriber?.withPeerConnection { getStats(callback) }
                ?: callback.onStatsDelivered(RTCStatsReport(0, emptyMap()))
        }
    }

    fun createStatsGetter(sender: RtpSender): RTCStatsGetter {
        val p = transport?.publisher
        return { statsCallback: RTCStatsCollectorCallback ->
            runBlocking {
                p?.withPeerConnection {
                    getStats(sender, statsCallback)
                } ?: statsCallback.onStatsDelivered(RTCStatsReport(0, emptyMap()))
            }
        }
    }

    /**
     * @return the track SID the server mapped to the media section that [receiver] receives on,
     * or null if the media section has no mapping.
     */
    internal fun getTrackSidForReceiver(receiver: RtpReceiver): String? {
        return transport?.trackIdForReceiver(receiver)
    }

    /**
     * Records that the receiver [receiverId] receives on the media section [mid].
     */
    internal fun setReceiverMid(receiverId: String, mid: String) {
        transport?.setReceiverMid(receiverId, mid)
    }

    fun createStatsGetter(receiver: RtpReceiver): RTCStatsGetter {
        val p = transport?.subscriber
        return { statsCallback: RTCStatsCollectorCallback ->
            runBlocking {
                p?.withPeerConnection {
                    getStats(receiver, statsCallback)
                } ?: statsCallback.onStatsDelivered(RTCStatsReport(0, emptyMap()))
            }
        }
    }

    internal fun registerTrackBitrateInfo(cid: String, trackBitrateInfo: TrackBitrateInfo) {
        transport?.publisher?.registerTrackBitrateInfo(cid, trackBitrateInfo)
    }

    internal fun removeTrack(rtcTrack: MediaStreamTrack) {
        runBlocking {
            transport?.publisher?.withPeerConnection {
                val senders = this.senders
                for (sender in senders) {
                    val t = sender.track() ?: continue
                    if (t.id() == rtcTrack.id()) {
                        this@withPeerConnection.removeTrack(sender)
                    }
                }
            }
        }
    }

    internal fun stopTransceivers(transceivers: List<RtpTransceiver>) {
        if (transceivers.isEmpty()) {
            return
        }
        runBlocking {
            transport?.publisher?.withPeerConnection {
                for (transceiver in transceivers) {
                    if (!transceiver.isStopped) {
                        transceiver.stopInternal()
                    }
                }
            }
        }
    }

    /**
     * Detaches a sender transceiver whose publish attempt produced no publication.
     *
     * A publish fails most often because the signal connection died, and that same failure
     * starts a reconnect which renegotiates this peer connection. Mutating its senders and
     * transceivers alongside that negotiation races it, so the rollback is skipped unless the
     * publisher is connected and idle. The sender retains its signal session state so an aborted
     * publish cannot mutate the same publisher after a soft reconnect.
     *
     * @param stopTransceiver releases the transceiver and its SDP m-section for reuse. Reserved
     * for video, matching the teardown an unpublish performs.
     * @return whether the sender was detached, so the track can drop its reference to it.
     */
    internal fun rollbackSenderTransceiver(
        senderTransceiver: SenderTransceiverHandle,
        stopTransceiver: Boolean,
    ): Boolean {
        val publisher = senderTransceiver.publisher
        return runBlocking {
            publisher.withPeerConnection {
                val sessionState = signalSessionState
                val publisherIsIdle = this@RTCEngine.transport?.publisher === publisher &&
                    connectionState == ConnectionState.CONNECTED &&
                    reconnectingJob?.isActive != true &&
                    senderTransceiver.signalSessionState === sessionState &&
                    !sessionState.ended
                if (!publisherIsIdle) {
                    return@withPeerConnection false
                }
                val transceiver = senderTransceiver.transceiver
                removeTrack(transceiver.sender)
                if (stopTransceiver && !transceiver.isStopped) {
                    transceiver.stopInternal()
                }
                true
            } ?: false
        }
    }

    @VisibleForTesting
    fun getPublisherPeerConnection() =
        transport!!.publisher.peerConnection

    @VisibleForTesting
    fun getSubscriberPeerConnection() =
        transport!!.subscriber.peerConnection
}

/**
 * Identity of one signal session, replaced at every session boundary.
 *
 * [ended] distinguishes a session that is finishing from one that is serving, for work that
 * starts after the boundary and would otherwise match the current identity.
 */
internal class SignalSessionState(
    val ended: Boolean,
)

internal class SenderTransceiverHandle(
    internal val publisher: PeerConnectionTransport,
    internal val transceiver: RtpTransceiver,
    internal val signalSessionState: SignalSessionState,
)

/**
 * @suppress
 */
enum class ReconnectType {
    DEFAULT,
    FORCE_SOFT_RECONNECT,
    FORCE_FULL_RECONNECT,
}

/**
 * @suppress
 */
fun LivekitRtc.ICEServer.toWebrtc(): PeerConnection.IceServer = PeerConnection.IceServer.builder(urlsList)
    .setUsername(username ?: "")
    .setPassword(credential ?: "")
    .setTlsAlpnProtocols(emptyList())
    .setTlsEllipticCurves(emptyList())
    .createIceServer()

typealias PeerConnectionStateListener = (PeerConnectionState) -> Unit

internal fun LivekitModels.DataPacket.asEncryptedPacketPayload(): LivekitModels.EncryptedPacketPayload? {
    return when (valueCase) {
        LivekitModels.DataPacket.ValueCase.USER -> {
            LivekitModels.EncryptedPacketPayload.newBuilder()
                .setUser(this.user)
                .build()
        }

        LivekitModels.DataPacket.ValueCase.RPC_REQUEST -> {
            LivekitModels.EncryptedPacketPayload.newBuilder()
                .setRpcRequest(this.rpcRequest)
                .build()
        }

        LivekitModels.DataPacket.ValueCase.RPC_ACK -> {
            LivekitModels.EncryptedPacketPayload.newBuilder()
                .setRpcAck(this.rpcAck)
                .build()
        }

        LivekitModels.DataPacket.ValueCase.RPC_RESPONSE -> {
            LivekitModels.EncryptedPacketPayload.newBuilder()
                .setRpcResponse(this.rpcResponse)
                .build()
        }

        LivekitModels.DataPacket.ValueCase.STREAM_HEADER -> {
            LivekitModels.EncryptedPacketPayload.newBuilder()
                .setStreamHeader(this.streamHeader)
                .build()
        }

        LivekitModels.DataPacket.ValueCase.STREAM_CHUNK -> {
            LivekitModels.EncryptedPacketPayload.newBuilder()
                .setStreamChunk(this.streamChunk)
                .build()
        }

        LivekitModels.DataPacket.ValueCase.STREAM_TRAILER -> {
            LivekitModels.EncryptedPacketPayload.newBuilder()
                .setStreamTrailer(this.streamTrailer)
                .build()
        }

        LivekitModels.DataPacket.ValueCase.CHAT_MESSAGE -> {
            LivekitModels.EncryptedPacketPayload.newBuilder()
                .setChatMessage(this.chatMessage)
                .build()
        }

        LivekitModels.DataPacket.ValueCase.METRICS,
        LivekitModels.DataPacket.ValueCase.SIP_DTMF,
        LivekitModels.DataPacket.ValueCase.SPEAKER,
        LivekitModels.DataPacket.ValueCase.ENCRYPTED_PACKET,
        LivekitModels.DataPacket.ValueCase.TRANSCRIPTION,
        LivekitModels.DataPacket.ValueCase.VALUE_NOT_SET,
        -> {
            null
        }
    }
}

private inline fun LivekitModels.DataPacket.Builder.setFromEncryptedPayload(payload: LivekitModels.EncryptedPacketPayload, invalidPayload: () -> Unit) {
    when (payload.valueCase) {
        LivekitModels.EncryptedPacketPayload.ValueCase.USER -> {
            this.user = payload.user
        }

        LivekitModels.EncryptedPacketPayload.ValueCase.CHAT_MESSAGE -> {
            this.chatMessage = payload.chatMessage
        }

        LivekitModels.EncryptedPacketPayload.ValueCase.RPC_REQUEST -> {
            this.rpcRequest = payload.rpcRequest
        }

        LivekitModels.EncryptedPacketPayload.ValueCase.RPC_ACK -> {
            this.rpcAck = payload.rpcAck
        }

        LivekitModels.EncryptedPacketPayload.ValueCase.RPC_RESPONSE -> {
            this.rpcResponse = payload.rpcResponse
        }

        LivekitModels.EncryptedPacketPayload.ValueCase.STREAM_HEADER -> {
            this.streamHeader = payload.streamHeader
        }

        LivekitModels.EncryptedPacketPayload.ValueCase.STREAM_CHUNK -> {
            this.streamChunk = payload.streamChunk
        }

        LivekitModels.EncryptedPacketPayload.ValueCase.STREAM_TRAILER -> {
            this.streamTrailer = payload.streamTrailer
        }

        LivekitModels.EncryptedPacketPayload.ValueCase.VALUE_NOT_SET -> {
            // decryption likely failed
            invalidPayload()
        }
    }
}

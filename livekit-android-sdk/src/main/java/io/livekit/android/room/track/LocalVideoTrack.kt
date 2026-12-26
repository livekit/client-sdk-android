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

package io.livekit.android.room.track

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import io.livekit.android.annotations.Beta
import io.livekit.android.memory.CloseableManager
import io.livekit.android.memory.SurfaceTextureHelperCloser
import io.livekit.android.room.DefaultsManager
import io.livekit.android.room.framemetadata.FrameMetadataStampState
import io.livekit.android.room.framemetadata.FrameMetadataStampingProcessor
import io.livekit.android.room.track.video.CameraCapturerUtils
import io.livekit.android.room.track.video.CameraCapturerUtils.CameraDeviceInfo
import io.livekit.android.room.track.video.CameraCapturerUtils.createCameraEnumerator
import io.livekit.android.room.track.video.CameraCapturerUtils.findCamera
import io.livekit.android.room.track.video.CameraCapturerWithSize
import io.livekit.android.room.track.video.CaptureDispatchObserver
import io.livekit.android.room.track.video.ScaleCropVideoProcessor
import io.livekit.android.room.track.video.VideoCapturerWithSize
import io.livekit.android.room.util.EncodingUtils
import io.livekit.android.util.FlowObservable
import io.livekit.android.util.LKLog
import io.livekit.android.util.flowDelegate
import io.livekit.android.webrtc.peerconnection.RTCThreadToken
import io.livekit.android.webrtc.peerconnection.executeBlockingOnRTCThread
import livekit.LivekitRtc
import livekit.LivekitRtc.SubscribedCodec
import livekit.org.webrtc.CameraVideoCapturer
import livekit.org.webrtc.CameraVideoCapturer.CameraEventsHandler
import livekit.org.webrtc.EglBase
import livekit.org.webrtc.FrameMetadataTransformer
import livekit.org.webrtc.MediaStreamTrack
import livekit.org.webrtc.PeerConnectionFactory
import livekit.org.webrtc.RtpParameters
import livekit.org.webrtc.RtpSender
import livekit.org.webrtc.RtpTransceiver
import livekit.org.webrtc.SurfaceTextureHelper
import livekit.org.webrtc.VideoCapturer
import livekit.org.webrtc.VideoProcessor
import livekit.org.webrtc.VideoSink
import livekit.org.webrtc.VideoSource
import java.util.UUID
import livekit.LivekitModels.VideoQuality as ProtoVideoQuality

/**
 * A representation of a local video track (generally input coming from camera or screen).
 *
 * [startCapture] should be called before use.
 */
open class LocalVideoTrack
@AssistedInject
constructor(
    @Assisted capturer: VideoCapturer,
    @Assisted private var source: VideoSource,
    @Assisted name: String,
    @Assisted options: LocalVideoTrackOptions,
    @Assisted rtcTrack: livekit.org.webrtc.VideoTrack,
    private val peerConnectionFactory: PeerConnectionFactory,
    private val context: Context,
    private val eglBase: EglBase,
    private val defaultsManager: DefaultsManager,
    private val trackFactory: Factory,
    /**
     * If this is assigned, you must ensure that this observer is associated with the [capturer],
     * as this will be used to receive frames in [addRenderer].
     **/
    @Assisted private var dispatchObserver: CaptureDispatchObserver? = null,
    rtcThreadToken: RTCThreadToken,
) : VideoTrack(name, rtcTrack, rtcThreadToken) {

    var capturer = capturer
        private set

    override var rtcTrack: livekit.org.webrtc.VideoTrack = rtcTrack
        internal set

    internal var codec: String? = null
    private var subscribedCodecs: List<SubscribedCodec>? = null
    private val simulcastCodecs = mutableMapOf<VideoCodec, SimulcastTrackInfo>()

    @FlowObservable
    @get:FlowObservable
    var options: LocalVideoTrackOptions by flowDelegate(options)

    val dimensions: Dimensions
        get() {
            (capturer as? VideoCapturerWithSize)?.let { capturerWithSize ->
                val size = capturerWithSize.findCaptureFormat(
                    options.captureParams.width,
                    options.captureParams.height,
                )
                return Dimensions(size.width, size.height)
            }
            return Dimensions(options.captureParams.width, options.captureParams.height)
        }

    internal var transceiver: RtpTransceiver? = null
    internal val sender: RtpSender?
        get() = transceiver?.sender

    /**
     * The transceivers created for additional backup codecs (e.g. when using SVC with a backup codec).
     */
    internal val simulcastTransceivers: List<RtpTransceiver>
        get() = simulcastCodecs.values.mapNotNull { it.transceiver }

    internal val closeableManager = CloseableManager()

    /**
     * This track's frame metadata settings. They belong to the track rather than its stamping
     * processor, so they carry over when [restartTrack] replaces the source and processor.
     */
    internal val frameMetadataStampState = FrameMetadataStampState()

    /**
     * The processor at the end of this track's chain that sets frame metadata on its frames.
     * Null if the track wasn't created by the SDK's track factories.
     */
    internal var frameMetadataStamper: FrameMetadataStampingProcessor? = null
        set(value) {
            value?.state = frameMetadataStampState
            field = value
        }

    private val frameMetadataLock = Any()

    /**
     * The send transformer linked to this track's source while it's published with frame metadata.
     * Backup codec senders reuse it. Use it only through [withFrameMetadataTransformer].
     */
    private var frameMetadataTransformer: FrameMetadataTransformer? = null

    /**
     * Supplies this track's frame metadata in place of, or on top of, the defaults turned on in
     * [VideoTrackPublishOptions.frameMetadata]. See [FrameMetadataProvider].
     *
     * It's only called while the track is published with frame metadata on.
     */
    @Beta
    var frameMetadataProvider: FrameMetadataProvider?
        get() = frameMetadataStampState.provider
        set(value) {
            frameMetadataStampState.provider = value
        }

    /**
     * Runs [action] with this track's send transformer, or null if it has none.
     *
     * It holds the lock that [detachFrameMetadataTransformer] takes, and the transformer is only
     * disposed after it's detached, so it can't be disposed while [action] uses it. So [action]
     * must not wait on the RTC thread, take the frame metadata manager's lock, or call app code.
     */
    internal fun <T> withFrameMetadataTransformer(action: (FrameMetadataTransformer?) -> T): T =
        synchronized(frameMetadataLock) { action(frameMetadataTransformer) }

    internal fun attachFrameMetadataTransformer(transformer: FrameMetadataTransformer) {
        synchronized(frameMetadataLock) {
            frameMetadataTransformer = transformer
            source.addFrameMetadataTransformer(transformer)
        }
    }

    internal fun detachFrameMetadataTransformer() {
        synchronized(frameMetadataLock) {
            val transformer = frameMetadataTransformer ?: return
            frameMetadataTransformer = null
            source.removeFrameMetadataTransformer(transformer)
        }
    }

    /**
     * Starts the [capturer] with the capture params contained in [options].
     */
    open fun startCapture() {
        capturer.startCapture(
            options.captureParams.width,
            options.captureParams.height,
            options.captureParams.maxFps,
        )
    }

    /**
     * Stops the [capturer].
     */
    open fun stopCapture() {
        capturer.stopCapture()
    }

    override fun stop() {
        capturer.stopCapture()
        super.stop()
    }

    override fun dispose() {
        super.dispose()
        capturer.dispose()
        source.dispose()
        closeableManager.close()
    }

    private val renderers: List<VideoSink>
        get() = dispatchObserver?.registeredSinks() ?: sinks.toList()

    override fun addRenderer(renderer: VideoSink) {
        if (dispatchObserver != null) {
            dispatchObserver?.registerSink(renderer)
        } else {
            super.addRenderer(renderer)
        }
    }

    override fun removeRenderer(renderer: VideoSink) {
        if (dispatchObserver != null) {
            dispatchObserver?.unregisterSink(renderer)
        } else {
            super.removeRenderer(renderer)
        }
    }

    /**
     * If this is a camera track, switches to the new camera determined by [deviceId]
     */
    @Deprecated("Use LocalVideoTrack.switchCamera instead.", ReplaceWith("switchCamera(deviceId = deviceId)"))
    fun setDeviceId(deviceId: String) {
        restartTrack(options.copy(deviceId = deviceId))
    }

    /**
     * Switch to a different camera. Only works if this track is backed by a camera capturer.
     *
     * If neither deviceId or position is provided, or the specified camera cannot be found,
     * this will switch to the next camera, if one is available.
     */
    fun switchCamera(deviceId: String? = null, position: CameraPosition? = null) {
        val cameraCapturer = capturer as? CameraVideoCapturer ?: run {
            LKLog.w { "Attempting to switch camera on a non-camera video track!" }
            return
        }

        var targetDevice: CameraDeviceInfo? = null
        val enumerator = createCameraEnumerator(context)
        if (deviceId != null || position != null) {
            targetDevice = enumerator.findCamera(deviceId, position, fallback = false)
        }

        if (targetDevice == null) {
            val deviceNames = enumerator.deviceNames
            if (deviceNames.size < 2) {
                LKLog.w { "No available cameras to switch to!" }
                return
            }
            val currentIndex = deviceNames.indexOf(options.deviceId)
            val targetDeviceId = deviceNames[(currentIndex + 1) % deviceNames.size]
            targetDevice = enumerator.findCamera(targetDeviceId, fallback = false)
        }

        val targetDeviceId = targetDevice?.deviceId
        fun updateCameraOptions() {
            val newOptions = options.copy(
                deviceId = targetDeviceId,
                position = targetDevice?.position,
            )
            options = newOptions
        }

        val cameraSwitchHandler = object : CameraVideoCapturer.CameraSwitchHandler {
            override fun onCameraSwitchDone(isFrontFacing: Boolean) {
                // For cameras we control, wait until the first frame to ensure everything is okay.
                if (cameraCapturer is CameraCapturerWithSize) {
                    cameraCapturer.cameraEventsDispatchHandler
                        .registerHandler(
                            object : CameraEventsHandler {
                                override fun onFirstFrameAvailable() {
                                    updateCameraOptions()
                                    cameraCapturer.cameraEventsDispatchHandler.unregisterHandler(this)
                                }

                                override fun onCameraError(p0: String?) {
                                    cameraCapturer.cameraEventsDispatchHandler.unregisterHandler(this)
                                }

                                override fun onCameraDisconnected() {
                                    cameraCapturer.cameraEventsDispatchHandler.unregisterHandler(this)
                                }

                                override fun onCameraFreezed(p0: String?) {
                                }

                                override fun onCameraOpening(p0: String?) {
                                }

                                override fun onCameraClosed() {
                                    cameraCapturer.cameraEventsDispatchHandler.unregisterHandler(this)
                                }
                            },
                        )
                } else {
                    updateCameraOptions()
                }
            }

            override fun onCameraSwitchError(errorDescription: String?) {
                LKLog.w { "switching camera failed: $errorDescription" }
            }
        }
        if (targetDevice == null) {
            LKLog.w { "No target camera found!" }
            return
        } else {
            cameraCapturer.switchCamera(cameraSwitchHandler, targetDeviceId)
        }
    }

    /**
     * Restart a track with new options.
     */
    fun restartTrack(
        options: LocalVideoTrackOptions = defaultsManager.videoTrackCaptureDefaults.copy(),
        videoProcessor: VideoProcessor? = null
    ) {
        if (isDisposed) {
            LKLog.e { "Attempting to restart track that was already disposed, aborting." }
            return
        }

        val oldCapturer = capturer
        val oldSource = source
        val oldRtcTrack = rtcTrack

        oldCapturer.stopCapture()
        oldCapturer.dispose()
        withFrameMetadataTransformer { transformer -> transformer?.let { oldSource.removeFrameMetadataTransformer(it) } }
        oldSource.dispose()

        oldRtcTrack.setEnabled(false)

        // We always own our copy of rtcTrack, so we need to dispose it.
        // Note: For the first rtcTrack we pass to the PeerConnection, PeerConnection actually
        // passes it down to the native, and then ends up holding onto a separate copy at the
        // Java layer. This means our initial rtcTrack isn't owned by PeerConnection, and is
        // our responsibility to dispose.
        oldRtcTrack.dispose()

        // Close resources associated to the old track. new track resources is registered in createTrack.
        val oldCloseable = closeableManager.unregisterResource(oldRtcTrack)
        oldCloseable?.close()

        val newTrack = createCameraTrack(
            peerConnectionFactory,
            context,
            name,
            options,
            eglBase,
            trackFactory,
            videoProcessor
        )

        val attachedRenderers = renderers
        attachedRenderers.forEach { removeRenderer(it) }

        capturer = newTrack.capturer
        rtcTrack = newTrack.rtcTrack
        dispatchObserver = newTrack.dispatchObserver

        attachedRenderers.forEach { addRenderer(it) }

        this.options = options
        // Keeps this track's frame metadata settings and frame ID counter on the new processor.
        frameMetadataStamper = newTrack.frameMetadataStamper
        // The source changes under the same lock as the link, so a detach running now unlinks the
        // transformer from whichever source has it, and can't dispose it while it's being linked.
        synchronized(frameMetadataLock) {
            source = newTrack.source
            frameMetadataTransformer?.let { source.addFrameMetadataTransformer(it) }
        }
        startCapture()
        sender?.setTrack(newTrack.rtcTrack, false)
        // Backup codec senders send the same track, so they move to the new one too.
        for (simulcastTrackInfo in simulcastCodecs.values) {
            simulcastTrackInfo.rtcTrack = newTrack.rtcTrack
            (simulcastTrackInfo.transceiver?.sender ?: simulcastTrackInfo.sender)?.setTrack(newTrack.rtcTrack, false)
        }
    }

    internal fun setPublishingLayers(
        qualities: List<LivekitRtc.SubscribedQuality>,
    ) {
        val sender = transceiver?.sender ?: return

        setPublishingLayersForSender(sender, qualities)
    }

    /**
     * Applies [protection] to every sender of this track, the backup codec's included.
     */
    internal fun setFecProtection(protection: FecProtection) {
        if (isDisposed) {
            return
        }
        val rtpProtection = protection.toRtpFecProtection()
        executeBlockingOnRTCThread(rtcThreadToken) {
            val senders = listOfNotNull(sender) +
                simulcastCodecs.values.mapNotNull { it.transceiver?.sender ?: it.sender }
            for (sender in senders) {
                try {
                    val parameters = sender.parameters ?: continue
                    parameters.fecProtection = rtpProtection
                    sender.parameters = parameters
                } catch (e: Exception) {
                    LKLog.w(e) { "Exception caught while setting FEC protection." }
                }
            }
        }
    }

    private fun setPublishingLayersForSender(
        sender: RtpSender,
        qualities: List<LivekitRtc.SubscribedQuality>,
    ) {
        if (isDisposed) {
            LKLog.i { "attempted to set publishing layer for disposed video track." }
            return
        }
        // Both the dynacast path and the publisher-answer refresh reach this from separate
        // coroutine scopes on the same multi-threaded dispatcher, so the read-modify-write of
        // sender.parameters is serialized here rather than at either call site.
        executeBlockingOnRTCThread(rtcThreadToken) {
            try {
                val parameters = sender.parameters ?: return@executeBlockingOnRTCThread
                val encodings = parameters.encodings ?: return@executeBlockingOnRTCThread
                var hasChanged = false

                if (encodings.firstOrNull()?.scalabilityMode != null) {
                    val encoding = encodings.first()
                    var maxQuality = ProtoVideoQuality.OFF
                    for (quality in qualities) {
                        if (quality.enabled && (maxQuality == ProtoVideoQuality.OFF || quality.quality.number > maxQuality.number)) {
                            maxQuality = quality.quality
                        }
                    }

                    if (maxQuality == ProtoVideoQuality.OFF) {
                        if (encoding.active) {
                            LKLog.v { "setting svc track to disabled" }
                            encoding.active = false
                            hasChanged = true
                        }
                    } else if (!encoding.active) {
                        LKLog.v { "setting svc track to enabled" }
                        encoding.active = true
                        hasChanged = true
                    }
                } else {
                    // simulcast dynacast encodings
                    for (quality in qualities) {
                        val rid = EncodingUtils.ridForVideoQuality(quality.quality) ?: continue
                        val encoding = encodings.firstOrNull { it.rid == rid }
                            // use low quality layer settings for non-simulcasted streams
                            ?: encodings.takeIf { it.size == 1 && quality.quality == ProtoVideoQuality.LOW }?.first()
                            ?: continue
                        if (encoding.active != quality.enabled) {
                            hasChanged = true
                            encoding.active = quality.enabled
                            LKLog.v { "setting layer ${quality.quality} to ${quality.enabled}" }
                        }
                    }
                }

                if (hasChanged) {
                    // This refreshes the native code with the new information
                    sender.parameters = parameters
                }
            } catch (e: Exception) {
                LKLog.w(e) { "Exception caught while setting publishing layers." }
            }
        }
    }

    internal fun setPublishingCodecs(codecs: List<SubscribedCodec>): List<VideoCodec> {
        LKLog.v { "setting publishing codecs: $codecs" }

        // only enable simulcast codec for preferred codec set
        if (this.codec == null && codecs.isNotEmpty()) {
            setPublishingLayers(codecs.first().qualitiesList)
            return emptyList()
        }

        this.subscribedCodecs = codecs

        val newCodecs = mutableListOf<VideoCodec>()

        for (codec in codecs) {
            if (this.codec == codec.codec) {
                setPublishingLayers(codec.qualitiesList)
            } else {
                val videoCodec = try {
                    VideoCodec.fromCodecName(codec.codec)
                } catch (e: Exception) {
                    LKLog.w { "unknown publishing codec ${codec.codec}!" }
                    continue
                }

                LKLog.d { "try setPublishingCodec for ${codec.codec}" }
                val simulcastInfo = this.simulcastCodecs[videoCodec]
                if (simulcastInfo?.sender == null) {
                    for (q in codec.qualitiesList) {
                        if (q.enabled) {
                            newCodecs.add(videoCodec)
                            break
                        }
                    }
                } else {
                    LKLog.d { "try setPublishingLayersForSender ${codec.codec}" }
                    setPublishingLayersForSender(
                        simulcastInfo.sender!!,
                        codec.qualitiesList,
                    )
                }
            }
        }
        return newCodecs
    }

    /**
     * Re-applies the most recently received subscribed codecs.
     *
     * Applying a publisher answer re-enables simulcast layers that dynacast had paused. Servers
     * before v1.13.8 only send a subscribed codec update when the set changes, and newer ones
     * restate it a few seconds after the answer (livekit/livekit#4907), so the pause is restated
     * here right away instead.
     */
    internal fun refreshSubscribedCodecs() {
        val codecs = subscribedCodecs ?: return
        setPublishingCodecs(codecs)
    }

    internal fun addSimulcastTrack(codec: VideoCodec, encodings: List<RtpParameters.Encoding>): SimulcastTrackInfo? {
        if (this.simulcastCodecs.containsKey(codec)) {
            LKLog.w { "$codec already added, skipping." }
            return null
        }
        val simulcastTrackInfo = SimulcastTrackInfo(
            codec = codec.codecName,
            rtcTrack = rtcTrack,
            encodings = encodings,
        )
        simulcastCodecs[codec] = simulcastTrackInfo
        return simulcastTrackInfo
    }

    /**
     * Clears the backup codec state so it is re-established from scratch on the next publish,
     * rather than reusing senders whose transceivers were stopped on unpublish.
     */
    internal fun clearSimulcastCodecs() {
        subscribedCodecs = null
        simulcastCodecs.clear()
    }

    @AssistedFactory
    interface Factory {
        fun create(
            capturer: VideoCapturer,
            source: VideoSource,
            name: String,
            options: LocalVideoTrackOptions,
            rtcTrack: livekit.org.webrtc.VideoTrack,
            dispatchObserver: CaptureDispatchObserver?,
        ): LocalVideoTrack
    }

    companion object {

        internal fun createCameraTrack(
            peerConnectionFactory: PeerConnectionFactory,
            context: Context,
            name: String,
            options: LocalVideoTrackOptions,
            rootEglBase: EglBase,
            trackFactory: Factory,
            videoProcessor: VideoProcessor? = null,
        ): LocalVideoTrack {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                throw SecurityException("Camera permissions are required to create a camera video track.")
            }

            val (capturer, newOptions) = CameraCapturerUtils.createCameraCapturer(context, options) ?: TODO()

            return createTrack(
                peerConnectionFactory = peerConnectionFactory,
                context = context,
                name = name,
                capturer = capturer,
                options = newOptions,
                rootEglBase = rootEglBase,
                trackFactory = trackFactory,
                videoProcessor = videoProcessor,
            )
        }

        internal fun createTrack(
            peerConnectionFactory: PeerConnectionFactory,
            context: Context,
            name: String,
            capturer: VideoCapturer,
            options: LocalVideoTrackOptions = LocalVideoTrackOptions(),
            rootEglBase: EglBase,
            trackFactory: Factory,
            videoProcessor: VideoProcessor? = null,
        ): LocalVideoTrack {
            val source = peerConnectionFactory.createVideoSource(options.isScreencast)

            val finalVideoProcessor = if (options.captureParams.adaptOutputToDimensions) {
                ScaleCropVideoProcessor(
                    targetWidth = options.captureParams.width,
                    targetHeight = options.captureParams.height,
                ).apply {
                    childVideoProcessor = videoProcessor
                }
            } else {
                videoProcessor
            }
            // Installed now and armed at publish, so publishing doesn't have to swap processors.
            val stampingProcessor = FrameMetadataStampingProcessor(finalVideoProcessor)
            source.setVideoProcessor(stampingProcessor)

            val surfaceTextureHelper = SurfaceTextureHelper.create("VideoCaptureThread", rootEglBase.eglBaseContext)

            // Dispatch raw frames to local renderer only if not using a user-provided VideoProcessor.
            val dispatchObserver = if (videoProcessor == null) {
                CaptureDispatchObserver().apply {
                    registerObserver(source.capturerObserver)
                }
            } else {
                null
            }

            capturer.initialize(
                surfaceTextureHelper,
                context,
                dispatchObserver ?: source.capturerObserver,
            )
            val rtcTrack = peerConnectionFactory.createVideoTrack(UUID.randomUUID().toString(), source)

            val track = trackFactory.create(
                capturer = capturer,
                source = source,
                options = options,
                name = name,
                rtcTrack = rtcTrack,
                dispatchObserver = dispatchObserver,
            )
            track.frameMetadataStamper = stampingProcessor

            track.closeableManager.registerResource(
                rtcTrack,
                SurfaceTextureHelperCloser(surfaceTextureHelper),
            )
            return track
        }
    }
}

internal data class SimulcastTrackInfo(
    var codec: String,
    var rtcTrack: MediaStreamTrack,
    var sender: RtpSender? = null,
    var transceiver: RtpTransceiver? = null,
    var encodings: List<RtpParameters.Encoding>? = null,
)

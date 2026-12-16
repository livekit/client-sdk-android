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

package io.livekit.android.dagger

import android.content.Context
import android.javax.sdp.SdpFactory
import android.media.AudioAttributes
import android.media.MediaRecorder
import android.os.Build
import androidx.annotation.RestrictTo
import dagger.Module
import dagger.Provides
import dagger.Reusable
import io.livekit.android.LiveKit
import io.livekit.android.audio.AudioBufferCallbackDispatcher
import io.livekit.android.audio.AudioProcessingController
import io.livekit.android.audio.AudioProcessorOptions
import io.livekit.android.audio.AudioRecordPrewarmer
import io.livekit.android.audio.AudioRecordSamplesDispatcher
import io.livekit.android.audio.CommunicationWorkaround
import io.livekit.android.audio.JavaAudioRecordPrewarmer
import io.livekit.android.audio.NoAudioRecordPrewarmer
import io.livekit.android.e2ee.DataPacketCryptorManager
import io.livekit.android.e2ee.DataPacketCryptorManagerImpl
import io.livekit.android.memory.CloseableManager
import io.livekit.android.room.datatrack.LocalDataTrackManagerFactory
import io.livekit.android.room.datatrack.RemoteDataTrackManagerFactory
import io.livekit.android.room.framemetadata.DefaultFrameTransformerFactory
import io.livekit.android.room.framemetadata.FrameTransformerFactory
import io.livekit.android.telemetry.MicrophoneCapture
import io.livekit.android.telemetry.Telemetry
import io.livekit.android.telemetry.reportingTo
import io.livekit.android.util.LKLog
import io.livekit.android.util.LoggingLevel
import io.livekit.android.webrtc.CustomAudioProcessingFactory
import io.livekit.android.webrtc.CustomVideoDecoderFactory
import io.livekit.android.webrtc.CustomVideoEncoderFactory
import io.livekit.android.webrtc.PeerConnectionFactoryManager
import io.livekit.android.webrtc.peerconnection.RTCThreadToken
import io.livekit.android.webrtc.peerconnection.RTCThreadTokenImpl
import io.livekit.android.webrtc.peerconnection.executeBlockingOnRTCThread
import io.livekit.android.webrtc.peerconnection.executeOnRTCThread
import io.livekit.ffi.LocalDataTrackManager
import io.livekit.ffi.RemoteDataTrackManager
import livekit.org.webrtc.AudioProcessingFactory
import livekit.org.webrtc.EglBase
import livekit.org.webrtc.Logging
import livekit.org.webrtc.MediaStreamTrack
import livekit.org.webrtc.PeerConnectionFactory
import livekit.org.webrtc.RtpCapabilities
import livekit.org.webrtc.SoftwareVideoDecoderFactory
import livekit.org.webrtc.SoftwareVideoEncoderFactory
import livekit.org.webrtc.VideoDecoderFactory
import livekit.org.webrtc.VideoEncoderFactory
import livekit.org.webrtc.audio.AudioDeviceModule
import livekit.org.webrtc.audio.JavaAudioDeviceModule
import javax.inject.Named
import javax.inject.Singleton

/**
 * @suppress
 */
typealias CapabilitiesGetter = @JvmSuppressWildcards (MediaStreamTrack.MediaType) -> RtpCapabilities

/**
 * @suppress
 */
@Module
internal object RTCModule {

    /**
     * To only be written to on the WebRTC thread.
     */
    private var hasInitializedWebrtc = false

    /**
     * libwebrtc field trials that LiveKit enables by default.
     *
     * `WebRTC-IceHandshakeDtls` carries the DTLS handshake inside the ICE STUN binding exchange
     * (draft-uberti-tsvwg-warp), so DTLS and ICE negotiate in parallel rather than one after the
     * other. Together with `RTCConfiguration.enableSctpSnap` this is the client half of WARP; it
     * is negotiated with the server and falls back to plain DTLS when the server doesn't support
     * it.
     */
    private const val DEFAULT_FIELD_TRIALS = "WebRTC-IceHandshakeDtls/Enabled/"
    private const val FLEXFEC_FIELD_TRIALS = "WebRTC-FlexFEC-03-Advertised/Enabled/WebRTC-FlexFEC-03/Enabled/"

    private val fieldTrials: String
        get() = if (LiveKit.enableFlexFec) DEFAULT_FIELD_TRIALS + FLEXFEC_FIELD_TRIALS else DEFAULT_FIELD_TRIALS

    /**
     * Certain classes require libwebrtc to be initialized prior to use.
     *
     * If your provision depends on libwebrtc initialization, just add it
     * as a dependency in your method signature.
     *
     * Example:
     *
     * ```
     * @Provides
     * fun someFactory(
     *     @Suppress("UNUSED_PARAMETER")
     *     @Named(InjectionNames.LIB_WEBRTC_INITIALIZATION)
     *     webrtcInitialization: LibWebrtcInitialization
     * ): SomeFactory {
     *     ...
     * }
     * ```
     */
    @Provides
    @Singleton
    @Named(InjectionNames.LIB_WEBRTC_INITIALIZATION)
    fun libWebrtcInitialization(appContext: Context): LibWebrtcInitialization {
        if (!hasInitializedWebrtc) {
            executeBlockingOnRTCThread(LibWebrtcInitializationThreadToken) {
                if (!hasInitializedWebrtc) {
                    PeerConnectionFactory.initialize(
                        PeerConnectionFactory.InitializationOptions
                            .builder(appContext)
                            .setNativeLibraryName("lkjingle_peerconnection_so")
                            .setFieldTrials(fieldTrials)
                            .setInjectableLogger({ s, severity, s2 -> onWebRtcLog(s, severity, s2) }, Logging.Severity.LS_VERBOSE)
                            .createInitializationOptions(),
                    )
                    // Only latch after initialize succeeds. If it throws (e.g. the native
                    // library fails to load), latching beforehand would permanently skip
                    // initialization for the process, and the next native call would crash
                    // with an uncatchable-by-catch(Exception) UnsatisfiedLinkError instead
                    // of a catchable failure at the call site.
                    hasInitializedWebrtc = true
                }
            }
        }
        return LibWebrtcInitialization
    }

    @Provides
    @Named(InjectionNames.LOCAL_AUDIO_RECORD_SAMPLES_DISPATCHER)
    @Singleton
    fun localAudioSamplesDispatcher(): AudioRecordSamplesDispatcher {
        return AudioRecordSamplesDispatcher()
    }

    @Provides
    @Named(InjectionNames.LOCAL_AUDIO_BUFFER_CALLBACK_DISPATCHER)
    @Singleton
    fun localAudioBufferCallbackDispatcher(): AudioBufferCallbackDispatcher {
        return AudioBufferCallbackDispatcher()
    }

    @Provides
    @Singleton
    @JvmSuppressWildcards
    fun audioModule(
        @Named(InjectionNames.OVERRIDE_AUDIO_DEVICE_MODULE)
        audioDeviceModuleOverride: AudioDeviceModule?,
        @Named(InjectionNames.OVERRIDE_JAVA_AUDIO_DEVICE_MODULE_CUSTOMIZER)
        moduleCustomizer: ((builder: JavaAudioDeviceModule.Builder) -> Unit)?,
        audioOutputAttributes: AudioAttributes,
        appContext: Context,
        microphoneCapture: MicrophoneCapture,
        closeableManager: CloseableManager,
        communicationWorkaround: CommunicationWorkaround,
        @Named(InjectionNames.LOCAL_AUDIO_RECORD_SAMPLES_DISPATCHER)
        audioRecordSamplesDispatcher: AudioRecordSamplesDispatcher,
        @Named(InjectionNames.LOCAL_AUDIO_BUFFER_CALLBACK_DISPATCHER)
        audioBufferCallbackDispatcher: AudioBufferCallbackDispatcher,
    ): AudioDeviceModule {
        if (audioDeviceModuleOverride != null) {
            return audioDeviceModuleOverride
        }

        val audioRecordErrorCallback = audioRecordErrors(microphoneCapture)
        val audioTrackErrorCallback = audioTrackErrors()

        val audioRecordStateCallback: JavaAudioDeviceModule.AudioRecordStateCallback = object :
            JavaAudioDeviceModule.AudioRecordStateCallback {
            override fun onWebRtcAudioRecordStart() {
                LKLog.v { "Audio recording starts" }
            }

            override fun onWebRtcAudioRecordStop() {
                LKLog.v { "Audio recording stops" }
                microphoneCapture.stopped()
            }
        }

        // Set audio track state callbacks.
        val audioTrackStateCallback: JavaAudioDeviceModule.AudioTrackStateCallback = object :
            JavaAudioDeviceModule.AudioTrackStateCallback {
            override fun onWebRtcAudioTrackStart() {
                LKLog.v { "Audio playout starts" }
                communicationWorkaround.onStartPlayout()
            }

            override fun onWebRtcAudioTrackStop() {
                LKLog.v { "Audio playout stops" }
                communicationWorkaround.onStopPlayout()
            }
        }

        val useHardwareAudioProcessing = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

        val builder = JavaAudioDeviceModule.builder(appContext)
            .setUseHardwareAcousticEchoCanceler(useHardwareAudioProcessing)
            .setUseHardwareNoiseSuppressor(useHardwareAudioProcessing)
            .setAudioRecordErrorCallback(audioRecordErrorCallback)
            .setAudioTrackErrorCallback(audioTrackErrorCallback)
            .setAudioRecordStateCallback(audioRecordStateCallback)
            .setAudioTrackStateCallback(audioTrackStateCallback)
            .setSamplesReadyCallback(audioRecordSamplesDispatcher)
            // VOICE_COMMUNICATION needs to be used for echo cancelling.
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioAttributes(audioOutputAttributes)
            .setAudioBufferCallback(audioBufferCallbackDispatcher)

        moduleCustomizer?.invoke(builder)
        return builder.createAudioDeviceModule()
            .apply { closeableManager.registerClosable { release() } }
    }

    @Provides
    fun audioPrewarmer(
        @Named(InjectionNames.OVERRIDE_DISABLE_AUDIO_PREWARM)
        disableAudioPrewarm: Boolean,
        audioDeviceModule: AudioDeviceModule,
        microphoneCapture: MicrophoneCapture,
    ): AudioRecordPrewarmer {
        return if (disableAudioPrewarm) {
            NoAudioRecordPrewarmer()
        } else if (audioDeviceModule is JavaAudioDeviceModule) {
            JavaAudioRecordPrewarmer(audioDeviceModule).reportingTo(microphoneCapture)
        } else {
            LKLog.w { "Custom audio device module detected. Audio record prewarming is not available." }
            NoAudioRecordPrewarmer()
        }
    }

    @Provides
    @Singleton
    fun eglBase(
        @Named(InjectionNames.OVERRIDE_EGL_BASE)
        eglBaseOverride: EglBase?,
        memoryManager: CloseableManager,
    ): EglBase {
        return eglBaseOverride ?: EglBase
            .create()
            .apply { memoryManager.registerClosable { release() } }
    }

    @Provides
    fun eglContext(eglBase: EglBase): EglBase.Context = eglBase.eglBaseContext

    @Provides
    fun videoEncoderFactory(
        @Suppress("UNUSED_PARAMETER")
        @Named(InjectionNames.LIB_WEBRTC_INITIALIZATION)
        webrtcInitialization: LibWebrtcInitialization,
        @Named(InjectionNames.OPTIONS_VIDEO_HW_ACCEL)
        videoHwAccel: Boolean,
        eglContext: EglBase.Context,
        @Named(InjectionNames.OVERRIDE_VIDEO_ENCODER_FACTORY)
        videoEncoderFactoryOverride: VideoEncoderFactory?,
    ): VideoEncoderFactory {
        return videoEncoderFactoryOverride ?: if (videoHwAccel) {
            CustomVideoEncoderFactory(
                eglContext,
                enableIntelVp8Encoder = true,
                enableH264HighProfile = false,
            )
        } else {
            SoftwareVideoEncoderFactory()
        }
    }

    @Provides
    @Singleton
    fun customAudioProcessingFactory(
        @Suppress("UNUSED_PARAMETER")
        @Named(InjectionNames.LIB_WEBRTC_INITIALIZATION)
        webrtcInitialization: LibWebrtcInitialization,
        @Named(InjectionNames.OVERRIDE_AUDIO_PROCESSOR_OPTIONS)
        audioProcessorOptions: AudioProcessorOptions?,
    ): CustomAudioProcessingFactory {
        return CustomAudioProcessingFactory(audioProcessorOptions ?: AudioProcessorOptions())
    }

    @Provides
    fun audioProcessingController(customAudioProcessingFactory: CustomAudioProcessingFactory): AudioProcessingController {
        return customAudioProcessingFactory
    }

    @Provides
    fun audioProcessingFactory(customAudioProcessingFactory: CustomAudioProcessingFactory): AudioProcessingFactory {
        return customAudioProcessingFactory.getAudioProcessingFactory()
    }

    @Provides
    fun videoDecoderFactory(
        @Suppress("UNUSED_PARAMETER")
        @Named(InjectionNames.LIB_WEBRTC_INITIALIZATION)
        webrtcInitialization: LibWebrtcInitialization,
        @Named(InjectionNames.OPTIONS_VIDEO_HW_ACCEL)
        videoHwAccel: Boolean,
        eglContext: EglBase.Context,
        @Named(InjectionNames.OVERRIDE_VIDEO_DECODER_FACTORY)
        videoDecoderFactoryOverride: VideoDecoderFactory?,
    ): VideoDecoderFactory {
        return videoDecoderFactoryOverride ?: if (videoHwAccel) {
            CustomVideoDecoderFactory(eglContext)
        } else {
            SoftwareVideoDecoderFactory()
        }
    }

    @Provides
    @Singleton
    fun peerConnectionFactoryManager(
        @Suppress("UNUSED_PARAMETER")
        @Named(InjectionNames.LIB_WEBRTC_INITIALIZATION)
        webrtcInitialization: LibWebrtcInitialization,
        audioDeviceModule: AudioDeviceModule,
        videoEncoderFactory: VideoEncoderFactory,
        videoDecoderFactory: VideoDecoderFactory,
        @Named(InjectionNames.OVERRIDE_PEER_CONNECTION_FACTORY_OPTIONS)
        peerConnectionFactoryOptions: PeerConnectionFactory.Options?,
        memoryManager: CloseableManager,
        audioProcessingFactory: AudioProcessingFactory,
    ): PeerConnectionFactoryManager {
        return executeBlockingOnRTCThread(LibWebrtcInitializationThreadToken) {
            val peerConnectionFactory = PeerConnectionFactory.builder()
                .setAudioDeviceModule(audioDeviceModule)
                .setAudioProcessingFactory(audioProcessingFactory)
                .setVideoEncoderFactory(videoEncoderFactory)
                .setVideoDecoderFactory(videoDecoderFactory)
                .apply {
                    if (peerConnectionFactoryOptions != null) {
                        setOptions(peerConnectionFactoryOptions)
                    }
                }
                .createPeerConnectionFactory()
            return@executeBlockingOnRTCThread PeerConnectionFactoryManager(peerConnectionFactory)
                .apply {
                    memoryManager.registerClosable {
                        executeOnRTCThread(RTCThreadTokenImpl(this)) {
                            dispose()
                        }
                    }
                }
        }!!
    }

    @Provides
    fun dataPacketCryptorManagerFactory(): DataPacketCryptorManager.Factory {
        return DataPacketCryptorManagerImpl.Factory
    }

    @Provides
    internal fun frameTransformerFactory(peerConnectionFactory: PeerConnectionFactory): FrameTransformerFactory {
        return DefaultFrameTransformerFactory(peerConnectionFactory)
    }

    @Provides
    fun localDataTrackManagerFactory(): LocalDataTrackManagerFactory {
        return LocalDataTrackManagerFactory { delegate, encryptionProvider ->
            LocalDataTrackManager(delegate, encryptionProvider)
        }
    }

    @Provides
    fun remoteDataTrackManagerFactory(): RemoteDataTrackManagerFactory {
        return RemoteDataTrackManagerFactory { delegate, decryptionProvider ->
            RemoteDataTrackManager(delegate, decryptionProvider)
        }
    }

    @Provides
    @Singleton
    fun peerConnectionFactory(
        peerConnectionFactoryManager: PeerConnectionFactoryManager,
    ): PeerConnectionFactory {
        return peerConnectionFactoryManager.peerConnectionFactory
    }

    @Provides
    @Reusable
    fun rtcThreadToken(
        peerConnectionFactoryManager: PeerConnectionFactoryManager,
    ): RTCThreadToken {
        return RTCThreadTokenImpl(peerConnectionFactoryManager)
    }

    @Provides
    @Named(InjectionNames.SENDER)
    fun senderCapabilitiesGetter(peerConnectionFactory: PeerConnectionFactory): CapabilitiesGetter {
        return { mediaType: MediaStreamTrack.MediaType ->
            peerConnectionFactory.getRtpSenderCapabilities(mediaType)
        }
    }

    @Provides
    @Named(InjectionNames.OPTIONS_VIDEO_HW_ACCEL)
    fun videoHwAccel() = true

    @Provides
    fun sdpFactory(): SdpFactory = SdpFactory.getInstance()
}

/**
 * Used to ensure [RTCModule.libWebrtcInitialization] is called prior to other methods.
 *
 * @suppress
 */
object LibWebrtcInitialization

/**
 * To be used **only** for initialization and creation of PeerConnectionFactories,
 * as those don't need the native threads and cannot deadlock.
 */
private object LibWebrtcInitializationThreadToken : RTCThreadToken {
    override val isDisposed: Boolean
        get() = false
}

private const val CAMERA_X_TAG = "CameraXSession"
private val cameraXLocalMessage = ThreadLocal<String>()

/**
 * Sends the CameraX SDK error's detailed companion line to the installed WebRTC logger.
 * @suppress
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
fun logCameraXErrorLocally(error: String) {
    val message = "Error: $error"
    val previous = cameraXLocalMessage.get()
    cameraXLocalMessage.set(message)
    try {
        Logging.e(CAMERA_X_TAG, message)
    } finally {
        if (previous == null) cameraXLocalMessage.remove() else cameraXLocalMessage.set(previous)
    }
}

/** WebRTC's log callback: its errors to telemetry, and what the app enabled to the app's logger. */
internal fun onWebRtcLog(message: String, severity: Logging.Severity, tag: String) {
    if (severity == Logging.Severity.LS_ERROR) {
        // Logging.e invokes the injected Java logger synchronously. Consume only this SDK
        // emission, before calling app code that may itself log another error.
        @Suppress("AvoidReferentialEquality")
        if (tag == CAMERA_X_TAG && message === cameraXLocalMessage.get()) {
            cameraXLocalMessage.remove()
        } else {
            Telemetry.logWebRtc()
        }
    }
    if (!LiveKit.enableWebRTCLogging) {
        return
    }

    val loggingLevel = when (severity) {
        Logging.Severity.LS_VERBOSE -> LoggingLevel.VERBOSE
        Logging.Severity.LS_INFO -> LoggingLevel.INFO
        Logging.Severity.LS_WARNING -> LoggingLevel.WARN
        Logging.Severity.LS_ERROR -> LoggingLevel.ERROR
        else -> LoggingLevel.OFF
    }

    // The console only: telemetry already has WebRTC's errors, above.
    if (loggingLevel >= LKLog.loggingLevel) LKLog.logger?.log(loggingLevel, null, "$tag: $message")
}

/** WebRTC logs each failure before invoking these callbacks. Keep the detailed app diagnostic. */
internal fun audioRecordErrors(capture: MicrophoneCapture) = object : JavaAudioDeviceModule.AudioRecordErrorCallback {
    override fun onWebRtcAudioRecordInitError(errorMessage: String?) {
        LKLog.appLog(LoggingLevel.ERROR) { "onWebRtcAudioRecordInitError: $errorMessage" }
        capture.failed()
    }

    override fun onWebRtcAudioRecordStartError(
        errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode?,
        errorMessage: String?,
    ) {
        LKLog.appLog(LoggingLevel.ERROR) { "onWebRtcAudioRecordStartError: $errorCode. $errorMessage" }
        capture.failed()
    }

    override fun onWebRtcAudioRecordError(errorMessage: String?) {
        LKLog.appLog(LoggingLevel.ERROR) { "onWebRtcAudioRecordError: $errorMessage" }
        capture.failed()
    }
}

/** The audio device module's playout errors, as [audioRecordErrors]. */
internal fun audioTrackErrors() = object : JavaAudioDeviceModule.AudioTrackErrorCallback {
    override fun onWebRtcAudioTrackInitError(errorMessage: String?) {
        LKLog.appLog(LoggingLevel.ERROR) { "onWebRtcAudioTrackInitError: $errorMessage" }
    }

    override fun onWebRtcAudioTrackStartError(
        errorCode: JavaAudioDeviceModule.AudioTrackStartErrorCode?,
        errorMessage: String?,
    ) {
        LKLog.appLog(LoggingLevel.ERROR) { "onWebRtcAudioTrackStartError: $errorCode. $errorMessage" }
    }

    override fun onWebRtcAudioTrackError(errorMessage: String?) {
        LKLog.appLog(LoggingLevel.ERROR) { "onWebRtcAudioTrackError: $errorMessage" }
    }
}

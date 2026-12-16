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

import android.content.Context
import android.os.Build
import androidx.annotation.VisibleForTesting
import io.livekit.android.Version
import io.livekit.android.events.DisconnectReason
import io.livekit.android.room.track.Track
import io.livekit.android.util.LKLog
import io.livekit.android.util.LoggingLevel
import io.livekit.android.util.executeAsync
import io.livekit.ffi.TelemetryScope
import io.livekit.ffi.TelemetrySpan
import io.livekit.ffi.telemetryConfigure
import io.livekit.ffi.telemetryDeviceEvent
import io.livekit.ffi.telemetryDisable
import io.livekit.ffi.telemetryDisconnectReason
import io.livekit.ffi.telemetryLog
import io.livekit.ffi.telemetryScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import livekit.LivekitModels
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import uniffi.livekit_telemetry.DeviceEvent
import uniffi.livekit_telemetry.ExportException
import uniffi.livekit_telemetry.ExportRequest
import uniffi.livekit_telemetry.ExportResponse
import uniffi.livekit_telemetry.LogRecord
import uniffi.livekit_telemetry.LogSource
import uniffi.livekit_telemetry.Sdk
import uniffi.livekit_telemetry.Severity
import uniffi.livekit_telemetry.SpanTrack
import uniffi.livekit_telemetry.TelemetryConfig
import uniffi.livekit_telemetry.TelemetryResource
import uniffi.livekit_telemetry.TelemetryTransport
import uniffi.livekit_telemetry.TrackKind
import uniffi.livekit_telemetry.TrackSource
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.coroutines.cancellation.CancellationException
import uniffi.livekit_telemetry.DisconnectReason as FfiDisconnectReason

/**
 * Client telemetry. The pipeline — destination, token, batching, retries, cache, holds, stats
 * mapping, span state — lives in the Rust core, one per process; Android installs it with the
 * first Room, feeds it OS signals and moves its bytes. Every tuning value is the core's default.
 *
 * The core's own log forwarding (`logForwardBootstrap`) stays off on Android: with it, even at
 * `LogForwardFilter.OFF`, the core's warnings export peer-chosen text, for example an incoming
 * data stream's ID, which the Kotlin side keeps local.
 */
@PublishedApi
internal object Telemetry {
    /** Null until the first Room installs the pipeline; false when it could not start. */
    @Volatile
    @VisibleForTesting
    internal var installed: Boolean? = null

    /** Flips once, at the opt-out; a flow so a connected Room's RTC instrument stops right away. */
    val optedOut = MutableStateFlow(false)

    @VisibleForTesting
    internal var disabled: Boolean
        get() = optedOut.value
        set(value) {
            optedOut.value = value
        }

    /**
     * The span the current coroutine works inside: child spans nest under it and warn/error
     * records point at it. Bound with `asContextElement` around connect, a reconnect cycle and
     * publish.
     */
    val currentSpan = ThreadLocal<TelemetrySpan?>()

    /**
     * The Room the current coroutine works for: bound on the Room's, the engine's and the signal
     * client's coroutines, so a Room handler's warning lands in that Room's trace.
     */
    val currentScope = ThreadLocal<TelemetryScope?>()

    /**
     * The application context, from the first Room or [io.livekit.android.LiveKit.init]: the
     * opt-out's clean-up needs it to find the cache, and [disable] takes none.
     */
    @Volatile
    private var appContext: Context? = null

    private val cleanUpScheduled = AtomicBoolean(false)

    /**
     * Remembers the application context and, after the opt-out, starts its clean-up: at most once
     * per process and never on the caller's thread, a refused configure that waits for the core's
     * purge and then deletes [storageDirectory], a previous launch's cache included (it belongs to
     * no pipeline yet). A missing core deletes the directory itself. Without any context yet, the
     * clean-up waits for the first one.
     */
    fun attach(context: Context? = null) {
        if (appContext == null && context != null) appContext = context.applicationContext
        val app = appContext ?: return
        if (!disabled || !cleanUpScheduled.compareAndSet(false, true)) return
        thread(name = "livekit-telemetry-cleanup", isDaemon = true) {
            beforeCleanUp?.invoke()
            if (!configure(app)) runCatching { storageDirectory(app).deleteRecursively() }
            cleanUpFinished.complete(Unit)
        }
    }

    /** A new Room's scope, installing the pipeline first if this is the first Room; null when off. */
    fun scope(context: Context): TelemetryScope? {
        attach(context)
        if (disabled) return null
        if (installed == null) {
            synchronized(this) {
                if (!disabled && installed == null) configure(context)
            }
        }
        return if (active) guarded { telemetryScope() } else null
    }

    /**
     * Install (or replace) the process pipeline; refused by the core after an opt-out, where it
     * waits for the purge and erases the cache. Fail-open, a missing native library included: the
     * app runs without telemetry rather than not at all.
     */
    fun configure(context: Context): Boolean {
        val app = context.applicationContext
        installed = try {
            val sdk = TelemetryResource(
                sdk = Sdk.ANDROID,
                sdkVersion = Version.CLIENT_VERSION,
                osName = "android",
                osVersion = Build.VERSION.RELEASE ?: "",
                deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            )
            val config = TelemetryConfig(sdk = sdk, storageDir = storageDirectory(app).path)
            telemetryConfigure(config, OkHttpTelemetryTransport(), listOf(DeviceTelemetry(app)))
            true
        } catch (e: Throwable) {
            diagnose(e, "Telemetry could not start; running without it.")
            false
        }
        return installed == true
    }

    /** The on-disk batch cache: the app's cache directory, which the OS may clear and backups skip. */
    fun storageDirectory(context: Context) = File(context.cacheDir, "livekit-telemetry")

    /**
     * The process opt-out, in effect when this returns: no scope, no capture, configures refused;
     * the core purges what it holds in the background. Never waits for that purge or for
     * the clean-up [attach] starts, but waits for an install already in flight and for a stats step that
     * [ifCollecting] admitted: that is what keeps new work from starting after this returns.
     */
    fun disable() {
        synchronized(this) { disabled = true } // after this, ifCollecting starts nothing
        try {
            telemetryDisable()
        } catch (e: Throwable) { // a missing native library included: the opt-out never fails the app
            diagnose(e, "The opt-out did not reach the core; Rooms created from now on still collect nothing.")
        }
        attach()
    }

    /** Test seam: runs on the clean-up thread right before the refused configure. */
    @VisibleForTesting
    internal var beforeCleanUp: (() -> Unit)? = null

    /** Completes once the opt-out's clean-up has run. */
    @VisibleForTesting
    internal val cleanUpFinished = CompletableDeferred<Unit>()

    fun deviceEvent(event: DeviceEvent) {
        if (active) guarded { telemetryDeviceEvent(event) }
    }

    /**
     * Runs [collect] only while telemetry is on, under the lock [disable] sets the flag with: no
     * collection begins once it has returned. [collect] must only start work, never wait for it.
     */
    fun <T> ifCollecting(collect: () -> T): T? = synchronized(this) { if (disabled) null else collect() }

    /** Installed and not opted out: the only state in which anything reaches the core. */
    private val active get() = installed == true && !disabled

    /** Whether [LKLog] hands records at [level] to telemetry, whatever the console level: the core's floor. */
    @PublishedApi
    internal fun captures(level: LoggingLevel): Boolean =
        active && level >= LoggingLevel.WARN && level != LoggingLevel.OFF

    /**
     * An SDK warning or error, filed under the ambient span, else the ambient Room, else the
     * process. Telemetry's own lines never feed back into the pipeline. Of [t] only its class
     * name ships: an exception's message can carry app, server or network text, which stays in
     * the app's logger.
     */
    @JvmOverloads
    @PublishedApi
    internal fun log(
        level: LoggingLevel,
        t: Throwable?,
        message: String,
        scope: TelemetryScope? = currentScope.get(),
        parent: TelemetrySpan? = currentSpan.get(),
    ) {
        // ponytail: one stack walk per exported warning or error; they are rare by design (see LKLog)
        if (!captures(level)) return
        guarded {
            val caller = Throwable("caller").stackTrace.firstOrNull { frame ->
                !frame.className.startsWith(LKLog::class.java.name) && !frame.className.startsWith(Telemetry::class.java.name)
            }
            if (caller?.className?.startsWith(OWN_PACKAGE) == true) return
            val span = parent?.takeIf { !it.isEnded() }
            val record = LogRecord(
                severity = if (level == LoggingLevel.WARN) Severity.WARN else Severity.ERROR,
                source = LogSource.SDK,
                body = listOfNotNull(message.takeIf { it.isNotEmpty() }, t?.errorType()).joinToString(": "),
                logger = caller?.className?.substringAfterLast('.')?.substringBefore('$'),
                function = caller?.methodName,
                file = caller?.fileName,
                line = caller?.lineNumber?.takeIf { it > 0 }?.toUInt(),
                spanId = span?.context()?.spanId,
            )
            if (span == null && scope != null) scope.log(record) else telemetryLog(record)
        }
    }

    /**
     * One of WebRTC's errors, next to (never instead of) the app's console logger: a fixed record,
     * never its tag or text. Native text names addresses and devices, Java reporters (the audio
     * device module's, a camera session's) pass platform exception text verbatim, and the public
     * `Logging.e` lets any code log any tag and text through the same callback.
     */
    fun logWebRtc() {
        if (!active) return
        guarded { telemetryLog(LogRecord(Severity.ERROR, LogSource.WEB_RTC, WEBRTC_ERROR)) }
    }

    /** The body of every exported WebRTC error. */
    internal const val WEBRTC_ERROR = "WebRTC error"

    private const val OWN_PACKAGE = "io.livekit.android.telemetry."
}

// MARK: - Transport

/**
 * Moves the core's requests: status, headers and body go back untouched and the core decides
 * what they mean. Only a missing answer is an error. Follows no redirect — the request carries
 * the participant token — so a 3xx comes back as the answer.
 */
@Suppress("SwallowedException") // the core takes a reason, not a cause
internal class OkHttpTelemetryTransport(
    private val client: OkHttpClient = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build(),
) : TelemetryTransport {
    override suspend fun send(request: ExportRequest): ExportResponse {
        val httpRequest = try {
            Request.Builder()
                .url(request.url)
                .post(request.body.toRequestBody())
                .apply { request.headers.forEach { (name, value) -> header(name, value) } }
                .build()
        } catch (e: IllegalArgumentException) {
            throw ExportException.Rejected("invalid request: ${e.message}")
        }
        return try {
            client.newCall(httpRequest).executeAsync().use {
                ExportResponse(it.code.toUShort(), it.headers.toMap(), it.body?.boundedBytes() ?: ByteArray(0))
            }
        } catch (e: IOException) {
            throw ExportException.Retryable(e.toString(), null)
        }
    }

    companion object {
        /** The core's limit on a collector answer, in decoded bytes. */
        const val MAX_RESPONSE_BYTES = 65_536L
    }
}

/**
 * At most [OkHttpTelemetryTransport.MAX_RESPONSE_BYTES] + 1 decoded bytes: a longer answer comes
 * back one byte over, which the core reads as an overflow and retries.
 */
private fun ResponseBody.boundedBytes(): ByteArray {
    val source = source()
    source.request(OkHttpTelemetryTransport.MAX_RESPONSE_BYTES + 1)
    return source.buffer.run { readByteArray(minOf(size, OkHttpTelemetryTransport.MAX_RESPONSE_BYTES + 1)) }
}

// MARK: - Shared vocabulary

/**
 * A telemetry-only core call, which must never become the caller's failure (a core panic surfaces
 * as an exception): reported with [diagnose] and swallowed.
 */
internal inline fun <T> guarded(call: () -> T): T? = try {
    call()
} catch (e: Throwable) {
    diagnose(e, "Telemetry call failed; ignored.")
    null
}

/**
 * Best effort: a console line about telemetry's own failure, never the caller's failure, even when
 * the app's logger throws. Not through [LKLog.log], which would feed it back into the core.
 */
internal fun diagnose(e: Throwable, message: String) {
    runCatching { if (LoggingLevel.WARN >= LKLog.loggingLevel) LKLog.logger?.log(LoggingLevel.WARN, e, message) }
}

/** End on an exception: `cancelled` for a cancellation, `error` otherwise. */
internal fun TelemetrySpan.end(error: Throwable) {
    if (error is CancellationException) cancel() else fail(error.errorType())
}

/** `error.type`: the exception's class name. */
internal fun Throwable.errorType(): String = javaClass.simpleName.ifEmpty { javaClass.name }

internal fun spanTrack(kind: Track.Kind, source: Track.Source, sid: String? = null, remoteIdentity: String? = null): SpanTrack? {
    val trackKind = when (kind) {
        Track.Kind.AUDIO -> TrackKind.AUDIO
        Track.Kind.VIDEO -> TrackKind.VIDEO
        Track.Kind.UNRECOGNIZED -> return null
    }
    val trackSource = when (source) {
        Track.Source.CAMERA -> TrackSource.CAMERA
        Track.Source.MICROPHONE -> TrackSource.MICROPHONE
        Track.Source.SCREEN_SHARE -> TrackSource.SCREEN_SHARE
        Track.Source.SCREEN_SHARE_AUDIO -> TrackSource.SCREEN_SHARE_AUDIO
        Track.Source.UNKNOWN -> TrackSource.UNKNOWN
    }
    return SpanTrack(sid, trackKind, trackSource, remoteIdentity)
}

/** The shared enum by the protocol's number; the SDK enum mirrors the protocol's names. */
internal val DisconnectReason.telemetry: FfiDisconnectReason
    get() = telemetryDisconnectReason(runCatching { LivekitModels.DisconnectReason.valueOf(name).number }.getOrDefault(0))

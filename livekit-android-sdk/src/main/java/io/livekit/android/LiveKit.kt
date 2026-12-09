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

package io.livekit.android

import android.app.Application
import android.content.Context
import io.livekit.android.LiveKit.loggingLevel
import io.livekit.android.dagger.DaggerLiveKitComponent
import io.livekit.android.dagger.RTCModule
import io.livekit.android.dagger.create
import io.livekit.android.room.Room
import io.livekit.android.telemetry.Telemetry
import io.livekit.android.util.LKLog
import io.livekit.android.util.LoggingLevel

/**
 * The main entry point into using LiveKit.
 *
 * @see [LiveKit.create]
 */
object LiveKit {
    /**
     * [LoggingLevel] to use for Livekit logs. Set to [LoggingLevel.OFF] to turn off logs.
     *
     * Defaults to [LoggingLevel.OFF]
     */
    @JvmStatic
    var loggingLevel: LoggingLevel
        get() = LKLog.loggingLevel
        set(value) {
            LKLog.loggingLevel = value
        }

    /**
     * The [LKLog.Logger] to use for Livekit logs.
     *
     * Default implementation prints to logcat.
     */
    @JvmStatic
    var logger: LKLog.Logger?
        get() = LKLog.logger
        set(value) {
            LKLog.logger = value
        }

    /**
     * Enables logs for the underlying WebRTC sdk logging. Used in conjunction with [loggingLevel].
     *
     * Note: WebRTC logging is very noisy and should only be used to diagnose native WebRTC issues.
     */
    @JvmStatic
    var enableWebRTCLogging: Boolean = false

    /**
     * Enables FlexFEC forward error correction for video.
     *
     * When enabled, connections negotiate `flexfec-03`, which lets subscribed video tracks
     * receive repair packets from the server, see
     * [io.livekit.android.room.track.RemoteTrackPublication.setFecProtection].
     * Video tracks published without simulcast also send FlexFEC, at a rate WebRTC adapts to the
     * reported loss; WebRTC does not protect simulcast tracks with FlexFEC.
     * Disabled by default.
     *
     * This is a process-wide WebRTC setting, so it must be set before the first [Room] is
     * created or [init] is called; later changes have no effect.
     *
     * ```
     * LiveKit.enableFlexFec = true
     * val room = LiveKit.create(appContext)
     * ```
     */
    @JvmStatic
    var enableFlexFec: Boolean = false

    /**
     * Opts this process out of client telemetry, for the rest of the process.
     *
     * Collection stops when this returns, in existing Rooms too, and Rooms created afterwards
     * collect nothing. Telemetry cannot be turned on again in this process.
     *
     * Deleting everything not yet sent (queued, open, or cached on disk by this launch or an
     * earlier one) then starts in the background. The deletion is best effort: this call does
     * not wait for it or report its result, and it can fail, leaving files behind. An upload
     * already in progress can still reach the server, and data already sent cannot be recalled.
     * Called before the SDK has a [Context] (from [create] or [init]), the deletion starts once
     * it gets one.
     *
     * This call can wait for telemetry work that another thread already started, for example
     * the first Room's telemetry setup, or a statistics request or sample that is starting.
     * That wait has no time limit of its own.
     *
     * The choice is not remembered across launches. Call this at every launch, before creating
     * any Room, for example in `Application.onCreate()`. A later call still stops collection in
     * the Rooms that exist. Creating a Room never waits for the deletion.
     */
    @JvmStatic
    fun disableTelemetry() = Telemetry.disable()

    /**
     * Certain WebRTC classes need to be initialized prior to use.
     *
     * This does not need to be called under normal circumstances, as [LiveKit.create]
     * will handle this for you.
     */
    fun init(appContext: Context) {
        Telemetry.attach(appContext)
        RTCModule.libWebrtcInitialization(appContext)
    }

    /**
     * Create a Room object.
     */
    fun create(
        appContext: Context,
        options: RoomOptions = RoomOptions(),
        overrides: LiveKitOverrides = LiveKitOverrides(),
    ): Room {
        val ctx = appContext.applicationContext

        if (ctx !is Application) {
            LKLog.w { "Application context was not found, this may cause memory leaks." }
        }

        val component = DaggerLiveKitComponent
            .factory()
            .create(ctx, overrides)

        val room = component.roomFactory().create(ctx)
        room.setRoomOptions(options)

        return room
    }
}

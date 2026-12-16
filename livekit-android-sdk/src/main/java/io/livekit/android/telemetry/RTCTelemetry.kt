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

import androidx.annotation.VisibleForTesting
import io.livekit.android.events.RoomEvent
import io.livekit.android.room.Room
import io.livekit.android.room.participant.RemoteParticipant
import io.livekit.android.room.track.RemoteTrackPublication
import io.livekit.android.room.track.Track
import io.livekit.android.room.track.TrackPublication
import io.livekit.android.util.LKLog
import io.livekit.ffi.TelemetryScope
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import livekit.org.webrtc.RTCStatsReport
import uniffi.livekit_telemetry.AttributeValue
import uniffi.livekit_telemetry.RtcStat
import java.math.BigInteger
import java.util.Collections
import java.util.WeakHashMap
import kotlin.coroutines.cancellation.CancellationException

/**
 * A Room's RTC instrument. Reports the remote tracks' lifecycle, from which the core runs the
 * `lk.subscribe` span (intent → first media), and hands it one raw `getStats()` report per peer
 * connection as often as it asks; the core maps every RTP stream to its track and windows it.
 */
internal class RTCTelemetry(private val room: Room, private val scope: TelemetryScope) {
    /** Cuts the current wait short when a track appears: the core then asks for its 1 s pace. */
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /**
     * Runs for one connection of the Room, in [connection]. Started before the Room joins, so the
     * tracks published and subscribed during the join are seen too. Cancelled at the opt-out,
     * which never waits for it; a getStats() request still on its way is refused by [Telemetry.ifCollecting].
     */
    fun start(connection: CoroutineScope) {
        // Fail-open like the rest of telemetry: a failing core call is logged, never the app's crash.
        val failOpen = CoroutineExceptionHandler { _, e -> LKLog.w(e) { "RTC telemetry stopped." } }
        // Undispatched: subscribed to the Room's events before this returns.
        val collector = connection.launch(failOpen, start = CoroutineStart.UNDISPATCHED) {
            room.events.events.takeWhile { !Telemetry.disabled }.collect { event ->
                runCatching { onEvent(event) }.onFailure { LKLog.w(it) { "RTC telemetry skipped ${event::class.simpleName}." } }
            }
        }
        // On its own clock, not the Room's dispatcher: the core paces it.

        @Suppress("InjectDispatcher")
        val poller = connection.launch(Dispatchers.Default + failOpen) {
            // A failing core call must not end the poller: fall back to the idle pace and ask again next time.
            val interval = { guarded { scope.statsPollIntervalMs().toLong() } ?: IDLE_POLL_FALLBACK_MS }
            pollStats(interval = interval, wake = wake) {
                try {
                    recordPeerStats()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LKLog.w(e) { "RTC telemetry skipped a poll." }
                }
            }
        }
        connection.launch {
            Telemetry.optedOut.first { it }
            collector.cancel()
            poller.cancel()
        }
    }

    @VisibleForTesting
    internal fun onEvent(event: RoomEvent) {
        when (event) {
            // With autoSubscribe the intent exists the moment the track is known. Events arrive late:
            // only while the publication is still its participant's, checked under the lock
            // [unpublished] ends it under (a removed or replaced one of the same SID has no intent left).
            is RoomEvent.TrackPublished -> {
                val publication = event.publication as? RemoteTrackPublication
                synchronized(transitions) {
                    if (publication?.isDesired == true && event.participant.trackPublications[publication.sid] === publication) {
                        subscription(publication, event.participant as RemoteParticipant)?.let(scope::subscribeStarted)
                    }
                }
                wake.trySend(Unit)
            }

            // A full reconnect announces the remote tracks again, in its own join.
            is RoomEvent.Connected, is RoomEvent.Reconnected -> reconcileJoinedTracks()

            is RoomEvent.TrackSubscribed -> synchronized(transitions) {
                // Events arrive late: only the track still attached to a publication the app wants,
                // and never one an unsubscribe retired (a new subscription attaches a new track).
                val publication = event.publication as? RemoteTrackPublication
                if (publication?.isDesired == true && publication.track === event.track && event.track !in retired) {
                    subscription(event.publication, event.participant)?.let(scope::subscribed)
                    wake.trySend(Unit) // a manual subscribe starts its wait here
                }
            }

            // A failure and an unpublish name only the SID: see [subscriptionFailed] and [unpublished].
            // An explicit unsubscribe already ended this track: its late detach must not end a newer subscribe.
            is RoomEvent.TrackUnsubscribed -> synchronized(transitions) {
                if (!retired.remove(event.track)) scope.trackEnded(event.publications.sid)
            }
            else -> {}
        }
    }

    /**
     * The server's subscription failure for [sid], applied as it arrives. Its event is delivered
     * later, by which time an unsubscribe and resubscribe of the same SID may have opened a newer
     * `lk.subscribe` that this failure must not end.
     */
    fun subscriptionFailed(sid: String, exception: Exception) = transition { scope.subscribeFailed(sid, exception.errorType()) }

    /** A publication that went away, applied as it arrives for the same reason as [subscriptionFailed]. */
    fun unpublished(sid: String) = transition { scope.trackEnded(sid) }

    /** A transition from the Room's handlers: nothing after the opt-out, never the Room's failure. */
    private inline fun transition(crossinline apply: () -> Unit) {
        if (Telemetry.disabled) return
        guarded { synchronized(transitions) { apply() } }
    }

    /** A manual subscribe: its intent opens `lk.subscribe`, and the poller takes up the core's faster pace at once. */
    fun subscribeIntent(publication: RemoteTrackPublication, participant: RemoteParticipant) {
        synchronized(transitions) {
            if (!publication.isDesired || participant.trackPublications[publication.sid] !== publication) return
            subscription(publication, participant)?.let(scope::subscribeStarted)
        }
        wake.trySend(Unit)
    }

    /**
     * The app no longer wants [publication]: its pending subscribe or its RTC state ends now, not
     * when the detach arrives (a reused single peer connection transceiver may never detach). The
     * attached track is retired, so its later [RoomEvent.TrackUnsubscribed] ends nothing.
     */
    fun unsubscribeIntent(publication: RemoteTrackPublication, participant: RemoteParticipant) = synchronized(transitions) {
        if (publication.isDesired || participant.trackPublications[publication.sid] !== publication) return@synchronized
        publication.track?.let(retired::add)
        scope.trackEnded(publication.sid)
    }

    /** Tracks an explicit unsubscribe already ended, until their detach arrives; held weakly. */
    private val retired: MutableSet<Track> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    /**
     * Held by every subscription transition and by each stats submission from its track check to
     * the core call: a report lands entirely before or entirely after an unsubscribe or a new
     * subscribe, never between. ponytail: one lock per Room; the core call it covers is short.
     */
    private val transitions = Any()

    /** The join announces tracks without a TrackPublished event: their intent starts at connect. */
    private fun reconcileJoinedTracks() {
        for (participant in room.remoteParticipants.values) {
            for (publication in participant.trackPublications.values.filterIsInstance<RemoteTrackPublication>()) {
                synchronized(transitions) {
                    if (publication.isDesired && publication.track == null && participant.trackPublications[publication.sid] === publication) {
                        subscription(publication, participant)?.let(scope::subscribeStarted)
                    }
                }
            }
        }
        wake.trySend(Unit)
    }

    /**
     * Publications that a replaced attempt's JOIN announced: never traced, nor their stats mapped.
     * Ones their participants publish later are this session's. Held weakly.
     */
    val notThisSession: MutableSet<TrackPublication> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    /**
     * One report per peer connection, with every track this Room sends or receives. Each getStats()
     * call and each submit runs under the opt-out's lock, so none begins once [Telemetry.disable]
     * has returned; waiting for an answer holds no lock.
     *
     * Only a publication's current, wanted track maps to it, checked again at each submit: a
     * retired track's media, even in a report requested before it retired, never completes a
     * newer subscribe of the same publication.
     */
    @VisibleForTesting
    internal suspend fun recordPeerStats() {
        // One RTC thread hop for every id: each track's own read then runs in place.
        val attached = room.engine.onRTCThread<Map<String, Pair<Track, TrackPublication>>> {
            buildMap {
                for (participant in listOf(room.localParticipant) + room.remoteParticipants.values) {
                    for (publication in participant.trackPublications.values) {
                        val track = publication.track ?: continue
                        track.withRTCTrack<String?>(null) { id() }?.let { put(it, track to publication) }
                    }
                }
            }
        } ?: return
        for (report in room.engine.peerStats { request -> Telemetry.ifCollecting(request) != null }) {
            if (report.statsMap.isEmpty()) continue
            val stats = report.telemetryStats // reads the report: outside the lock
            Telemetry.ifCollecting {
                synchronized(transitions) {
                    val tracks = buildMap<String, String> {
                        for ((id, current) in attached) {
                            val (track, publication) = current
                            if (isCurrent(track, publication)) put(id, publication.sid)
                        }
                    }
                    scope.recordPeerStats(stats, tracks, report.telemetryTimestampNs)
                }
            } ?: return
        }
    }

    /** Still [publication]'s track, not retired by an unsubscribe, and wanted by the app. */
    private fun isCurrent(track: Track, publication: TrackPublication) =
        publication.track === track && track !in retired && publication !in notThisSession && (publication as? RemoteTrackPublication)?.isDesired != false
}

/** The core's idle poll interval: used when asking the core for the next one fails. */
private const val IDLE_POLL_FALLBACK_MS = 30_000L

/**
 * Calls [poll] every [interval] ms, asking for the interval again after each wait. A [wake]
 * re-reads the interval (a new track shortens it) but keeps the deadline, so wakes arriving faster
 * than the interval never starve the polls.
 */
internal suspend fun pollStats(
    interval: () -> Long,
    wake: ReceiveChannel<Unit>,
    now: () -> Long = { System.nanoTime() / 1_000_000 },
    poll: suspend () -> Unit,
) = coroutineScope {
    var polledAt = now()
    while (isActive) {
        val due = polledAt + interval() - now()
        if (due > 0 && withTimeoutOrNull(due) { wake.receive() } != null) continue
        polledAt = now()
        poll()
    }
}

internal fun spanTrack(publication: TrackPublication, participant: RemoteParticipant) =
    spanTrack(publication.kind, publication.source, publication.sid, participant.identity?.value)

/** The track a subscription of [publication] is traced as; null for one from a replaced attempt. */
private fun RTCTelemetry.subscription(publication: TrackPublication, participant: RemoteParticipant) =
    if (publication in notThisSession) null else spanTrack(publication, participant)

/**
 * Every entry with its standard members as the core takes them, nested maps flattened with a
 * dot (`qualityLimitationDurations.cpu`). No member names are known here.
 */
internal val RTCStatsReport.telemetryStats: List<RtcStat>
    get() = statsMap.values.map { stat ->
        RtcStat(kind = stat.type, id = stat.id, members = buildMap { flatten(stat.members, "", this) })
    }

internal val RTCStatsReport.telemetryTimestampNs: ULong
    get() = (timestampUs.coerceAtLeast(0.0) * 1000).toULong()

private fun flatten(values: Map<*, *>, prefix: String, into: MutableMap<String, AttributeValue>) {
    for ((key, value) in values) {
        val name = if (prefix.isEmpty()) key.toString() else "$prefix.$key"
        when (value) {
            is Boolean -> into[name] = AttributeValue.Bool(value)
            is BigInteger -> if (value.bitLength() < Long.SIZE_BITS) into[name] = AttributeValue.Int(value.toLong())
            is Int, is Long, is Short, is Byte -> into[name] = AttributeValue.Int((value as Number).toLong())
            is Number -> into[name] = AttributeValue.Double(value.toDouble())
            is String -> into[name] = AttributeValue.Str(value)
            is Map<*, *> -> flatten(value, name, into)
            else -> {} // sequences carry nothing the core reads
        }
    }
}

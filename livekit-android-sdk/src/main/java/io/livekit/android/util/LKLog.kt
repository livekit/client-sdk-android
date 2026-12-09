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

package io.livekit.android.util

import io.livekit.android.telemetry.Telemetry
import io.livekit.android.util.LoggingLevel.DEBUG
import io.livekit.android.util.LoggingLevel.ERROR
import io.livekit.android.util.LoggingLevel.INFO
import io.livekit.android.util.LoggingLevel.OFF
import io.livekit.android.util.LoggingLevel.VERBOSE
import io.livekit.android.util.LoggingLevel.WARN
import io.livekit.android.util.LoggingLevel.WTF
import java.util.concurrent.atomic.AtomicLong

/*
Copyright 2017-2018 AJ Alt
Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.

Original repo can be found at: https://github.com/ajalt/LKLogkt
 */

private val DEBUG_TREE = LKDebugTree()

/**
 * Internal logger for LiveKit
 *
 * @suppress
 */
@Suppress("NOTHING_TO_INLINE", "unused")
class LKLog {

    interface Logger {
        fun log(priority: LoggingLevel, t: Throwable?, message: String)
    }
    companion object {
        val defaultLogger: Logger = object : Logger {
            override fun log(priority: LoggingLevel, t: Throwable?, message: String) {
                DEBUG_TREE.prepareLog(priority.toAndroidLogPriority(), t, message)
            }
        }

        var logger: Logger? = defaultLogger

        var loggingLevel = OFF

        /** Log a verbose exception and a message that will be evaluated lazily when the message is printed */
        @JvmStatic
        inline fun v(t: Throwable? = null, crossinline message: () -> String) = log(VERBOSE, t, message)

        @JvmStatic
        inline fun v(t: Throwable?) = log(VERBOSE, t) { "" }

        /** Log a debug exception and a message that will be evaluated lazily when the message is printed */
        @JvmStatic
        inline fun d(t: Throwable? = null, crossinline message: () -> String) = log(DEBUG, t, message)

        @JvmStatic
        inline fun d(t: Throwable?) = log(DEBUG, t) { "" }

        /** Log an info exception and a message that will be evaluated lazily when the message is printed */
        @JvmStatic
        inline fun i(t: Throwable? = null, crossinline message: () -> String) = log(INFO, t, message)

        @JvmStatic
        inline fun i(t: Throwable?) = log(INFO, t) { "" }

        /** Log a warning exception and a message that will be evaluated lazily when the message is printed */
        @JvmStatic
        inline fun w(t: Throwable? = null, crossinline message: () -> String) = log(WARN, t, message)

        @JvmStatic
        inline fun w(t: Throwable?) = log(WARN, t) { "" }

        /** Log an error exception and a message that will be evaluated lazily when the message is printed */
        @JvmStatic
        inline fun e(t: Throwable? = null, crossinline message: () -> String) = log(ERROR, t, message)

        @JvmStatic
        inline fun e(t: Throwable?) = log(ERROR, t) { "" }

        /** Log an assert exception and a message that will be evaluated lazily when the message is printed */
        @JvmStatic
        inline fun wtf(t: Throwable? = null, crossinline message: () -> String) = log(WTF, t, message)

        @JvmStatic
        inline fun wtf(t: Throwable?) = log(WTF, t) { "" }

        /**
         * A warning whose detail can carry app-controlled text (an RPC method, a stream topic, an
         * exception from an app handler): the app's logger gets [message] and [t], telemetry only
         * the fixed [telemetryMessage].
         */
        internal inline fun w(t: Throwable?, telemetryMessage: String, crossinline message: () -> String) =
            log(WARN, t, telemetryMessage, message)

        /** An error whose detail can carry app-controlled text; see [w]. */
        internal inline fun e(t: Throwable?, telemetryMessage: String, crossinline message: () -> String) =
            log(ERROR, t, telemetryMessage, message)

        internal inline fun log(loggingLevel: LoggingLevel, t: Throwable?, telemetryMessage: String, crossinline message: () -> String) {
            if (loggingLevel >= LKLog.loggingLevel) {
                logger?.log(loggingLevel, t, message())
            }
            Telemetry.log(loggingLevel, null, telemetryMessage)
        }

        /** @suppress */
        inline fun log(loggingLevel: LoggingLevel, t: Throwable? = null, crossinline message: (() -> String)) {
            val console = loggingLevel >= LKLog.loggingLevel
            // Telemetry captures warnings and errors whatever the console level.
            if (console || Telemetry.captures(loggingLevel)) {
                val text = message()
                if (console) {
                    logger?.log(loggingLevel, t, text)
                }
                Telemetry.log(loggingLevel, t, text)
            }
        }
    }
}

/**
 * A failure that can repeat at a high rate (once per audio buffer, per data packet): its 1st, 2nd,
 * 4th, 8th… occurrence keeps its level and says how many so far, the others log at debug. The
 * first failure and its count stay visible at their level, in at most log2(n) records.
 */
internal class Repeats {
    private val count = AtomicLong()

    /** This occurrence's count when it keeps its level, else null. */
    fun keep(): Long? = count.incrementAndGet().takeIf { it and (it - 1) == 0L }

    /** [message] at [level] when [keep] says so, else at debug; telemetry gets [telemetryMessage] when set, see [LKLog.w]. */
    inline fun log(level: LoggingLevel, telemetryMessage: String? = null, crossinline message: () -> String) {
        val n = keep()
        when {
            n == null -> LKLog.log(LoggingLevel.DEBUG) { message() }
            telemetryMessage == null -> LKLog.log(level) { "${message()} (occurrence $n)" }
            else -> LKLog.log(level, null, "$telemetryMessage (occurrence $n)") { "${message()} (occurrence $n)" }
        }
    }
}

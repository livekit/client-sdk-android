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
import io.livekit.android.LiveKit
import io.livekit.ffi.telemetryIsDisabled
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The process opt-out on the real core, before any Room. Its own class: the opt-out cannot be
 * undone, and every test class runs in its own JVM (forkEvery = 1).
 */
@RunWith(RobolectricTestRunner::class)
class TelemetryOptOutTest {

    @Test
    fun anEarlyOptOutDeletesAPreviousLaunchsCacheInTheBackground() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val cache = Telemetry.storageDirectory(context).apply { mkdirs() }
        cache.resolve("batch").writeText("unsent, from a previous launch")

        // At launch, before the SDK has a Context: in effect at once, the clean-up waits for one.
        val racer = thread { LiveKit.disableTelemetry() }
        LiveKit.disableTelemetry()
        racer.join()
        assertTrue("the core is opted out when the call returns", telemetryIsDisabled())
        Thread.sleep(300)
        assertFalse("no clean-up without a context", Telemetry.cleanUpFinished.isCompleted)

        // The first Context starts it, off the caller's thread: a Room is created meanwhile without waiting.
        val release = CountDownLatch(1)
        Telemetry.beforeCleanUp = { release.await(10, TimeUnit.SECONDS) }
        val started = System.nanoTime()
        Telemetry.attach(context) // what LiveKit.init and every Room do first
        assertNull("no scope after the opt-out", Telemetry.scope(context))
        assertTrue("Room creation never waits for the clean-up", System.nanoTime() - started < TimeUnit.SECONDS.toNanos(1))
        assertTrue("the cache is still there while the clean-up waits", cache.resolve("batch").exists())

        release.countDown()
        withTimeout(20_000) { Telemetry.cleanUpFinished.await() }
        assertFalse("the previous launch's cache is gone", cache.resolve("batch").exists())
    }
}

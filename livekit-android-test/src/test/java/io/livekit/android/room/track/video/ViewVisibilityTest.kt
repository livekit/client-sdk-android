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

package io.livekit.android.room.track.video

import android.app.Activity
import android.view.View
import android.widget.FrameLayout
import io.livekit.android.room.track.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.Observer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ViewVisibilityTest {

    private fun layout(root: View) {
        root.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 1080, 1920)
    }

    /**
     * Robolectric reports the window itself as not visible, so [ViewVisibility.isVisible] is always
     * false here. Record the reported sizes instead: the renderer is 0x0 while GONE and 640x480
     * once it is VISIBLE and laid out, so a reported 640x480 means a recalculation observed it.
     */
    private class SizeRecorder(private val visibility: ViewVisibility) : Observer {
        val sizes = mutableListOf<Track.Dimensions>()
        override fun update(o: java.util.Observable?, arg: Any?) {
            sizes.add(visibility.size())
        }
    }

    @Test
    fun frequentLayoutsDoNotPostponeVisibilityRecalculation() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val root = FrameLayout(activity)
        val renderer = View(activity)
        renderer.visibility = View.GONE
        root.addView(renderer, FrameLayout.LayoutParams(640, 480))
        activity.setContentView(root)
        layout(root)

        val visibility = ViewVisibility(renderer)
        val recorder = SizeRecorder(visibility)
        visibility.addObserver(recorder)
        // Let the initial layout settle.
        shadowOf(activity.mainLooper).idleFor(Duration.ofMillis(2500))
        recorder.sizes.clear()

        // The renderer becomes visible and gets laid out.
        renderer.visibility = View.VISIBLE
        layout(root)

        // Something else in the window lays out every second, faster than the 2 s delay.
        repeat(10) {
            shadowOf(activity.mainLooper).idleFor(Duration.ofMillis(1000))
            root.requestLayout()
            layout(root)
        }

        assertEquals(Track.Dimensions(640, 480), visibility.size())
        assertTrue(
            "visibility recalculation never ran while layouts kept coming: ${recorder.sizes}",
            recorder.sizes.contains(Track.Dimensions(640, 480)),
        )
        visibility.close()
    }

    @Test
    fun layoutsStillCoalesceIntoOneRecalculation() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        val root = FrameLayout(activity)
        val renderer = View(activity)
        root.addView(renderer, FrameLayout.LayoutParams(640, 480))
        activity.setContentView(root)
        layout(root)

        val visibility = ViewVisibility(renderer)
        var notifications = 0
        visibility.addObserver(Observer { _, _ -> notifications++ })

        repeat(3) {
            root.requestLayout()
            layout(root)
        }
        assertEquals(0, notifications)
        shadowOf(activity.mainLooper).idleFor(Duration.ofMillis(2000))
        // The view is visible with a size, which differs from the initial state.
        assertEquals(1, notifications)

        // A later layout schedules a new recalculation.
        root.requestLayout()
        layout(root)
        shadowOf(activity.mainLooper).idleFor(Duration.ofMillis(2000))
        visibility.close()
    }
}

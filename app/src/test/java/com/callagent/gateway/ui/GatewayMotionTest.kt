package com.callagent.gateway.ui

import android.app.Activity
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

/** Movements that are repeated, turned round or not seen by anyone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GatewayMotionTest {
    private lateinit var activity: Activity
    private lateinit var host: FrameLayout

    @Before
    fun setUp() {
        // Frames come with the clock, so that a movement can be caught half way.
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(10))
        activity = Robolectric.buildActivity(Activity::class.java).also {
            it.get().setTheme(com.google.android.material.R.style.Theme_Material3Expressive_DayNight_NoActionBar)
        }.setup().get()
        host = FrameLayout(activity)
        activity.setContentView(host)
        idle(50)
    }

    @Test
    fun theCardBeatsOnlyWhileItCanBeSeen() {
        val card = StatusCard(activity, {}, {})
        host.addView(card)
        card.onVisibilityAggregated(true)
        card.show(state(GatewayHealth.Tone.WORKING))
        assertNotNull(beat(card))
        card.onVisibilityAggregated(false)
        assertNull("another tab, or the screen off", beat(card))
        card.show(state(GatewayHealth.Tone.GOOD))
        card.show(state(GatewayHealth.Tone.WORKING))
        assertNull("a change nobody sees starts nothing", beat(card))
        card.onVisibilityAggregated(true)
        assertNotNull(beat(card))
        host.removeView(card)
        assertNull(beat(card))
    }

    @Test
    fun quickChangesEndInTheLastColor() {
        val card = StatusCard(activity, {}, {})
        host.addView(card)
        card.onVisibilityAggregated(true)
        card.show(state(GatewayHealth.Tone.ATTENTION))
        card.show(state(GatewayHealth.Tone.WORKING))
        idle(100)
        val half = ReflectionHelpers.getField<Int>(card, "fillColor")
        card.show(state(GatewayHealth.Tone.GOOD))
        assertEquals("it goes on from where it is", half, ReflectionHelpers.getField<Int>(card, "fillColor"))
        idle(1000)
        assertEquals(GatewayUi.color(activity, com.google.android.material.R.attr.colorPrimaryContainer), ReflectionHelpers.getField<Int>(card, "fillColor"))
    }

    @Test
    fun hidingAgainDoesNotStartOver() {
        val view = shownView()
        Motion.reveal(view, false)
        idle(100)
        val alpha = view.alpha
        assertTrue("$alpha", alpha < 1f)
        Motion.reveal(view, false)
        idle(60)
        assertEquals("gone when the first one ends", View.GONE, view.visibility)
        assertEquals(1f, view.alpha)
    }

    @Test
    fun somethingPutBackWhileItLeavesStays() {
        val view = shownView()
        Motion.reveal(view, false)
        idle(60)
        Motion.place(view, true)
        idle(1000)
        assertEquals(View.VISIBLE, view.visibility)
        assertEquals(1f, view.alpha)
        assertEquals(0f, view.translationY)
        Motion.reveal(view, false)
        idle(1000)
        assertEquals("and can still be hidden", View.GONE, view.visibility)
    }

    @Test
    fun whatIsNotOnTheScreenYetDoesNotMove() {
        val view = View(activity).apply { visibility = View.GONE }
        Motion.reveal(view, true)
        assertEquals(View.VISIBLE, view.visibility)
        assertEquals(1f, view.alpha)
    }

    private fun shownView() = View(activity).also { host.addView(it, 100, 100); idle(50); Motion.reveal(it, true) }

    private fun state(tone: GatewayHealth.Tone) = GatewayHealth.State(tone, tone.name, "")

    private fun beat(card: StatusCard): Any? = ReflectionHelpers.getField(card, "beat")

    private fun idle(millis: Long) = repeat((millis / 10).toInt()) { Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)) }
}

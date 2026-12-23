package com.callagent.gateway.ui

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.StateListAnimator
import android.animation.ValueAnimator
import android.view.View
import android.view.animation.PathInterpolator

/**
 * The app's few movements, on Material's emphasized curves. Everything ends in
 * the view's normal state, and nothing moves when the user has turned
 * animations off in the system settings.
 */
object Motion {
    /** Settles gently: for things that arrive. */
    val ARRIVE = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
    /** Speeds away: for things that leave. */
    val LEAVE = PathInterpolator(0.3f, 0f, 0.8f, 0.15f)
    /** Slightly past the target and back, for something let go by hand. */
    val SPRING = PathInterpolator(0.34f, 1.3f, 0.64f, 1f)

    private const val ENTER_MS = 320L

    enum class Enter {
        /** Another tab: no direction. */
        FADE,
        /** Deeper into something. */
        FORWARD,
        /** Back out of it. */
        BACKWARD
    }

    val enabled: Boolean get() = ValueAnimator.areAnimatorsEnabled()

    /** Brings in a page that has just replaced another. */
    fun enter(page: View, how: Enter) {
        settle(page)
        page.translationX = 0f
        page.translationY = 0f
        if (!enabled) return
        val shift = 28f * page.resources.displayMetrics.density
        page.alpha = 0f
        when (how) {
            Enter.FADE -> page.translationY = shift / 3
            Enter.FORWARD -> page.translationX = shift
            Enter.BACKWARD -> page.translationX = -shift
        }
        page.animate().alpha(1f).translationX(0f).translationY(0f)
            .setDuration(ENTER_MS).setInterpolator(ARRIVE).withLayer().start()
    }

    /** Comes up from below: a new record, a step that has just appeared. */
    fun rise(view: View, distance: Float = 36f) {
        settle(view)
        view.translationY = 0f
        if (!enabled) return
        view.alpha = 0f
        view.translationY = distance * view.resources.displayMetrics.density
        view.animate().alpha(1f).translationY(0f).setDuration(ENTER_MS).setInterpolator(ARRIVE).start()
    }

    /** Shows or hides [view] with a short fade and rise; safe to repeat. */
    fun reveal(view: View, visible: Boolean, rise: Float = 12f) {
        // Said again while it is still on its way, too.
        if (view.getTag(REVEAL_TAG) == visible) return
        val target = if (visible) View.VISIBLE else View.GONE
        if (!enabled || !view.isAttachedToWindow || !visible && !view.isLaidOut || view.visibility == target) {
            place(view, visible)
            return
        }
        view.setTag(REVEAL_TAG, visible)
        val shift = rise * view.resources.displayMetrics.density
        view.animate().cancel()
        if (visible) {
            view.alpha = 0f
            view.translationY = shift
            view.visibility = View.VISIBLE
            view.animate().alpha(1f).translationY(0f).setStartDelay(0L).setDuration(240L).setInterpolator(ARRIVE).withEndAction(null).start()
        } else {
            view.animate().alpha(0f).translationY(shift).setStartDelay(0L).setDuration(140L).setInterpolator(LEAVE)
                .withEndAction { place(view, false) }.start()
        }
    }

    /** What [reveal] ends in, at once; whatever it was still doing stops. */
    fun place(view: View, visible: Boolean) {
        settle(view)
        view.translationY = 0f
        view.setTag(REVEAL_TAG, visible)
        view.visibility = if (visible) View.VISIBLE else View.GONE
    }

    /** A key or button that gives a little under the finger. */
    fun press(view: View, scale: Float = 0.92f) {
        fun to(value: Float, duration: Long) = ObjectAnimator.ofPropertyValuesHolder(view,
            PropertyValuesHolder.ofFloat(View.SCALE_X, value), PropertyValuesHolder.ofFloat(View.SCALE_Y, value)
        ).setDuration(duration)
        view.stateListAnimator = StateListAnimator().apply {
            addState(intArrayOf(android.R.attr.state_pressed), to(scale, 60L))
            addState(intArrayOf(), to(1f, 220L).apply { interpolator = SPRING })
        }
    }

    private fun settle(view: View) {
        view.animate().cancel()
        view.animate().setStartDelay(0L).withEndAction(null)
        view.alpha = 1f
    }

    private val REVEAL_TAG = com.callagent.gateway.R.id.motion_revealed
}

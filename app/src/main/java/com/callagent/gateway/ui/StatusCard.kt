package com.callagent.gateway.ui

import android.animation.ArgbEvaluator
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import com.callagent.gateway.R
import com.callagent.gateway.ui.GatewayHealth.Tone
import com.google.android.material.button.MaterialButton
import com.google.android.material.textview.MaterialTextView
import com.google.android.material.R as MaterialR

/**
 * The large card at the top of the status page. It is updated in place: a new
 * state changes the colors and the words, and a slow beat behind the picture
 * means that something is still on its way.
 */
class StatusCard(context: Context, private val onAction: (GatewayHealth.Action) -> Unit, onOpen: (GatewayHealth.Page) -> Unit) : LinearLayout(context) {
    private val fill = GradientDrawable().apply { cornerRadius = GatewayUi.dp(context, 28).toFloat() }
    private val halo = View(context).apply { background = oval(); alpha = 0f }
    private val icon = ImageView(context).apply {
        background = oval()
        val inset = GatewayUi.dp(context, 14)
        setPadding(inset, inset, inset, inset)
    }
    private val headline: TextView = MaterialTextView(context).apply {
        setTextAppearance(MaterialR.style.TextAppearance_Material3_HeadlineSmall)
        ViewCompat.setAccessibilityHeading(this, true)
    }
    private val detail: TextView = MaterialTextView(context).apply {
        setTextAppearance(MaterialR.style.TextAppearance_Material3_BodyMedium)
        setPadding(0, GatewayUi.dp(context, 4), 0, 0)
    }
    private val button = MaterialButton(context).apply {
        isAllCaps = false
        minHeight = GatewayUi.dp(context, 48)
        cornerRadius = GatewayUi.dp(context, 24)
        visibility = View.GONE
    }
    private var shown: GatewayHealth.State? = null
    private var fillColor = 0
    private var colors: ValueAnimator? = null
    private var beat: ObjectAnimator? = null
    /** False on another tab and with the screen off, where this phone spends its days: nothing beats then. */
    private var onScreen = false

    init {
        orientation = VERTICAL
        val pad = GatewayUi.dp(context, 20)
        setPadding(pad, pad, pad, pad)
        background = RippleDrawable(ColorStateList.valueOf(
            GatewayUi.color(context, MaterialR.attr.colorOnSurface) and 0x1FFFFFFF), fill, null)
        isClickable = true
        isFocusable = true
        setOnClickListener {
            shown?.let { if (it.action == GatewayHealth.Action.NONE) onOpen(it.opens) else onAction(it.action) }
        }
        val row = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        val picture = FrameLayout(context).apply {
            clipChildren = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(halo, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(icon, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        row.addView(picture, LayoutParams(GatewayUi.dp(context, 56), GatewayUi.dp(context, 56)).apply { marginEnd = GatewayUi.dp(context, 16) })
        row.addView(LinearLayout(context).apply {
            orientation = VERTICAL
            addView(headline)
            addView(detail)
        }, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.clipChildren = false
        clipChildren = false
        clipToPadding = false
        addView(row)
        addView(button, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = GatewayUi.dp(context, 12)
        })
    }

    fun show(state: GatewayHealth.State) {
        if (state == shown) return
        val first = shown == null
        val toneChanged = shown?.tone != state.tone
        shown = state
        if (toneChanged) paint(state.tone, animate = !first)
        if (headline.text.toString() != state.headline) {
            headline.text = state.headline
            if (!first) Motion.rise(headline, 8f)
        }
        detail.text = state.detail
        button.text = state.actionLabel
        button.setOnClickListener { onAction(state.action) }
        button.visibility = if (state.actionLabel == null) View.GONE else View.VISIBLE
        pulse(state.tone == Tone.WORKING)
    }

    private fun paint(tone: Tone, animate: Boolean) {
        val (container, onContainer, picture) = when (tone) {
            Tone.GOOD -> Triple(MaterialR.attr.colorPrimaryContainer, MaterialR.attr.colorOnPrimaryContainer, R.drawable.ic_ui_check)
            Tone.WORKING -> Triple(MaterialR.attr.colorTertiaryContainer, MaterialR.attr.colorOnTertiaryContainer, R.drawable.ic_ui_refresh)
            Tone.ATTENTION -> Triple(MaterialR.attr.colorErrorContainer, MaterialR.attr.colorOnErrorContainer, R.drawable.ic_ui_info)
            Tone.SETUP -> Triple(MaterialR.attr.colorSecondaryContainer, MaterialR.attr.colorOnSecondaryContainer, R.drawable.ic_ui_server)
        }
        val target = GatewayUi.color(context, container)
        val ink = GatewayUi.color(context, onContainer)
        colors?.cancel()
        colors = null
        if (animate && Motion.enabled && onScreen) {
            // From the color it has now, which may be half way to the last one.
            colors = ValueAnimator.ofObject(ArgbEvaluator(), fillColor, target).setDuration(320L).apply {
                addUpdateListener { fill(it.animatedValue as Int) }
                start()
            }
        } else fill(target)
        headline.setTextColor(ink)
        detail.setTextColor(ink)
        icon.setImageResource(picture)
        icon.imageTintList = ColorStateList.valueOf(target)
        (icon.background as GradientDrawable).setColor(ink)
        (halo.background as GradientDrawable).setColor(ink)
        button.backgroundTintList = ColorStateList.valueOf(ink)
        button.setTextColor(target)
    }

    private fun fill(color: Int) {
        fillColor = color
        fill.setColor(color)
    }

    private fun pulse(on: Boolean) {
        if (!on || !Motion.enabled || !onScreen) {
            beat?.cancel()
            beat = null
            halo.alpha = 0f
            return
        }
        if (beat != null) return
        beat = ObjectAnimator.ofPropertyValuesHolder(halo,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.5f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.5f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 0.3f, 0f)).apply {
            duration = 1600L
            repeatCount = ValueAnimator.INFINITE
            interpolator = Motion.ARRIVE
            start()
        }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        setOnScreen(isVisible)
    }

    override fun onDetachedFromWindow() {
        setOnScreen(false)
        super.onDetachedFromWindow()
    }

    private fun setOnScreen(on: Boolean) {
        if (on == onScreen) return
        onScreen = on
        if (!on) colors?.end()
        pulse(shown?.tone == Tone.WORKING)
    }

    private fun oval() = GradientDrawable().apply { shape = GradientDrawable.OVAL }
}

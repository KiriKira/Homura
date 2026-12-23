package com.callagent.gateway.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.textview.MaterialTextView
import com.google.android.material.R as MaterialR

/** One radio link in half a row: its name, signal bars, and what it is connected to. */
@SuppressLint("ViewConstructor")
class SignalCard(context: Context, private val name: String, start: Boolean, onClick: () -> Unit) : LinearLayout(context) {
    private val bars = Bars(context)
    /** Network and operator, e.g. "5G · 中国移动". */
    val valueView: TextView = GatewayUi.title(context, "—").apply { maxLines = 1 }
    private val detail = GatewayUi.subtitle(context, "")

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(GatewayUi.dp(context, 16), GatewayUi.dp(context, 14), GatewayUi.dp(context, 16), GatewayUi.dp(context, 14))
        background = GatewayUi.rowTileBackground(context, start = start, end = !start, first = true, last = false)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(MaterialTextView(context).apply {
                text = name
                setTextAppearance(MaterialR.style.TextAppearance_Material3_LabelLarge)
                setTextColor(GatewayUi.color(context, MaterialR.attr.colorOnSurfaceVariant))
            }, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(bars, LayoutParams(GatewayUi.dp(context, 22), GatewayUi.dp(context, 18)))
        })
        addView(valueView.apply { setPadding(0, GatewayUi.dp(context, 8), 0, 0) })
        addView(detail)
    }

    /** [level] is 0 to 4, or null when there is no link to measure. */
    fun show(level: Int?, value: String, note: String) {
        bars.show(level)
        if (valueView.text.toString() != value) valueView.text = value
        if (detail.text.toString() != note) detail.text = note
        contentDescription = listOf(name, value, note).filter { it.isNotBlank() }.joinToString("，")
    }

    private class Bars(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val on = GatewayUi.color(context, androidx.appcompat.R.attr.colorPrimary)
        private val off = GatewayUi.color(context, MaterialR.attr.colorOutlineVariant)
        private var level = 0

        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

        fun show(value: Int?) {
            val next = (value ?: 0).coerceIn(0, COUNT)
            if (next != level) { level = next; invalidate() }
        }

        override fun onDraw(canvas: Canvas) {
            val gap = width * 0.1f
            val bar = (width - gap * (COUNT - 1)) / COUNT
            for (index in 0 until COUNT) {
                val left = index * (bar + gap)
                val top = height * (1f - (index + 1f) / COUNT * 0.8f - 0.2f)
                paint.color = if (index < level) on else off
                canvas.drawRoundRect(left, top, left + bar, height.toFloat(), bar / 2, bar / 2, paint)
            }
        }
    }

    private companion object { const val COUNT = 4 }
}

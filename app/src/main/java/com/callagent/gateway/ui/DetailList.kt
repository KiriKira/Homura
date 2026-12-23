package com.callagent.gateway.ui

import android.content.Context
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.textview.MaterialTextView
import com.google.android.material.R as MaterialR

/** Names and values in two columns, for the detail dialogs. Rows can be added while it is shown. */
class DetailList(context: Context) : LinearLayout(context) {
    private val text = StringBuilder()

    init {
        orientation = VERTICAL
        setPadding(GatewayUi.dp(context, 24), GatewayUi.dp(context, 8), GatewayUi.dp(context, 24), GatewayUi.dp(context, 8))
    }

    /** Everything shown so far, for the clipboard. */
    val plainText: String get() = text.toString().trim()

    fun section(title: String) {
        text.append("\n").append(title).append("\n")
        addView(line(title, MaterialR.style.TextAppearance_Material3_TitleSmall, androidx.appcompat.R.attr.colorPrimary)
            .apply { setPadding(0, GatewayUi.dp(context, 14), 0, GatewayUi.dp(context, 4)) })
    }

    fun row(name: String, value: String) {
        val shown = value.ifBlank { "—" }
        text.append(name).append("：").append(shown).append("\n")
        addView(LinearLayout(context).apply {
            setPadding(0, GatewayUi.dp(context, 3), 0, GatewayUi.dp(context, 3))
            addView(line(name, MaterialR.style.TextAppearance_Material3_BodyMedium, MaterialR.attr.colorOnSurfaceVariant),
                LayoutParams(GatewayUi.dp(context, 88), LayoutParams.WRAP_CONTENT))
            addView(line(shown, MaterialR.style.TextAppearance_Material3_BodyMedium, MaterialR.attr.colorOnSurface)
                .apply { setTextIsSelectable(true) }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        })
    }

    fun rows(rows: List<Pair<String, String>>) = rows.forEach { (name, value) -> row(name, value) }

    /** A passage of its own, e.g. the text of a message. */
    fun passage(value: String) {
        text.append(value).append("\n\n")
        addView(line(value, MaterialR.style.TextAppearance_Material3_BodyLarge, MaterialR.attr.colorOnSurface).apply {
            setTextIsSelectable(true)
            background = GatewayUi.tileBackground(context, GatewayUi.Position.SINGLE, MaterialR.attr.colorSurfaceContainerHighest)
            val pad = GatewayUi.dp(context, 16)
            setPadding(pad, pad, pad, pad)
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = GatewayUi.dp(context, 12) })
    }

    private fun line(value: String, style: Int, colorAttr: Int): TextView = MaterialTextView(context).apply {
        text = value
        setTextAppearance(style)
        setTextColor(GatewayUi.color(context, colorAttr))
    }
}

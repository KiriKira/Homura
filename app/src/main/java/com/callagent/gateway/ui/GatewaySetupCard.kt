package com.callagent.gateway.ui

import android.content.res.ColorStateList
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import com.callagent.gateway.R
import com.callagent.gateway.ui.GatewaySetupChecklist.Action
import com.callagent.gateway.ui.GatewaySetupChecklist.Status
import com.callagent.gateway.ui.GatewaySetupChecklist.StepId
import com.google.android.material.button.MaterialButton
import com.google.android.material.R as MaterialR

/** The steps and notices that still want something from the user; nothing at all when all is well. */
class GatewaySetupCard(
    private val container: LinearLayout,
    private val onAction: (Action) -> Unit
) {
    private data class Shown(val steps: List<GatewaySetupChecklist.Step>, val notes: List<String>)
    private var rendered: Shown? = null

    fun render(steps: List<GatewaySetupChecklist.Step>, notes: List<String>) {
        val next = Shown(steps, notes)
        if (next == rendered) return
        val known = rendered?.steps?.map { it.id }.orEmpty().toSet()
        val first = rendered == null
        rendered = next
        val context = container.context
        container.removeAllViews()
        val count = steps.size + notes.size
        if (count == 0) return
        val optionalOnly = notes.isEmpty() && steps.all { it.status == Status.OPTIONAL }
        container.addView(GatewayUi.groupHeader(context, if (optionalOnly) "可选" else "待处理").also {
            ViewCompat.setAccessibilityHeading(it, true)
        })
        notes.forEachIndexed { index, note ->
            container.addView(GatewayUi.tile(context, GatewayUi.position(index, count), note, icon = R.drawable.ic_ui_info).apply {
                ((getChildAt(1) as LinearLayout).getChildAt(0) as android.widget.TextView).apply {
                    maxLines = 6
                    setTextAppearance(MaterialR.style.TextAppearance_Material3_BodyMedium)
                    setTextColor(GatewayUi.color(context, androidx.appcompat.R.attr.colorError))
                }
            })
        }
        steps.forEachIndexed { index, step ->
            val tile = stepTile(step, GatewayUi.position(notes.size + index, count))
            container.addView(tile)
            if (!first && step.id !in known) Motion.rise(tile, 16f)
        }
    }

    private fun stepTile(step: GatewaySetupChecklist.Step, position: GatewayUi.Position): View {
        val context = container.context
        val tile = GatewayUi.tile(context, position, step.title, summary = step.detail, icon = when (step.id) {
            StepId.PAIR -> R.drawable.ic_ui_server
            StepId.SIMS -> R.drawable.ic_ui_sim
            StepId.BACKGROUND -> R.drawable.ic_ui_battery
            StepId.VOICE -> R.drawable.call_ui_phone
        })
        val label = step.actionLabel ?: return tile
        // Below the words, so that neither is squeezed on a narrow phone.
        (tile.getChildAt(1) as LinearLayout).addView(MaterialButton(context, null,
            if (step.status == Status.NEXT) MaterialR.attr.materialButtonStyle
            else MaterialR.attr.materialButtonTonalStyle).apply {
            if (step.action == Action.START_VOICE) id = R.id.btnStartGatewayDiagnostics
            text = label
            isAllCaps = false
            minHeight = GatewayUi.dp(context, 48)
            cornerRadius = GatewayUi.dp(context, 24)
            if (step.status == Status.NEXT) {
                backgroundTintList = ColorStateList.valueOf(GatewayUi.color(context, androidx.appcompat.R.attr.colorPrimary))
            }
            setOnClickListener { onAction(step.action) }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = GatewayUi.dp(context, 8)
        })
        return tile
    }
}

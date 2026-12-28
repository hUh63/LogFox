package com.f0x1d.logfox.adb

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.R
import com.google.android.material.color.MaterialColors

/**
 * Thin connector between the step badges, so the list reads as one timeline (Stellar-style)
 * instead of seven unrelated rows. Drawn from the bottom of a badge to the top of the next one,
 * which keeps it valid for rows whose height changes when an action button appears.
 */
class AdbTimelineDecoration(context: Context) : RecyclerView.ItemDecoration() {

    private val density = context.resources.displayMetrics.density

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
    }

    override fun onDraw(canvas: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        val count = parent.adapter?.itemCount ?: return
        if (count < 2) return

        paint.color = MaterialColors.getColor(
            parent,
            com.google.android.material.R.attr.colorOutlineVariant,
            0x33888888,
        )

        for (index in 0 until count - 1) {
            val holder = parent.findViewHolderForAdapterPosition(index) ?: continue
            val nextHolder = parent.findViewHolderForAdapterPosition(index + 1) ?: continue

            val badge = holder.itemView.findViewById<View>(R.id.adb_step_badge) ?: continue
            val nextBadge = nextHolder.itemView.findViewById<View>(R.id.adb_step_badge) ?: continue

            val startY = holder.itemView.top + badge.bottom + 3f * density
            val endY = nextHolder.itemView.top + nextBadge.top - 3f * density
            if (endY <= startY) continue

            val x = holder.itemView.left + badge.left + badge.width / 2f
            canvas.drawLine(x, startY, x, endY, paint)
        }
    }
}

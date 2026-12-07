package com.f0x1d.logfox.feature.logging.presentation.view.loglevel

import android.content.Context
import android.content.res.ColorStateList
import android.util.AttributeSet
import com.f0x1d.logfox.feature.logging.api.model.LogLevel
import com.google.android.material.textview.MaterialTextView

class LogLevelView(context: Context, attributeSet: AttributeSet) : MaterialTextView(context, attributeSet) {

    // Colors are resolved once per level instead of on every bind: a row rebind called
    // getColor() twice and allocated a ColorStateList even when the level had not changed,
    // and list scrolling rebinds a row on every frame.
    private val backgrounds = HashMap<LogLevel, ColorStateList>(LogLevel.entries.size)
    private val foregrounds = HashMap<LogLevel, Int>(LogLevel.entries.size)

    /** The level currently painted, so a rebind with the same level does no work at all. */
    private var appliedLevel: LogLevel? = null

    var logLevel: LogLevel? = null
        set(value) {
            if (field == value) return

            field = value
            updateView()
        }

    private fun updateView() {
        val level = logLevel ?: return

        if (appliedLevel == level) return

        appliedLevel = level
        text = level.letter

        backgroundTintList = backgrounds.getOrPut(level) {
            ColorStateList.valueOf(context.getColor(level.backgroundColorId))
        }

        setTextColor(
            foregrounds.getOrPut(level) { context.getColor(level.foregroundColorId) },
        )
    }
}

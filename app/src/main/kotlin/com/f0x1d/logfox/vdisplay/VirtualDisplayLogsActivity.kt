package com.f0x1d.logfox.vdisplay

import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.f0x1d.logfox.feature.logging.api.domain.GetLogsFlowUseCase
import com.f0x1d.logfox.feature.logging.api.model.LogLine
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

/**
 * The log window that lives on the virtual display.
 *
 * It is deliberately a plain scrolling text view instead of the full logs screen: this surface
 * is never touched by the user (it is on a display the phone does not show), so it only has to
 * render the newest lines cheaply and stay current. Reusing `LogsFragment` would drag in
 * selection, filters, notes and a toolbar that cannot be reached from there.
 *
 * Colour and size are fixed because nothing on this display can be themed by the user.
 */
@AndroidEntryPoint
class VirtualDisplayLogsActivity : AppCompatActivity() {

    @Inject
    lateinit var getLogsFlowUseCase: GetLogsFlowUseCase

    private lateinit var scrollView: ScrollView
    private lateinit var textView: TextView

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    // Rendering is skipped when neither end of the window moved: a tick that only changed an
    // older line's continuation does not need a full rebuild
    private var renderedFirstId = -1L
    private var renderedLastId = -1L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.setBackgroundDrawable(ColorDrawable(BACKGROUND))

        textView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = TEXT_SIZE_SP
            setTextColor(TEXT_COLOR)
            setPadding(PADDING_PX, PADDING_PX, PADDING_PX, PADDING_PX)
            setTextIsSelectable(false)
        }

        scrollView = ScrollView(this).apply {
            addView(
                textView,
                android.view.ViewGroup.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )

            setBackgroundColor(BACKGROUND)
        }

        setContentView(scrollView)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                getLogsFlowUseCase().collect { lines -> render(lines) }
            }
        }
    }

    private fun render(lines: List<LogLine>) {
        if (lines.isEmpty()) return

        val from = (lines.size - MAX_LINES).coerceAtLeast(0)
        val firstId = lines[from].id
        val lastId = lines.last().id

        if (firstId == renderedFirstId && lastId == renderedLastId) return

        val builder = StringBuilder((lines.size - from) * 96)

        for (index in from until lines.size) {
            appendLine(builder, lines[index])

            builder.append('\n')
        }

        renderedFirstId = firstId
        renderedLastId = lastId

        textView.text = builder

        // Following the tail is the only useful behaviour on a display nobody can scroll
        scrollView.post { scrollView.fullScroll(View.FOCUS_DOWN) }
    }

    private fun appendLine(builder: StringBuilder, line: LogLine) {
        builder.append(timeFormat.format(Date(line.dateAndTime)))
        builder.append(' ')
        builder.append(line.level.name.first())
        builder.append('/')
        builder.append(line.tag)
        builder.append(": ")
        builder.append(line.content)
    }

    private companion object {
        const val MAX_LINES = 400
        const val TEXT_SIZE_SP = 9f
        const val PADDING_PX = 12
        const val BACKGROUND = 0xFF000000.toInt()
        const val TEXT_COLOR = 0xFFB0BEC5.toInt()
    }
}

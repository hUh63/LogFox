package com.f0x1d.logfox.feature.logging.presentation.view.fastscroll

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.feature.logging.presentation.R

/**
 * Draggable fast-scroll thumb drawn over a [RecyclerView].
 *
 * The log list has no row cap (a busy device holds hundreds of thousands of lines), where the
 * platform scrollbar is a few pixels wide, cannot be grabbed and only moves by flinging the
 * content. This bar maps the vertical position of the thumb directly onto an adapter position
 * with `scrollToPositionWithOffset`, which is O(1) no matter how long the list is.
 *
 * Behavior:
 *  * a list shorter than [MIN_ITEMS] gets no thumb at all (and the bar takes no touches);
 *  * the thumb fades in on user scrolling/dragging and fades out [HIDE_DELAY_MS] after it;
 *  * only the strip at the end edge ([logs_fast_scroll_touch_width][R.dimen.logs_fast_scroll_touch_width])
 *    is grabbed - every other touch is handed back to the list by returning `false` from
 *    `ACTION_DOWN` (the CoordinatorLayout then dispatches it to the child below, i.e. the list);
 *  * RTL mirrors the strip to the left edge;
 *  * nothing is kept alive from a detached view: the listeners live on the list, so they are
 *    removed in `onViewDetachedFromWindow`.
 */
class FastScrollBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = resolveThemeColor(
            attributeRes = android.R.attr.colorPrimary,
            fallback = Color.GRAY,
        )
    }

    private val thumbWidth = resources.getDimensionPixelSize(R.dimen.logs_fast_scroll_thumb_width)
    private val touchWidth = resources.getDimensionPixelSize(R.dimen.logs_fast_scroll_touch_width)
    private val minThumbHeight =
        resources.getDimensionPixelSize(R.dimen.logs_fast_scroll_min_thumb_height).toFloat()

    /** Where the pill currently is in view coordinates; empty = nothing to draw. */
    private val thumbRect = RectF()

    /** Finger position inside the pill at the moment it was grabbed. */
    private var dragOffset = 0f

    private var recyclerView: RecyclerView? = null
    private var observedAdapter: RecyclerView.Adapter<*>? = null
    private var listenersRegistered = false
    private var updatePosted = false

    /**
     * True from the moment the thumb is touched until the finger is lifted.
     *
     * The screen reads it to keep the list from following its tail while the thumb is held.
     */
    var isDragging: Boolean = false
        private set

    /** Called with `true` when a drag starts and `false` when it ends. */
    var onDragStateChanged: ((Boolean) -> Unit)? = null

    private val hideRunnable = Runnable {
        // A drag in progress keeps the thumb on screen (see scheduleHide)
        if (!isDragging) {
            setExposedToAccessibility(false)
            animate().alpha(0f).setDuration(FADE_OUT_MS).start()
        }
    }

    private val updateRunnable = Runnable {
        updatePosted = false
        updateThumb()
    }

    private val adapterObserver = object : RecyclerView.AdapterDataObserver() {
        // Filtering, clearing and the incremental append/evict ticks all change the count, and a
        // thumb that was measured against the previous count is at the wrong place
        override fun onChanged() = postUpdate()

        override fun onItemRangeInserted(positionStart: Int, itemCount: Int) = postUpdate()

        override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) = postUpdate()

        override fun onItemRangeMoved(fromPosition: Int, toPosition: Int, itemCount: Int) = postUpdate()
    }

    private val scrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
            updateThumb()

            // A list that follows its tail scrolls itself several times per second; flashing the
            // thumb for those kept it permanently on screen
            if (isDragging || recyclerView.scrollState != RecyclerView.SCROLL_STATE_IDLE) flash()
        }

        override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
            // Finger off and the fling is over: fade out unless the list scrolls again
            if (newState == RecyclerView.SCROLL_STATE_IDLE && !isDragging) scheduleHide()
        }
    }

    private val isRtl: Boolean
        get() = layoutDirection == LAYOUT_DIRECTION_RTL

    init {
        setWillNotDraw(false)

        // Same as the platform scrollbars: the thumb exists while something is scrolling, not
        // because the list happens to be on screen
        alpha = 0f
        setExposedToAccessibility(false)

        addOnAttachStateChangeListener(object : OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                registerListeners()
                updateThumb()
            }

            override fun onViewDetachedFromWindow(v: View) {
                // The listeners live on the list, which outlives this view while the screen is
                // being rebuilt: a detached bar must stop listening (and stop animating)
                unregisterListeners()
                removeCallbacks(hideRunnable)
                animate().cancel()
                alpha = 0f
                setExposedToAccessibility(false)

                // A drag that is still going when the view goes away (a rotation with the thumb
                // held, a screen being torn down) has to be *reported* as ended: the screen keeps
                // "the user is dragging, do not follow the tail" in its own state, and leaving it
                // there after the bar is gone is a list that silently stopped following new rows.
                //
                // The host is tearing its view binding down at this very moment (the fragment's
                // onDestroyView has already run), so an owner that reads its binding from the
                // callback can fail: failing to deliver this one notification is a state that
                // recovers on the next scroll, a crash in the middle of a rotation is not.
                val wasDragging = isDragging

                isDragging = false

                if (wasDragging) runCatching { onDragStateChanged?.invoke(false) }
            }
        })
    }

    /**
     * Binds this bar to [recyclerView].
     *
     * Has to be called again for a re-created view: the view binding - and with it this view -
     * is new after a rotation, and so is the list it scrolls.
     */
    fun attach(recyclerView: RecyclerView) {
        if (this.recyclerView !== recyclerView) {
            unregisterListeners()
            this.recyclerView = recyclerView
        }

        registerListeners()
        updateThumb()
    }

    private fun registerListeners() {
        val recycler = recyclerView ?: return

        if (listenersRegistered) return

        listenersRegistered = true
        recycler.addOnScrollListener(scrollListener)

        // Remembered separately: the observer has to be removed from the adapter it was added
        // to, and `recyclerView.adapter` may be a different one by then
        recycler.adapter?.let { adapter ->
            observedAdapter = adapter
            adapter.registerAdapterDataObserver(adapterObserver)
        }
    }

    private fun unregisterListeners() {
        if (listenersRegistered) {
            listenersRegistered = false
            recyclerView?.removeOnScrollListener(scrollListener)
        }

        observedAdapter?.let { adapter ->
            runCatching { adapter.unregisterAdapterDataObserver(adapterObserver) }
        }

        observedAdapter = null
    }

    private fun postUpdate() {
        // Not during a layout pass: the scroll metrics of a list that is being laid out still
        // belong to the previous frame
        if (updatePosted || !isAttachedToWindow) return

        updatePosted = true
        post(updateRunnable)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // wrap_content is the strip alone; the layout uses match_parent, i.e. the whole list
        // area, so a touch anywhere else can be handed back to the list (see onTouchEvent)
        val measuredWidth = resolveSize(touchWidth, widthMeasureSpec)
        val measuredHeight = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            suggestedMinimumHeight
        } else {
            MeasureSpec.getSize(heightMeasureSpec)
        }

        setMeasuredDimension(measuredWidth, measuredHeight)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateThumb()
    }

    override fun onDraw(canvas: Canvas) {
        if (thumbRect.isEmpty) return

        val radius = thumbRect.width() / 2f
        canvas.drawRoundRect(thumbRect, radius, radius, thumbPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val recycler = recyclerView ?: return false

        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            // Only a visible thumb, and only inside its own strip. Returning false here is what
            // keeps the rest of the list untouched: the CoordinatorLayout then dispatches the
            // very same event to the next child below this view, which is the RecyclerView
            if (alpha == 0f || !isInsideStrip(event.x)) return false
        }

        val layoutManager = recycler.layoutManager as? LinearLayoutManager ?: return false
        val items = recycler.adapter?.itemCount ?: 0

        if (items < MIN_ITEMS) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val grabbedThumb = !thumbRect.isEmpty &&
                    event.y >= thumbRect.top &&
                    event.y <= thumbRect.bottom

                dragOffset = if (grabbedThumb) event.y - thumbRect.top else thumbRect.height() / 2f

                isDragging = true
                removeCallbacks(hideRunnable)
                animate().cancel()
                alpha = 1f
                setExposedToAccessibility(true)
                onDragStateChanged?.invoke(true)

                // A tap in the track (not on the pill) jumps there, the way a desktop
                // scrollbar does
                if (!grabbedThumb) dragTo(layoutManager, items, event.y)

                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!isDragging) return false

                dragTo(layoutManager, items, event.y)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!isDragging) return false

                isDragging = false
                onDragStateChanged?.invoke(false)
                scheduleHide()

                return true
            }
        }

        return false
    }

    /** The grab strip hugs the end edge: right in LTR, left in RTL. */
    private fun isInsideStrip(x: Float): Boolean = if (isRtl) {
        x <= paddingLeft + touchWidth
    } else {
        x >= width - paddingRight - touchWidth
    }

    private fun dragTo(layoutManager: LinearLayoutManager, items: Int, y: Float) {
        val listHeight = height - paddingTop - paddingBottom
        val thumbHeight = if (thumbRect.isEmpty) minThumbHeight else thumbRect.height()
        val track = (listHeight - thumbHeight).coerceAtLeast(1f)
        val ratio = ((y - paddingTop - dragOffset) / track).coerceIn(0f, 1f)
        val position = (ratio * (items - 1)).toInt().coerceIn(0, items - 1)

        // Position based, not pixel based: there is no scrollable pixel range to compute, which
        // is what makes this O(1) for a list of a few hundred thousand rows
        layoutManager.scrollToPositionWithOffset(position, 0)
    }

    private fun updateThumb() {
        val recycler = recyclerView
        val listHeight = height - paddingTop - paddingBottom
        val items = recycler?.adapter?.itemCount ?: 0

        val range = recycler?.computeVerticalScrollRange() ?: 0
        val extent = recycler?.computeVerticalScrollExtent() ?: 0
        val offset = recycler?.computeVerticalScrollOffset() ?: 0
        val scrollable = range - extent

        // A short list can be scrolled by hand: no thumb, and no touches taken from the rows
        if (recycler == null || listHeight <= 0 || items < MIN_ITEMS || scrollable <= 0) {
            if (!thumbRect.isEmpty) {
                thumbRect.setEmpty()
                invalidate()
            }

            hideNow()
            return
        }

        val thumbHeight = (listHeight.toFloat() * extent / range)
            .coerceIn(minThumbHeight, listHeight.toFloat())
        val track = (listHeight - thumbHeight).coerceAtLeast(0f)
        val ratio = (offset.toFloat() / scrollable).coerceIn(0f, 1f)
        val top = paddingTop + track * ratio

        val centerX = if (isRtl) {
            paddingLeft + touchWidth / 2f
        } else {
            width - paddingRight - touchWidth / 2f
        }

        thumbRect.set(centerX - thumbWidth / 2f, top, centerX + thumbWidth / 2f, top + thumbHeight)

        invalidate()
    }

    private fun flash() {
        if (alpha < 1f) {
            animate().cancel()
            animate().alpha(1f).setDuration(FADE_IN_MS).start()
        }

        setExposedToAccessibility(true)
        scheduleHide()
    }

    /**
     * The bar covers the whole list (that is how a touch outside the strip is handed back to the
     * rows), and an accessibility node of that size would swallow the focus of everything under
     * it. It is therefore only exposed while the thumb is really on screen.
     */
    private fun setExposedToAccessibility(exposed: Boolean) {
        val value = if (exposed) IMPORTANT_FOR_ACCESSIBILITY_YES else IMPORTANT_FOR_ACCESSIBILITY_NO

        if (importantForAccessibility != value) importantForAccessibility = value
    }

    private fun scheduleHide() {
        removeCallbacks(hideRunnable)

        if (isDragging) return

        postDelayed(hideRunnable, HIDE_DELAY_MS)
    }

    private fun hideNow() {
        if (alpha == 0f) return

        removeCallbacks(hideRunnable)
        animate().cancel()
        alpha = 0f
        setExposedToAccessibility(false)
    }

    private fun resolveThemeColor(attributeRes: Int, fallback: Int): Int {
        val value = TypedValue()

        if (!context.theme.resolveAttribute(attributeRes, value, true)) return fallback

        return if (value.resourceId != 0) {
            ContextCompat.getColor(context, value.resourceId)
        } else {
            value.data
        }
    }

    private companion object {
        /**
         * Below this row count a list is short enough to scroll by hand, and a thumb would only
         * take touches away from the rows
         */
        const val MIN_ITEMS = 50

        /** How long the thumb stays after the last scroll/drag before it fades out. */
        const val HIDE_DELAY_MS = 1_200L

        const val FADE_IN_MS = 90L
        const val FADE_OUT_MS = 250L
    }
}

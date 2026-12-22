package com.f0x1d.logfox.core.recycler

import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator

/**
 * Tuning for a list whose whole content is swapped at once (a new snapshot per query, page or
 * sort order) instead of growing at the tail like the log list.
 *
 * Three things are switched off/on, none of them changes what is drawn:
 *
 * 1. `setHasFixedSize(true)` - the list fills a slot the adapter cannot resize (it is
 *    `match_parent` or `0dp` + weight in every caller), so the `requestLayout()` a
 *    `notifyDataSetChanged()` / `notifyItemRangeInserted()` triggers on every submission used to
 *    walk the whole hierarchy for nothing. **Only call this on a list whose height and width are
 *    fixed by the parent** - with `wrap_content` the list would stop growing.
 * 2. `supportsChangeAnimations = false` - a row whose content changed (a crash count, a note
 *    timestamp) was cross-faded by [androidx.recyclerview.widget.DefaultItemAnimator], which
 *    inflates a second copy of the row for the animation. Add/remove/move animations stay.
 * 3. `setItemViewCacheSize(cacheSize)` - a scrolled-out row is re-bound (strings, Glide request,
 *    date formatting) when it comes back; keeping a few more detached views around makes short
 *    back-and-forth scrolling free. The default is 2.
 *
 * `itemAnimator == null` (the log list) is a no-op, so this is safe to call on any list.
 */
fun RecyclerView.setupForWholeListUpdates(cacheSize: Int = DEFAULT_LIST_VIEW_CACHE_SIZE) {
    setHasFixedSize(true)
    setItemViewCacheSize(cacheSize)

    (itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
}

/** A handful of off-screen rows per list: enough for a fling-back, small enough for icons. */
private const val DEFAULT_LIST_VIEW_CACHE_SIZE = 4

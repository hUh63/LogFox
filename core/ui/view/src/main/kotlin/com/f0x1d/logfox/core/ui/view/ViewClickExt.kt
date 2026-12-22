package com.f0x1d.logfox.core.ui.view

import android.os.SystemClock
import android.view.Menu
import android.view.MenuItem
import android.view.View

/** A second tap landing inside this window is the same gesture, not a new intent. */
private const val DEFAULT_CLICK_INTERVAL_MS = 450L

/**
 * A click listener that drops taps arriving within [intervalMs] of the previous accepted one.
 *
 * A quick double tap on a button that opens a dialog, pushes a fragment or starts a terminal
 * command performs the action twice: two dialogs on top of each other, two copies of the screen
 * on the back stack, two file pickers, two `DROPBOX` syncs. The listener is installed once and
 * keeps its own timestamp, so nothing is added to the view hierarchy and no state has to be
 * kept by the caller.
 *
 * Only the *first* tap is delayed by nothing - the accepted tap is dispatched immediately, so
 * the UI never feels slower.
 */
fun View.setThrottledClickListener(
    intervalMs: Long = DEFAULT_CLICK_INTERVAL_MS,
    action: (View) -> Unit,
) {
    var lastAcceptedAt = 0L

    setOnClickListener { view ->
        val now = SystemClock.elapsedRealtime()

        if (lastAcceptedAt != 0L && now - lastAcceptedAt < intervalMs) return@setOnClickListener

        lastAcceptedAt = now

        action(view)
    }
}

/**
 * [setThrottledClickListener] for a menu item: an item that opens a dialog or navigates is as easy
 * to double tap as a button.
 */
fun MenuItem.setThrottledClickListener(
    intervalMs: Long = DEFAULT_CLICK_INTERVAL_MS,
    action: (MenuItem) -> Unit,
) {
    var lastAcceptedAt = 0L

    setOnMenuItemClickListener { item ->
        val now = SystemClock.elapsedRealtime()

        if (lastAcceptedAt != 0L && now - lastAcceptedAt < intervalMs) return@setOnMenuItemClickListener true

        lastAcceptedAt = now

        action(item)

        true
    }
}

/** [MenuItem.setThrottledClickListener] resolved by id, with the null-safety of [setClickListenerOn]. */
fun Menu.setThrottledClickListenerOn(
    id: Int,
    intervalMs: Long = DEFAULT_CLICK_INTERVAL_MS,
    block: (MenuItem) -> Unit,
) {
    findItem(id)?.setThrottledClickListener(intervalMs, block)
}

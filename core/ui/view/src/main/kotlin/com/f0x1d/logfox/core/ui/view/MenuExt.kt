package com.f0x1d.logfox.core.ui.view

import android.view.Menu
import android.view.MenuItem

// findItem(id) returns null when the item is not part of the current menu (a mode-dependent
// item, a stale resource id, ...). Calling setOnMenuItemClickListener on null threw an NPE that
// escaped the render guard and killed the rest of the pass.
fun Menu.setClickListenerOn(id: Int, block: (MenuItem) -> Unit) {
    findItem(id)?.setOnMenuItemClickListener {
        block(it)
        true
    }
}

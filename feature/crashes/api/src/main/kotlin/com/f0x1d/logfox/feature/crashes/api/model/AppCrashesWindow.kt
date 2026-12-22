package com.f0x1d.logfox.feature.crashes.api.model

/**
 * A bounded window of crash rows plus whether the database still had rows past it.
 *
 * The window is what replaces reading the whole crash table: the first frame reads one page and
 * a list that reaches its end asks for a wider window, so the amount of memory held is
 * proportional to what the user scrolled through, not to the history.
 */
data class AppCrashesWindow(
    val crashes: List<AppCrash>,
    val hasMore: Boolean,
)

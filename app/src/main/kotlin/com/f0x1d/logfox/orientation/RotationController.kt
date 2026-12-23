package com.f0x1d.logfox.orientation

import android.app.Activity
import android.app.Application
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import com.f0x1d.logfox.feature.preferences.api.OrientationMode
import java.lang.ref.WeakReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Applies the persisted [OrientationMode] to every activity without touching the manifest:
 * activities keep their own default behaviour and we only call setRequestedOrientation when
 * needed. When the preference changes the new value is pushed to all alive activities right away
 * (on phones the system then rotates them once; see the idempotency check in [applyTo]).
 *
 * Skipped for:
 * - Android 16+ (API 36) on large screens (smallest width >= 600dp): the platform ignores
 *   requested orientations there. The stored value still applies if the same install is later
 *   shown on a phone-sized window.
 * - [com.f0x1d.logfox.vdisplay.VirtualDisplayLogsActivity]: it is launched directly onto the
 *   virtual display, so the phone's orientation preference must not move it.
 */
@Singleton
class RotationController @Inject constructor() : Application.ActivityLifecycleCallbacks {

    @Volatile
    private var mode: OrientationMode = OrientationMode.SENSOR

    private val lock = Any()
    private val activities = ArrayList<WeakReference<Activity>>()
    private var registered = false

    fun bind(application: Application) {
        if (registered) return
        registered = true
        application.registerActivityLifecycleCallbacks(this)
    }

    fun onModeChanged(newMode: OrientationMode) {
        if (newMode == mode) return
        mode = newMode
        val alive = synchronized(lock) { activities.mapNotNull { it.get() } }
        for (activity in alive) {
            if (!activity.isFinishing && !activity.isDestroyed) {
                applyTo(activity)
            }
        }
    }

    /**
     * API 29+ calls this before the activity's `onCreate`, so the orientation can be requested
     * before the first view is inflated. Applied only in [onActivityCreated] (after `onCreate`)
     * an activity that was launched in the "other" orientation - the prefixed mode is portrait
     * but the phone was held sideways, or the reverse - drew one full frame, then was torn down
     * and re-created by the configuration change. That re-creation is what cancelled the view
     * lifecycle scopes in the middle of their first privileged calls (and the previously
     * swallowed cancellation crashed the logs screen). Older releases only get the fallback.
     */
    override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
        applyTo(activity)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        synchronized(lock) {
            activities.removeAll { ref -> ref.get().let { it == null || it === activity } }
            activities.add(WeakReference(activity))
        }
        applyTo(activity)
    }

    override fun onActivityStarted(activity: Activity) {
        applyTo(activity)
    }

    override fun onActivityDestroyed(activity: Activity) {
        synchronized(lock) {
            activities.removeAll { ref -> ref.get().let { it == null || it === activity } }
        }
    }

    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    private fun applyTo(activity: Activity) {
        if (!isEnforcedFor(activity)) return
        val target = targetOrientation(mode)
        // Requested orientation survives recreation, so after the first apply this is a no-op;
        // without it every onActivityStarted would request another configuration change.
        if (activity.requestedOrientation == target) return
        runCatching { activity.requestedOrientation = target }
    }

    private fun isEnforcedFor(activity: Activity): Boolean {
        if (Build.VERSION.SDK_INT >= 36 &&
            activity.resources.configuration.smallestScreenWidthDp >= 600
        ) {
            return false
        }
        return !activity.javaClass.name.endsWith("VirtualDisplayLogsActivity")
    }

    private fun targetOrientation(mode: OrientationMode): Int = when (mode) {
        OrientationMode.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        OrientationMode.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        OrientationMode.SENSOR -> ActivityInfo.SCREEN_ORIENTATION_SENSOR
    }
}

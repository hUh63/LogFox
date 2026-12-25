package com.f0x1d.logfox.core.context

import android.app.Activity
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Build
import androidx.core.app.TaskStackBuilder

const val CRASH_DETAILS_INTENT_ID = 0
const val COPY_CRASH_INTENT_ID = 1
const val STOP_LOGGING_SERVICE_INTENT_ID = 2 // Unused
const val EXIT_APP_INTENT_ID = 3
const val PAUSE_RECORDING_INTENT_ID = 4
const val RESUME_RECORDING_INTENT_ID = 5
const val STOP_RECORDING_INTENT_ID = 6
const val OPEN_APP_INTENT_ID = 7
const val ADB_PAIRING_REMOTE_INPUT_INTENT_ID = 8
const val ADB_PAIRING_OPEN_SETUP_INTENT_ID = 9

// IMMUTABLE: nothing in the app relies on the system filling in extras, while a mutable
// PendingIntent lets any app with notification access inject a clipboard payload
val pendingIntentFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
} else {
    PendingIntent.FLAG_UPDATE_CURRENT
}

/**
 * Only for notification actions carrying a [androidx.core.app.RemoteInput] (API 31+ requires
 * `FLAG_MUTABLE` on such actions, otherwise the system throws
 * "PendingIntents attached to actions with remote inputs must be mutable"). The receiver reads
 * the remote input result from the intent extras, so mutability is required here by the platform.
 */
val mutablePendingIntentFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
} else {
    PendingIntent.FLAG_UPDATE_CURRENT
}

inline fun <reified T : BroadcastReceiver> Context.makeMutableBroadcastPendingIntent(
    id: Int,
    setup: Intent.() -> Unit,
) = PendingIntent.getBroadcast(
    this,
    id,
    Intent(this, T::class.java).also { setup(it) },
    mutablePendingIntentFlags,
)

inline fun <reified T : BroadcastReceiver> Context.makeMutableBroadcastPendingIntent(
    id: Int,
    extras: Bundle = Bundle.EMPTY,
) = makeMutableBroadcastPendingIntent<T>(
    id = id,
    setup = { putExtras(extras) },
)

inline fun <reified T : BroadcastReceiver> Context.makeBroadcastPendingIntent(
    id: Int,
    setup: Intent.() -> Unit,
) = PendingIntent.getBroadcast(
    this,
    id,
    Intent(this, T::class.java).also { setup(it) },
    pendingIntentFlags,
)

inline fun <reified T : BroadcastReceiver> Context.makeBroadcastPendingIntent(
    id: Int,
    extras: Bundle = Bundle.EMPTY,
) = makeBroadcastPendingIntent<T>(
    id = id,
    setup = { putExtras(extras) },
)

inline fun <reified T : Service> Context.makeServicePendingIntent(
    id: Int,
    setup: Intent.() -> Unit,
) = PendingIntent.getService(
    this,
    id,
    Intent(this, T::class.java).also { setup(it) },
    pendingIntentFlags,
)

inline fun <reified T : Service> Context.makeServicePendingIntent(
    id: Int,
    extras: Bundle = Bundle.EMPTY,
) = makeServicePendingIntent<T>(
    id = id,
    setup = { putExtras(extras) },
)

inline fun <reified T : Activity> Context.makeActivityPendingIntent(
    id: Int,
    setup: Intent.() -> Unit,
) = PendingIntent.getActivity(
    this,
    id,
    Intent(this, T::class.java).also { setup(it) },
    pendingIntentFlags,
)

inline fun <reified T : Activity> Context.makeActivityPendingIntent(
    id: Int,
    extras: Bundle = Bundle.EMPTY,
) = makeActivityPendingIntent<T>(
    id = id,
    setup = { putExtras(extras) },
)

/** Opens the app's launcher activity without the caller having to know its class. */
fun Context.makeLaunchAppPendingIntent(id: Int = OPEN_APP_INTENT_ID): PendingIntent? {
    val intent = packageManager.getLaunchIntentForPackage(packageName) ?: return null

    return PendingIntent.getActivity(this, id, intent, pendingIntentFlags)
}

/**
 * Opens an activity with its `parentActivityName` chain synthesized into the same Task, so a
 * notification cold-start still has MainActivity underneath it and Back/toolbar Up returns there
 * instead of dropping the user on the home screen.
 */
inline fun <reified T : Activity> Context.makeActivityPendingIntentWithParentStack(
    id: Int,
    setup: Intent.() -> Unit,
): PendingIntent? {
    val intent = Intent(this, T::class.java).also(setup)

    return TaskStackBuilder.create(this)
        .addNextIntentWithParentStack(intent)
        .getPendingIntent(id, pendingIntentFlags)
}

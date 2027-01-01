package com.f0x1d.logfox.adb

import android.app.Notification
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import com.f0x1d.logfox.core.context.ADB_PAIRING_OPEN_SETUP_INTENT_ID
import com.f0x1d.logfox.core.context.ADB_PAIRING_REMOTE_INPUT_INTENT_ID
import com.f0x1d.logfox.core.context.doIfNotificationsAllowed
import com.f0x1d.logfox.core.context.makeActivityPendingIntentWithParentStack
import com.f0x1d.logfox.core.context.makeMutableBroadcastPendingIntent
import com.f0x1d.logfox.core.ui.icons.Icons
import com.f0x1d.logfox.feature.notifications.api.ADB_PAIRING_CHANNEL_ID
import com.f0x1d.logfox.feature.strings.Strings

/**
 * Wireless ADB pairing notification, styled after Shizuku's pairing notification.
 *
 * The pairing code is entered through a [RemoteInput] action labelled «Enter pairing code»
 * with generated replies enabled: the shade shows the action collapsed (a single button) and
 * expands it into the inline input field with a send button when tapped. The old decorated
 * custom RemoteViews content could not host the input and hid the action on several OEM
 * shades, so the notification is a plain BigTextStyle notification now. Per platform
 * requirement (API 31+) the PendingIntent attached to a RemoteInput action must be mutable.
 */
object AdbPairingNotifier {

    const val KEY_REMOTE_PAIR_CODE = "logfox_adb_remote_pair_code"
    const val EXTRA_HOST = "logfox_adb_host"
    const val EXTRA_PAIR_PORT = "logfox_adb_pair_port"
    const val EXTRA_CONNECT_PORT = "logfox_adb_connect_port"
    const val EXTRA_PAIR_CODE = "logfox_adb_pair_code"

    const val NOTIFICATION_ID = 15301

    /** Android's wireless debugging pairing code is exactly six decimal digits. */
    fun isValidPairingCode(code: String): Boolean =
        code.length == 6 && code.all { it in '0'..'9' }

    /** Called as soon as mDNS finds a `_adb-tls-pairing._tcp` service. */
    fun notifyDiscovered(
        context: Context,
        host: String,
        pairingPort: Int,
        connectPort: Int? = null,
        @Suppress("UNUSED_PARAMETER") useBigTextFallback: Boolean = false,
    ) {
        if (host.isBlank() || pairingPort !in 1..65535) return

        val address = "$host:$pairingPort"
        val title = context.getString(Strings.adb_pairing_notification_title)
        val subtitle = context.getString(Strings.adb_pairing_notification_subtitle)
        val addressLine = context.getString(Strings.adb_pairing_notification_address, address)
        val hint = context.getString(Strings.adb_pairing_notification_hint)

        val openSetup = openSetupPendingIntent(context, host, pairingPort, connectPort)
        val inputAction = buildInputAction(context, host, pairingPort, connectPort)

        val builder = NotificationCompat.Builder(context, ADB_PAIRING_CHANNEL_ID)
            .setSmallIcon(Icons.ic_logfox)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(openSetup)
            .setOngoing(false)
            .setAutoCancel(false)
            .setOnlyAlertOnce(false)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_SYSTEM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(inputAction)
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .setBigContentTitle(title)
                    .bigText("$subtitle\n$addressLine\n$hint"),
            )

        context.doIfNotificationsAllowed { notify(NOTIFICATION_ID, builder.build()) }
    }

    /**
     * Immediate feedback for the «Enter code in notification» button, before mDNS has found
     * the `_adb-tls-pairing._tcp` service. Replaced by [notifyDiscovered] under the same id
     * as soon as the service appears.
     */
    fun notifyWaiting(
        context: Context,
        host: String,
        pairingPort: Int?,
        connectPort: Int? = null,
    ) {
        if (host.isNotBlank() && pairingPort != null && pairingPort in 1..65535) {
            notifyDiscovered(context, host, pairingPort, connectPort)
            return
        }

        val title = context.getString(Strings.adb_pairing_waiting_title)
        val text = context.getString(Strings.adb_pairing_waiting_text)
        val hint = context.getString(Strings.adb_pairing_notification_hint)
        val openSetup = openSetupPendingIntent(context, host, pairingPort, connectPort)

        val notification = NotificationCompat.Builder(context, ADB_PAIRING_CHANNEL_ID)
            .setSmallIcon(Icons.ic_logfox)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openSetup)
            .setOngoing(false)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_SYSTEM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .setBigContentTitle(title)
                    .bigText("$text\n\n$hint"),
            )
            .build()

        context.doIfNotificationsAllowed { notify(NOTIFICATION_ID, notification) }
    }

    /** Shows the pairing attempt in progress; replaces the input action with a spinner. */
    fun notifyPairing(
        context: Context,
        host: String,
        pairingPort: Int,
        connectPort: Int? = null,
    ) {
        context.doIfNotificationsAllowed {
            notify(NOTIFICATION_ID, pairingNotification(context, host, pairingPort, connectPort))
        }
    }

    /**
     * The in-progress notification itself: also the foreground-service notification of
     * [AdbPairingService], which must hand it to `startForeground` directly (the
     * `doIfNotificationsAllowed` wrapper would skip the call when the user denied the
     * notification permission, and a foreground service without a notification is killed).
     */
    fun pairingNotification(
        context: Context,
        host: String,
        pairingPort: Int,
        connectPort: Int? = null,
    ): Notification {
        val address = "$host:$pairingPort"
        val title = context.getString(Strings.adb_pairing_pairing_title)
        val text = context.getString(Strings.adb_pairing_pairing_text, address)
        val openSetup = openSetupPendingIntent(context, host, pairingPort, connectPort)

        return NotificationCompat.Builder(context, ADB_PAIRING_CHANNEL_ID)
            .setSmallIcon(Icons.ic_logfox)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openSetup)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setProgress(0, 0, true)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .build()
    }

    /** Replaces the pairing notification with an auto-cancelling result notification. */
    fun notifySuccess(
        context: Context,
        host: String,
        port: Int,
        connected: Boolean,
    ) {
        val text = if (connected) {
            context.getString(Strings.adb_pairing_success_connected, host, port)
        } else {
            context.getString(Strings.adb_pairing_success_paired, "$host:$port")
        }

        notifyResult(
            context = context,
            title = context.getString(Strings.adb_pairing_success_title),
            text = text,
            host = host,
            port = port,
        )
    }

    /** Replaces the pairing notification with an auto-cancelling failure notification. */
    fun notifyFailure(context: Context, reason: String) {
        notifyResult(
            context = context,
            title = context.getString(Strings.adb_pairing_failure_title),
            text = context.getString(Strings.adb_pairing_failure_reason, reason),
            host = null,
            port = null,
        )
    }

    fun cancel(context: Context) {
        context.doIfNotificationsAllowed { cancel(NOTIFICATION_ID) }
    }

    private fun notifyResult(
        context: Context,
        title: String,
        text: String,
        host: String?,
        port: Int?,
    ) {
        val openSetup = openSetupPendingIntent(context, host.orEmpty(), port, null)

        val notification = NotificationCompat.Builder(context, ADB_PAIRING_CHANNEL_ID)
            .setSmallIcon(Icons.ic_logfox)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openSetup)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(false)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()

        context.doIfNotificationsAllowed { notify(NOTIFICATION_ID, notification) }
    }

    private fun buildInputAction(
        context: Context,
        host: String,
        pairingPort: Int,
        connectPort: Int?,
    ): NotificationCompat.Action {
        // API 31+ throws unless the PendingIntent on a RemoteInput action is mutable.
        val resultIntent = context.makeMutableBroadcastPendingIntent<AdbPairingReceiver>(
            id = ADB_PAIRING_REMOTE_INPUT_INTENT_ID,
        ) {
            putExtra(EXTRA_HOST, host)
            putExtra(EXTRA_PAIR_PORT, pairingPort)
            if (connectPort != null && connectPort in 1..65535) {
                putExtra(EXTRA_CONNECT_PORT, connectPort)
            }
        }

        val remoteInput = RemoteInput.Builder(KEY_REMOTE_PAIR_CODE)
            .setLabel(context.getString(Strings.adb_pairing_remote_input_label))
            .setAllowFreeFormInput(true)
            .build()

        return NotificationCompat.Action.Builder(
            Icons.ic_logfox,
            context.getString(Strings.adb_pairing_action_input),
            resultIntent,
        )
            .addRemoteInput(remoteInput)
            // Generates the collapsed «Enter pairing code» action that expands into the inline
            // input field with its send button when tapped, exactly like Shizuku's notification.
            .setAllowGeneratedReplies(true)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .build()
    }

    private fun openSetupPendingIntent(
        context: Context,
        host: String,
        pairPort: Int?,
        connectPort: Int?,
    ) = context.makeActivityPendingIntentWithParentStack<AdbSetupActivity>(
        id = ADB_PAIRING_OPEN_SETUP_INTENT_ID,
    ) {
        if (host.isNotBlank()) putExtra(EXTRA_HOST, host)
        if (pairPort != null && pairPort in 1..65535) putExtra(EXTRA_PAIR_PORT, pairPort)
        if (connectPort != null && connectPort in 1..65535) putExtra(EXTRA_CONNECT_PORT, connectPort)
    }
}

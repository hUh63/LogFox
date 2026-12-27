package com.f0x1d.logfox.adb

import android.content.Context
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import com.f0x1d.logfox.R
import com.f0x1d.logfox.core.context.ADB_PAIRING_OPEN_SETUP_INTENT_ID
import com.f0x1d.logfox.core.context.ADB_PAIRING_REMOTE_INPUT_INTENT_ID
import com.f0x1d.logfox.core.context.doIfNotificationsAllowed
import com.f0x1d.logfox.core.context.makeActivityPendingIntentWithParentStack
import com.f0x1d.logfox.core.context.makeMutableBroadcastPendingIntent
import com.f0x1d.logfox.core.ui.icons.Icons
import com.f0x1d.logfox.feature.notifications.api.ADB_PAIRING_CHANNEL_ID
import com.f0x1d.logfox.feature.strings.Strings

/**
 * Full-width wireless ADB pairing notification.
 *
 * Android forbids EditText in RemoteViews, so the 6-digit pairing code is collected through a
 * [RemoteInput] on the «Enter pairing code» action. Per platform requirement (API 31+) the
 * PendingIntent attached to an action with a RemoteInput MUST be mutable; all other intents here
 * stay immutable.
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
        useBigTextFallback: Boolean = false,
    ) {
        if (host.isBlank() || pairingPort !in 1..65535) return

        val address = "$host:$pairingPort"
        val title = context.getString(Strings.adb_pairing_notification_title)
        val subtitle = context.getString(Strings.adb_pairing_notification_subtitle)
        val addressLine = context.getString(Strings.adb_pairing_notification_address, address)
        val hint = context.getString(Strings.adb_pairing_notification_hint)
        val actionHint = context.getString(Strings.adb_pairing_notification_action_hint)

        val openSetup = openSetupPendingIntent(context, host, pairingPort, connectPort)
        val inputAction = buildInputAction(context, host, pairingPort, connectPort)
        val openAction = NotificationCompat.Action.Builder(
            Icons.ic_logfox,
            context.getString(Strings.adb_pairing_action_open),
            openSetup,
        ).build()

        val builder = NotificationCompat.Builder(context, ADB_PAIRING_CHANNEL_ID)
            .setSmallIcon(Icons.ic_logfox)
            .setContentTitle(title)
            .setContentText(addressLine)
            .setContentIntent(openSetup)
            .setOngoing(false)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_SYSTEM)
            .addAction(inputAction)
            .addAction(openAction)

        if (useBigTextFallback) {
            // Compatibility path for OEM notification shade implementations that cannot inflate
            // decorated custom content. Same actions, same RemoteInput, plain BigTextStyle.
            builder.setStyle(
                NotificationCompat.BigTextStyle()
                    .setBigContentTitle(title)
                    .setSummaryText(subtitle)
                    .bigText("$addressLine\n\n$hint\n\n$actionHint"),
            )
        } else {
            val views = RemoteViews(context.packageName, R.layout.notification_adb_pairing).apply {
                setTextViewText(R.id.adb_pairing_notification_title, title)
                setTextViewText(R.id.adb_pairing_notification_subtitle, subtitle)
                setTextViewText(R.id.adb_pairing_notification_address, addressLine)
                setTextViewText(R.id.adb_pairing_notification_hint, hint)
                setTextViewText(R.id.adb_pairing_notification_action_hint, actionHint)
            }

            builder.setStyle(NotificationCompat.DecoratedCustomViewStyle())
                .setCustomContentView(views)
                .setCustomBigContentView(views)
        }

        context.doIfNotificationsAllowed { notify(NOTIFICATION_ID, builder.build()) }
    }

    /**
     * Immediate feedback for the «Send pairing notification» button, before mDNS has found the
     * `_adb-tls-pairing._tcp` service.
     *
     * The button used to post nothing until discovery resolved, so tapping it while the pairing
     * dialog was not open yet looked like a dead button. When the pairing port is already known
     * the full pairing notification is posted right away; otherwise a «searching» notification
     * explains what to open (and the discovered one replaces it under the same id).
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
        val openSetup = openSetupPendingIntent(context, host, pairingPort, connectPort)

        val notification = NotificationCompat.Builder(context, ADB_PAIRING_CHANNEL_ID)
            .setSmallIcon(Icons.ic_logfox)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openSetup)
            .setOngoing(false)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_SYSTEM)
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .setBigContentTitle(title)
                    .bigText("$text\n\n" + context.getString(Strings.adb_pairing_notification_hint)),
            )
            .build()

        context.doIfNotificationsAllowed { notify(NOTIFICATION_ID, notification) }
    }

    /** Semantic alias used while a remote pairing attempt is in progress. */
    fun notifyPairing(
        context: Context,
        host: String,
        pairingPort: Int,
        connectPort: Int? = null,
    ) = notifyDiscovered(context, host, pairingPort, connectPort)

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
            .setAllowGeneratedReplies(false)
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

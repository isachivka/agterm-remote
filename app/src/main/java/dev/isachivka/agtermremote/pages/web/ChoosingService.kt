package dev.isachivka.agtermremote.pages.web

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import dev.isachivka.agtermremote.R
import dev.isachivka.agtermremote.ui.AppIcons

/**
 * Keeps the app running while the system's picker is over it. Android freezes an app about a minute after another one
 * covers it, and a frozen app loses its connection to the Mac, and with it the page and what was typed there.
 */
class ChoosingService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.page_choosing), NotificationManager.IMPORTANCE_LOW))
        val notice = Notification.Builder(this, CHANNEL).setSmallIcon(AppIcons.AttachFile).setContentTitle(getString(R.string.page_choosing)).build()
        try { startForeground(NOTIFICATION, notice) } catch (_: ForegroundServiceStartNotAllowedException) { stopSelf() }
        return START_NOT_STICKY
    }

    /** Android allows a short service three minutes, and ends the app if it stays. */
    override fun onTimeout(startId: Int) = stopSelf()

    companion object {
        private const val CHANNEL = "choosing"
        private const val NOTIFICATION = 351

        // Not startForegroundService: a picker closed at once would stop it before it is in the foreground, which ends the app.
        fun start(context: Context) {
            try { context.startService(Intent(context, ChoosingService::class.java)) } catch (_: IllegalStateException) { }
        }

        fun stop(context: Context) { context.stopService(Intent(context, ChoosingService::class.java)) }
    }
}

package com.example.stickermaker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/** What the download screen shows; lives outside the screen so progress survives leaving and re-opening it. */
object DownloadState {
    var running by mutableStateOf(false)
    var message by mutableStateOf("")

    @Volatile
    var cancelRequested = false
}

/**
 * Runs the Telegram download and the WhatsApp folder copy as a foreground service, so they keep going
 * when the app is closed or the screen is off. Progress is shown in a notification with a Cancel button.
 */
class DownloadService : Service() {

    companion object {
        private const val ACTION_START = "com.example.stickermaker.DOWNLOAD_START"
        private const val ACTION_CANCEL = "com.example.stickermaker.DOWNLOAD_CANCEL"
        private const val EXTRA_KIND = "kind"
        private const val EXTRA_LINK = "link"
        private const val EXTRA_PNG = "png"
        private const val EXTRA_TREE = "tree"
        private const val CHANNEL = "downloads"
        private const val PROGRESS_ID = 41
        private const val RESULT_ID = 42

        fun startTelegram(context: Context, link: String, asPng: Boolean) = launch(
            context,
            Intent(context, DownloadService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_KIND, "telegram").putExtra(EXTRA_LINK, link).putExtra(EXTRA_PNG, asPng),
        )

        fun startWhatsApp(context: Context, tree: Uri) = launch(
            context,
            Intent(context, DownloadService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_KIND, "whatsapp").putExtra(EXTRA_TREE, tree.toString()),
        )

        private fun launch(context: Context, intent: Intent) {
            if (DownloadState.running) return
            DownloadState.running = true
            DownloadState.cancelRequested = false
            DownloadState.message = Lang.t("starting")
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                DownloadState.running = false
                DownloadState.message = Lang.t("error_with", e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private var worker: Thread? = null
    private var lastNotify = 0L
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Lang.load(this)
        StickerConverter.animatedEncoder = AnimatedWebpEncoder()
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL, Lang.t("dl_stickers"), NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            DownloadState.cancelRequested = true
            DownloadState.message = Lang.t("dl_cancelling")
            return START_NOT_STICKY
        }

        // Android requires startForeground() after every startForegroundService(), even if we then do nothing.
        ServiceCompat.startForeground(
            this, PROGRESS_ID, progressNotification(Lang.t("starting"), 0, 0),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        if (intent == null || worker?.isAlive == true) return START_NOT_STICKY

        val kind = intent.getStringExtra(EXTRA_KIND) ?: ""
        val link = intent.getStringExtra(EXTRA_LINK) ?: ""
        val asPng = intent.getBooleanExtra(EXTRA_PNG, false)
        val tree = intent.getStringExtra(EXTRA_TREE)?.let { Uri.parse(it) }
        DownloadState.running = true

        worker = Thread {
            val text = try {
                when (kind) {
                    "telegram" -> runTelegram(link, asPng)
                    "whatsapp" -> runWhatsApp(tree ?: error("No folder"))
                    else -> ""
                }
            } catch (t: Throwable) {
                tgErrorText(t)
            }
            main.post { finish(text) }
        }.also { it.start() }
        return START_NOT_STICKY
    }

    private fun runTelegram(link: String, asPng: Boolean): String {
        val token = getSharedPreferences("telegram", Context.MODE_PRIVATE).getString("token", "") ?: ""
        return TelegramDownload.run(this, token, link, asPng, ::onProgress) { DownloadState.cancelRequested }.text()
    }

    private fun runWhatsApp(tree: Uri): String {
        val r = WhatsAppDownload.run(this, tree, ::onProgress) { DownloadState.cancelRequested }
        val base = if (r.saved + r.already == 0 && !r.cancelled) Lang.t("dl_none")
        else Lang.t("dl_wa_done", r.saved, r.already, r.skipped) + "\n" + Lang.t("dl_where")
        return if (r.cancelled) base + "\n" + Lang.t("dl_cancelled") else base
    }

    private fun onProgress(done: Int, total: Int) {
        val text = Lang.t("dl_working", done, total)
        DownloadState.message = text
        val now = System.currentTimeMillis()
        if (now - lastNotify < 500 && done < total) return
        lastNotify = now
        getSystemService(NotificationManager::class.java).notify(PROGRESS_ID, progressNotification(text, done, total))
    }

    private fun finish(text: String) {
        DownloadState.message = text
        DownloadState.running = false
        stopForeground(STOP_FOREGROUND_REMOVE)

        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val done = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(Lang.t("app"))
            .setContentText(text.lineSequence().firstOrNull() ?: text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(RESULT_ID, done)
        stopSelf()
    }

    private fun progressNotification(text: String, done: Int, total: Int) = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setContentTitle(Lang.t("dl_stickers"))
        .setContentText(text)
        .setOnlyAlertOnce(true)
        .setOngoing(true)
        .setProgress(total, done, total == 0)
        .addAction(
            0, Lang.t("cancel"),
            PendingIntent.getService(
                this, 0, Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
        .build()

    override fun onDestroy() {
        // If the system stops the service early, never leave the screen showing "running".
        DownloadState.running = false
        super.onDestroy()
    }
}

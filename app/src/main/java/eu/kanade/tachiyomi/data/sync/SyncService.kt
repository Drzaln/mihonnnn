package eu.kanade.tachiyomi.data.sync

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.util.system.notificationBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mihon.app.di.appGraph
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR

/**
 * Keeps a socket open so the other device can sync while Mihon is in the background.
 */
class SyncService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var server: SyncServer? = null

    override fun onCreate() {
        super.onCreate()
        val notification = notificationBuilder(Notifications.CHANNEL_SYNC) {
            setSmallIcon(R.drawable.ic_mihon)
            setContentTitle(stringResource(MR.strings.sync_service_title))
            setContentText(stringResource(MR.strings.sync_service_text))
            setOngoing(true)
            setShowWhen(false)
            setContentIntent(
                PendingIntent.getActivity(
                    this@SyncService,
                    0,
                    Intent(this@SyncService, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            addAction(
                NotificationCompat.Action(
                    0,
                    stringResource(MR.strings.sync_service_stop),
                    PendingIntent.getService(
                        this@SyncService,
                        1,
                        Intent(this@SyncService, SyncService::class.java).setAction(ACTION_STOP),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    ),
                ),
            )
        }.build()

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            0
        }
        ServiceCompat.startForeground(this, Notifications.ID_SYNC_SERVICE, notification, type)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            applicationContext.appGraph.syncPreferences.foregroundService.set(false)
            stopSelf()
            return START_NOT_STICKY
        }
        if (applicationContext.appGraph.syncManager.syncKey() == null) {
            applicationContext.appGraph.syncPreferences.foregroundService.set(false)
            stopSelf()
            return START_NOT_STICKY
        }
        if (server == null) {
            val listener = SyncServer(applicationContext.appGraph.syncManager, scope)
            if (!listener.start()) {
                applicationContext.appGraph.syncPreferences.foregroundService.set(false)
                stopSelf()
                return START_NOT_STICKY
            }
            server = listener
        }
        return START_STICKY
    }

    override fun onDestroy() {
        server?.stop()
        server = null
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val ACTION_STOP = "eu.kanade.tachiyomi.action.STOP_SYNC_SERVICE"

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, SyncService::class.java),
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SyncService::class.java))
        }
    }
}

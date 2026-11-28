package com.cugui.app.core.logging

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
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
import com.cugui.app.CuguiApp
import com.cugui.app.MainActivity
import com.cugui.app.R
import com.cugui.app.core.protocol.ConnectionUiState
import com.cugui.app.core.recon.DetectionCollector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps the Chameleon session alive while the app is in the background and logs
 * reader authentication attempts from the emulator's MF1 detection log.
 */
class EmulationLogService : Service() {

    companion object {
        const val CHANNEL_ID = "emulation_log"
        const val NOTIFICATION_ID = 0x4347
        const val ACTION_STOP = "com.cugui.app.STOP_EMULATION_LOG"

        val running = MutableStateFlow(false)

        fun start(context: Context) {
            val intent = Intent(context, EmulationLogService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, EmulationLogService::class.java))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification("Emulation logging active", "Waiting for reader activity…"),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                } else 0
            )
        }.onFailure {
            stopSelf()
            return
        }
        running.value = true

        val app = application as CuguiApp
        job = scope.launch {
            var lastTotal = -1
            while (isActive) {
                val state = app.connectionManager.state.value
                if (state is ConnectionUiState.Connected) {
                    val added = runCatching {
                        DetectionCollector.poll(
                            protocol = state.protocol,
                            repository = app.repository,
                            enableDetection = true
                        )
                    }.getOrDefault(0)
                    val total = app.repository.readerEvents.value.size
                    if (added > 0) notifyNewEvents(added, total)
                    if (total != lastTotal) {
                        lastTotal = total
                        val slot = app.connectionManager.activeSlot.value + 1
                        val battery = (app.connectionManager.state.value as? ConnectionUiState.Connected)?.battery
                        updateNotification(
                            "Emulation logging active",
                            "Slot $slot • ${battery?.percent?.let { "$it%" } ?: "battery ?"} • $total reader events"
                        )
                    }
                } else {
                    updateNotification("Emulation logging paused", "Connect a Chameleon to continue")
                }
                delay(3000L)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        job?.cancel()
        job = null
        running.value = false
        scope.cancel()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Emulation logging",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps the Chameleon connected and logs reader authentication attempts"
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(title: String, text: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, EmulationLogService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .addAction(0, "Stop", stop)
            .build()
    }

    private fun notifyNewEvents(added: Int, total: Int) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val open = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Reader activity detected")
            .setContentText("$added new auth attempt(s) — $total logged")
            .setContentIntent(open)
            .setAutoCancel(true)
            .setSilent(true)
            .build()
        runCatching { manager.notify(0x4348, n) }
    }

    private fun updateNotification(title: String, text: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.notify(NOTIFICATION_ID, buildNotification(title, text)) }
    }
}

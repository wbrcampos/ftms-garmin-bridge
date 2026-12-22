package com.wbrcampos.treadmillbridge

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/** Mantém a ponte funcionando com a tela apagada. */
class BridgeService : Service() {
    companion object {
        private const val STOP = "stop"
        fun start(c: Context) = ContextCompat.startForegroundService(c, Intent(c, BridgeService::class.java))
        fun stop(c: Context) { c.stopService(Intent(c, BridgeService::class.java)) }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val stop = PendingIntent.getService(
            this, 1, Intent(this, BridgeService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, Alerts.RUNNING)
            .setSmallIcon(R.drawable.ic_bridge)
            .setContentTitle("Ponte ativa")
            .setContentText("Enviando os dados do equipamento para o relógio")
            .setContentIntent(Alerts.openApp(this))
            .setOngoing(true)
            .addAction(0, "Encerrar", stop)
            .build()
        ServiceCompat.startForeground(this, 1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TreadmillBridge:bridge")
            .apply { acquire(6 * 60 * 60 * 1000L) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) Bridge.stop()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }
}

object Alerts {
    const val RUNNING = "running"
    private const val LOST = "lost"

    fun createChannels(c: Context) {
        c.getSystemService(NotificationManager::class.java).createNotificationChannels(
            listOf(
                NotificationChannel(RUNNING, "Ponte ativa", NotificationManager.IMPORTANCE_LOW),
                NotificationChannel(LOST, "Conexão perdida", NotificationManager.IMPORTANCE_HIGH).apply {
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 400, 200, 400, 200, 400)
                },
            )
        )
    }

    fun openApp(c: Context): PendingIntent = PendingIntent.getActivity(
        c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
    )

    fun lost(c: Context, title: String, text: String) {
        c.getSystemService(NotificationManager::class.java).notify(
            2,
            NotificationCompat.Builder(c, LOST)
                .setSmallIcon(R.drawable.ic_bridge)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(openApp(c))
                .setAutoCancel(true)
                .build(),
        )
    }

    fun clearLost(c: Context) = c.getSystemService(NotificationManager::class.java).cancel(2)
}

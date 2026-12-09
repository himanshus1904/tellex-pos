package com.tellex.pos.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.tellex.pos.MainActivity
import com.tellex.pos.R
import com.tellex.pos.data.db.AppDatabase
import com.tellex.pos.sync.server.LanServer
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Keeps the LAN server alive while the restaurant is open, even with the screen off:
 * foreground service + WiFi lock + partial wake lock, and advertises itself on the network (NSD).
 */
@AndroidEntryPoint
class PosServerService : Service() {
    @Inject lateinit var server: LanServer
    @Inject lateinit var prefs: LanPrefs
    @Inject lateinit var db: AppDatabase

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var nsdListener: NsdManager.RegistrationListener? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Sharing with other devices", NotificationManager.IMPORTANCE_LOW))
        val n = notification(0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(NOTE_ID, n)

        @Suppress("DEPRECATION")
        wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "tellex:lan").apply { setReferenceCounted(false); acquire() }
        wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tellex:lan").apply { setReferenceCounted(false); acquire() }

        scope.launch(Dispatchers.IO) {
            try {
                server.start()
                registerNsd(db.settings().profile()?.name ?: "Tellex POS")
            } catch (e: Exception) {
                Log.e("Tellex", "LAN server failed", e)
                stopSelf()
            }
        }
        scope.launch { server.connections.collect { nm.notify(NOTE_ID, notification(it)) } }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { prefs.serverEnabled = false; stopSelf() }
        return START_STICKY
    }

    private fun notification(connected: Int): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_mono)
            .setContentTitle("Tellex POS is sharing on WiFi")
            .setContentText(if (connected == 0) "Waiting for screens and waiter phones" else "$connected device${if (connected == 1) "" else "s"} connected")
            .setOngoing(true)
            .setContentIntent(open)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun registerNsd(name: String) {
        val info = NsdServiceInfo().apply {
            serviceName = "Tellex POS ${name.take(40)}"
            serviceType = SERVICE_TYPE
            port = LanServer.PORT
            setAttribute("box", prefs.boxId)
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) { Log.i("Tellex", "NSD registered ${i.serviceName}") }
            override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) { Log.w("Tellex", "NSD failed $code") }
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) {}
        }
        runCatching { getSystemService(NsdManager::class.java).registerService(info, NsdManager.PROTOCOL_DNS_SD, l); nsdListener = l }
    }

    override fun onDestroy() {
        nsdListener?.let { runCatching { getSystemService(NsdManager::class.java).unregisterService(it) } }
        server.stop()
        runCatching { wifiLock?.release() }
        runCatching { wakeLock?.release() }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val SERVICE_TYPE = "_tellexpos._tcp"
        private const val CHANNEL = "lan"
        private const val NOTE_ID = 86
        private const val ACTION_STOP = "stop"
        fun start(ctx: Context) = ContextCompat.startForegroundService(ctx, Intent(ctx, PosServerService::class.java))
        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, PosServerService::class.java)) }
    }
}

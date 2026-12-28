package cu.todusweb

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import java.util.concurrent.atomic.AtomicBoolean

class TodusService : Service() {

    companion object {
        private const val TAG = "TodusService"
        private const val CHANNEL_ID = "todus_conn"
        private const val NOTIF_ID = 1500
        const val ACTION_START = "cu.todusweb.START"
        const val ACTION_STOP = "cu.todusweb.STOP"
        const val KEY_PHONE = "phone"
        const val KEY_SERVER = "server"

        @Volatile var isConnected = false
        @Volatile var lastLog: String = ""
        @Volatile var mux: TcpMux? = null
        val listeners = mutableListOf<(String) -> Unit>()

        fun addLogListener(l: (String) -> Unit) { listeners.add(l) }
        fun removeLogListener(l: (String) -> Unit) { listeners.remove(l) }
        fun broadcastLog(msg: String) {
            lastLog = msg
            listeners.forEach { it(msg) }
        }
    }

    private var signaling: Signaling? = null
    @Volatile private var isRunning = false
    private val reconnecting = AtomicBoolean(false)
    private var reconnectThread: Thread? = null
    private var currentPhone: String = ""
    private var currentServer: String = ""

    private val networkReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (context == null) return
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val active = cm.activeNetwork ?: return
            val caps = cm.getNetworkCapabilities(active) ?: return
            val available = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            broadcastLog("🌐 Red disponible: $available")
            if (available && isRunning && mux == null) {
                Log.i(TAG, "Red volvió, reconectando...")
                broadcastLog("🔄 Red volvió, reconectando...")
                reconnectNow()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        try {
            registerReceiver(networkReceiver, IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION))
        } catch (_: Exception) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                broadcastLog("🛑 Deteniendo servicio...")
                stopEverything()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                currentPhone = intent?.getStringExtra(KEY_PHONE) ?: ""
                currentServer = intent?.getStringExtra(KEY_SERVER) ?: ""
                if (currentPhone.isEmpty() || currentServer.isEmpty()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundWithNotification()
                startEverything()
            }
        }
        return START_STICKY
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "ToDus Conexión",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Estado de la conexión ToDus"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
    }

    private fun startForegroundWithNotification() {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Conectado al servidor ToDus")
            .setContentText("Servidor: $currentServer · Proxy activo")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pi)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun startEverything() {
        if (isRunning) return
        isRunning = true

        signaling = Signaling(
            context = this,
            apkPhone = currentPhone,
            serverPhone = currentServer,
            log = { msg ->
                Log.d(TAG, msg)
                broadcastLog(msg)
            },
            onTunnelReady = { m ->
                mux = m
                isConnected = true
                broadcastLog("✅ Túnel listo")
            },
            onTunnelClosed = {
                mux = null
                isConnected = false
                broadcastLog("❌ Túnel cerrado")
                if (isRunning) scheduleReconnect()
            },
            onError = { msg ->
                broadcastLog("❌ $msg")
                if (isRunning) scheduleReconnect()
            }
        )
        signaling?.start()
    }

    private fun scheduleReconnect() {
        if (!isRunning) return
        if (!reconnecting.compareAndSet(false, true)) return

        reconnectThread = Thread {
            var delay = 5000L
            var attempt = 0
            while (isRunning && attempt < 20) {
                attempt++
                broadcastLog("🔄 Reconexión $attempt en ${delay / 1000}s")
                try { Thread.sleep(delay) } catch (_: InterruptedException) { break }
                if (!isRunning) break

                try {
                    tearDown()
                    startEverything()
                    reconnecting.set(false)
                    return@Thread
                } catch (e: Exception) {
                    broadcastLog("⚠️ Falló: ${e.message}")
                    delay = minOf(delay * 2, 60000L)
                }
            }
            reconnecting.set(false)
        }.apply { isDaemon = true; start() }
    }

    private fun reconnectNow() {
        if (!isRunning) return
        if (!reconnecting.compareAndSet(false, true)) return
        Thread {
            try {
                tearDown()
                startEverything()
            } catch (e: Exception) {
                broadcastLog("⚠️ reconnectNow: ${e.message}")
            }
            reconnecting.set(false)
        }.apply { isDaemon = true; start() }
    }

    private fun tearDown() {
        try { signaling?.stop() } catch (_: Exception) {}
        mux = null
        isConnected = false
    }

    private fun stopEverything() {
        isRunning = false
        tearDown()
        signaling?.stop()
        reconnectThread?.interrupt()
    }

    override fun onDestroy() {
        stopEverything()
        try { unregisterReceiver(networkReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

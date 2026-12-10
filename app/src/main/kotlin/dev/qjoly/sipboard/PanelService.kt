package dev.qjoly.sipboard

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dev.qjoly.sipboard.connectors.Connectors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** Keeps the push server alive while the screen is off or another app is in front. */
class PanelService : Service() {
    private var server: PanelServer? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val screenOn = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = ScreenSleep.touch()
    }

    override fun onCreate() {
        super.onCreate()
        startInForeground()
        PanelSettings.init(this)
        PanelPages.init(this)
        // Binding the socket is network I/O, so it stays off the main thread.
        val panelServer = PanelServer(Pairing.PORT)
        server = panelServer
        Thread {
            try {
                panelServer.start()
            } catch (e: Exception) {
                Log.e(TAG, "Server failed to start", e)
                PanelState.serverFailed(e.message)
            }
        }.start()
        advertise()
        Connectors.start(this)
        registerReceiver(screenOn, IntentFilter(Intent.ACTION_SCREEN_ON))
        ScreenSleep.start(this, scope)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        unregisterReceiver(screenOn)
        try {
            nsdListener?.let { getSystemService(NsdManager::class.java).unregisterService(it) }
        } catch (_: IllegalArgumentException) {
            // Registration never completed.
        }
        Connectors.stop()
        server?.let { s -> Thread { s.stop() }.start() }
        PanelState.serverStopped()
        super.onDestroy()
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Panel server", NotificationManager.IMPORTANCE_MIN))
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Sipboard")
            .setContentText("Sources can push on port ${Pairing.PORT}")
            .setOngoing(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, 1, notification, type)
    }

    private fun advertise() {
        val info = NsdServiceInfo().apply {
            serviceName = "sipboard-${Build.MODEL}"
            serviceType = Pairing.SERVICE_TYPE
            port = Pairing.PORT
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "Advertised as ${info.serviceName}")
            }
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                Log.w(TAG, "mDNS registration failed: $code")
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) = Unit
        }
        getSystemService(NsdManager::class.java).registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        nsdListener = listener
    }

    private companion object {
        const val CHANNEL = "panel-server"
        const val TAG = "PanelService"
    }
}

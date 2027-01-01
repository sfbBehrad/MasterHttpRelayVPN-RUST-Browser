package io.mhrv.android.service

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
import io.mhrv.android.MainActivity
import io.mhrv.android.browser.ProxyOverrideController
import io.mhrv.android.browser.ProxyOverrideStatus
import io.mhrv.android.config.MhrvConfig
import io.mhrv.android.config.TomlSerializer
import io.mhrv.android.nativebridge.MhrvNativeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

enum class ProxyRunState { STOPPED, STARTING, RUNNING, DEGRADED }

class MhrvProxyService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEngine()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                val tomlRaw = intent?.getStringExtra(EXTRA_CONFIG_TOML)
                    ?: TomlSerializer.toToml(MhrvConfig())
                val port = intent?.getIntExtra(EXTRA_PORT, 8085) ?: 8085
                val modeName = intent?.getStringExtra(EXTRA_MODE_LABEL) ?: "apps_script"
                startEngine(tomlRaw, port, modeName)
            }
        }
        return START_STICKY
    }

    private fun startEngine(tomlRaw: String, port: Int, modeName: String) {
        _state.value = ProxyRunState.STARTING
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification("Starting mhrv-rs ($modeName)...", false),
            fgsType
        )

        scope.launch {
            // Lock Chromium WebView strictly to 127.0.0.1:<port> BEFORE allowing any requests
            val overrideStatus = ProxyOverrideController.applyLocalProxy("127.0.0.1", port)
            if (overrideStatus !is ProxyOverrideStatus.Applied) {
                _state.value = ProxyRunState.DEGRADED
                val errMsg = when (overrideStatus) {
                    is ProxyOverrideStatus.Unsupported -> overrideStatus.message
                    is ProxyOverrideStatus.Failed -> overrideStatus.message
                    else -> "Proxy override failed"
                }
                updateNotification("Blocked (No Direct Fallback): $errMsg", false)
                return@launch
            }

            val startResult = MhrvNativeBridge.startProxy(tomlRaw, filesDir)
            if (startResult.isSuccess) {
                _state.value = ProxyRunState.RUNNING
                updateNotification("Running • $modeName • 127.0.0.1:$port", true)
            } else {
                _state.value = ProxyRunState.DEGRADED
                updateNotification("Error: ${startResult.exceptionOrNull()?.message}", false)
            }
        }
    }

    private fun stopEngine() {
        scope.launch {
            // Do NOT clear WebView ProxyOverride here: keeping Chromium locked to 127.0.0.1:<port>
            // prevents WebView from ever silently falling back to the device's direct ISP IP.
            MhrvNativeBridge.stopProxy()
            _state.value = ProxyRunState.STOPPED
            ServiceCompat.stopForeground(this@MhrvProxyService, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "mhrv-rs Local Proxy",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Persistent status for the embedded mhrv-rs Rust proxy engine"
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(statusText: String, showStop: Boolean) {
        getSystemService(NotificationManager::class.java)
            ?.notify(NOTIFICATION_ID, buildNotification(statusText, showStop))
    }

    private fun buildNotification(statusText: String, showStop: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("mhrv-rs Browser Engine")
            .setContentText(statusText)
            .setOngoing(true)
            .setContentIntent(openIntent)

        if (showStop) {
            val stopIntent = PendingIntent.getService(
                this,
                1,
                Intent(this, MhrvProxyService::class.java).apply { action = ACTION_STOP },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
        }
        return builder.build()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "mhrv_proxy_service"
        const val NOTIFICATION_ID = 8085
        const val ACTION_START = "io.mhrv.android.action.START"
        const val ACTION_STOP = "io.mhrv.android.action.STOP"
        const val EXTRA_CONFIG_TOML = "extra_config_toml"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_MODE_LABEL = "extra_mode_label"

        private val _state = MutableStateFlow(ProxyRunState.STOPPED)
        val state: StateFlow<ProxyRunState> = _state

        fun start(context: Context, config: MhrvConfig) {
            val intent = Intent(context, MhrvProxyService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_CONFIG_TOML, TomlSerializer.toToml(config))
                putExtra(EXTRA_PORT, config.listenPort)
                putExtra(EXTRA_MODE_LABEL, config.mode.tomlValue)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, MhrvProxyService::class.java).apply { action = ACTION_STOP }
            )
        }
    }
}

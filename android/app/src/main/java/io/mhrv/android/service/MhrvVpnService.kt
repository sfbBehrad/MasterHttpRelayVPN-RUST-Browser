package io.mhrv.android.service

import android.content.Intent
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor

class MhrvVpnService : VpnService() {
    private var tunInterface: ParcelFileDescriptor? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_VPN) {
            closeTunnel()
            stopSelf()
            return START_NOT_STICKY
        }

        val port = intent?.getIntExtra(EXTRA_PROXY_PORT, 8085) ?: 8085
        startTunnel(port)
        return START_STICKY
    }

    private fun startTunnel(proxyPort: Int) {
        closeTunnel()
        val builder = Builder()
            .setSession("mhrv-rs External Proxy")
            .setMtu(1500)
            .addAddress("10.85.0.2", 32)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("1.1.1.1")

        runCatching { builder.addDisallowedApplication(packageName) }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setHttpProxy(ProxyInfo.buildDirectProxy("127.0.0.1", proxyPort))
        }

        tunInterface = builder.establish()
    }

    private fun closeTunnel() {
        runCatching { tunInterface?.close() }
        tunInterface = null
    }

    override fun onDestroy() {
        closeTunnel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP_VPN = "io.mhrv.android.vpn.STOP"
        const val EXTRA_PROXY_PORT = "extra_proxy_port"
    }
}

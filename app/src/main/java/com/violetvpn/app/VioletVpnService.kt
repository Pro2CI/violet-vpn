package com.violetvpn.app

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor

class VioletVpnService : VpnService() {

    private var vpnInterface: ParcelFileDescriptor? = null

    companion object {
        const val ACTION_CONNECT = "com.violetvpn.app.CONNECT"
        const val ACTION_DISCONNECT = "com.violetvpn.app.DISCONNECT"
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                stopVpn()
                stopSelf()
            }
            else -> {
                startVpn()
            }
        }
        return START_STICKY
    }

    private fun startVpn() {
        if (vpnInterface != null) return

        val builder = Builder()
            .setSession("Violet VPN (Auto)")
            .addAddress("10.10.0.2", 32)
            .addDnsServer("1.1.1.1")
            // ВНИМАНИЕ: Пока не подключён реальный движок (Xray/WireGuard),
            // НЕ добавляй .addRoute("0.0.0.0", 0), иначе интернет на телефоне пропадёт.
            // Когда подключим ядро, трафик пойдёт через этот туннель.

        vpnInterface = builder.establish()
    }

    private fun stopVpn() {
        try {
            vpnInterface?.close()
        } catch (_: Exception) {
        }
        vpnInterface = null
    }

    override fun onDestroy() {
        stopVpn()
        super.onDestroy()
    }
}

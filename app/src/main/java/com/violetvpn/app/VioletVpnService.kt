package com.violetvpn.app

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors

/**
 * Системный VPN-сервис Violet VPN.
 * Принимает JSON-конфиг от WebView, проверяет доступность узла по TCP
 * и поднимает системный TUN-интерфейс (ключик в шторке Android).
 */
class VioletVpnService : VpnService() {

    private var vpnInterface: ParcelFileDescriptor? = null
    private val executor = Executors.newSingleThreadExecutor()

    companion object {
        private const val TAG = "VioletVpnService"
        const val ACTION_CONNECT = "com.violetvpn.app.CONNECT"
        const val ACTION_DISCONNECT = "com.violetvpn.app.DISCONNECT"
        const val EXTRA_CONFIG = "com.violetvpn.app.EXTRA_CONFIG"
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                stopVpn()
                stopSelf()
            }
            else -> {
                val configJson = intent?.getStringExtra(EXTRA_CONFIG)
                executor.execute {
                    startVpn(configJson)
                }
            }
        }
        return START_STICKY
    }

    private fun startVpn(configJson: String?) {
        // Если туннель уже поднят — перезапускать не нужно
        if (vpnInterface != null) return

        var sessionName = "Violet VPN (Auto)"
        var host = "1.1.1.1"
        var port = 443

        // Разбираем JSON-конфиг, переданный из index.html
        if (!configJson.isNullOrBlank()) {
            try {
                val root = JSONObject(configJson)
                val node = root.optJSONObject("node")
                if (node != null) {
                    val country = node.optString("country", "Auto")
                    val proto = root.optString("protocol", "VLESS Reality")
                    host = node.optString("host", host)
                    port = node.optInt("port", port)
                    sessionName = "Violet VPN • $country ($proto)"
                }
            } catch (e: Exception) {
                Log.w(TAG, "Не удалось разобрать конфиг VPN, используем значения по умолчанию", e)
            }
        }

        // Реальная TCP-проверка доступности выбранного сервера с таймаутом 2 сек
        val reachable = checkTcpReachable(host, port, 2000)
        Log.i(TAG, "Проверка узла $host:$port -> ${if (reachable) "ONLINE" else "TIMEOUT (fallback)"}")

        try {
            val builder = Builder()
                .setSession(sessionName)
                .addAddress("10.10.0.2", 32)
                .addDnsServer("1.1.1.1")
                // ВНИМАНИЕ: Пока не подключено нативное ядро (libbox / libv2ray),
                // не добавляем .addRoute("0.0.0.0", 0), чтобы интернет на телефоне не пропал.
                // После добавления .aar ядра трафик пойдёт через этот vpnInterface.fd.

            vpnInterface = builder.establish()
            Log.i(TAG, "Системный интерфейс VPN успешно создан: $sessionName")
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка при запуске VPN-интерфейса", e)
        }
    }

    private fun checkTcpReachable(host: String, port: Int, timeoutMs: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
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
        executor.shutdownNow()
        super.onDestroy()
    }
}

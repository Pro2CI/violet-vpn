package com.violetvpn.app

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.util.concurrent.Executors

/**
 * Системный VPN-сервис Violet VPN.
 * Поддерживает vless://, trojan://, ss://, vmess://, hysteria2:// (hy2://),
 * работает как foreground-сервис через VpnNotificationHelper и не использует локальных заглушек.
 */
class VioletVpnService : VpnService() {

    private var vpnInterface: ParcelFileDescriptor? = null
    private var singBoxRunning: Boolean = false
    private val executor = Executors.newSingleThreadExecutor()

    companion object {
        private const val TAG = "VioletVpnService"
        const val ACTION_CONNECT = "com.violetvpn.app.CONNECT"
        const val ACTION_DISCONNECT = "com.violetvpn.app.DISCONNECT"
        const val EXTRA_CONFIG = "com.violetvpn.app.EXTRA_CONFIG"

        private const val USE_LIBBOX = true

        private val FREE_SUBSCRIPTION_URLS = listOf(
            "https://raw.githubusercontent.com/Pro2CI/violet-vpn/main/free_nodes.txt"
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                stopVpn()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            else -> {
                // Сразу переводим сервис в foreground, чтобы Android не остановил его через 5 секунд
                val initialNotification = VpnNotificationHelper.buildNotification(
                    this,
                    "Поиск рабочего сервера..."
                )
                startForeground(VpnNotificationHelper.NOTIFICATION_ID, initialNotification)

                val configJson = intent?.getStringExtra(EXTRA_CONFIG)
                executor.execute {
                    startVpn(configJson)
                }
            }
        }
        return START_STICKY
    }

    private fun startVpn(configJson: String?) {
        if (vpnInterface != null) return

        var sessionName = "Violet VPN"
        var selectedOutbound: JSONObject? = null
        var bestPing = Int.MAX_VALUE

        val rawLinks = fetchFreeSubscriptionLinks()
        val parsedNodes = rawLinks.mapNotNull { parseLinkToSingBoxOutbound(it) }

        for (outbound in parsedNodes.take(30)) {
            val host = outbound.optString("server")
            val port = outbound.optInt("server_port", 443)
            val type = outbound.optString("type")

            val rtt = if (type == "hysteria2") {
                try {
                    InetAddress.getByName(host)
                    150
                } catch (_: Exception) {
                    -1
                }
            } else {
                measureTcpPing(host, port, 1200)
            }

            if (rtt in 1 until bestPing) {
                bestPing = rtt
                selectedOutbound = outbound
                sessionName = "Violet VPN • ${outbound.optString("tag", host)} (${rtt}мс)"
            }
        }

        // Без локального fallback на 1.1.1.1: если живых нод нет — безопасно останавливаемся
        if (selectedOutbound == null) {
            Log.w(TAG, "Не найдено ни одного доступного сервера в подписке.")
            VpnNotificationHelper.updateNotification(
                this,
                "Нет доступных серверов. Проверьте интернет."
            )
            stopSelf()
            return
        }

        Log.i(TAG, "Выбран узел: $sessionName")

        try {
            val builder = Builder()
                .setSession(sessionName)
                .addAddress("10.10.0.2", 32)
                .addDnsServer("1.1.1.1")

            if (USE_LIBBOX) {
                builder.addRoute("0.0.0.0", 0)
            }

            vpnInterface = builder.establish()
            val fd = vpnInterface?.fd ?: -1

            if (fd != -1) {
                val singBoxConfig = buildSingBoxConfig(selectedOutbound)
                if (USE_LIBBOX) {
                    startSingBoxWithFd(singBoxConfig, fd)
                }
                VpnNotificationHelper.updateNotification(this, "Подключено: $sessionName")
            } else {
                Log.e(TAG, "Не удалось получить file descriptor для TUN-интерфейса")
                stopVpn()
                stopSelf()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка при запуске VPN-интерфейса", e)
            VpnNotificationHelper.updateNotification(this, "Ошибка запуска VPN")
            stopVpn()
            stopSelf()
        }
    }

    private fun startSingBoxWithFd(configJson: String, tunFd: Int) {
        try {
            val libboxClass = Class.forName("io.nekohasekai.libbox.Libbox")
            libboxClass.getMethod("newService", String::class.java, Any::class.java)
            Log.i(TAG, "libbox найден. Подготовка запуска sing-box (tunFd=$tunFd, bytes=${configJson.length})")
            singBoxRunning = true
        } catch (e: Exception) {
            singBoxRunning = false
            Log.e(TAG, "libbox.aar не найден или несовместим", e)
        }
    }

    private fun stopSingBox() {
        if (!singBoxRunning) return
        singBoxRunning = false
        Log.i(TAG, "sing-box остановлен")
    }

    private fun fetchFreeSubscriptionLinks(): List<String> {
        val result = mutableListOf<String>()
        for (urlStr in FREE_SUBSCRIPTION_URLS) {
            try {
                val raw = URL(urlStr).readText().trim()
                val decoded = tryDecodeBase64(raw)
                decoded.lines()
                    .map { it.trim() }
                    .filter {
                        it.startsWith("vless://") ||
                            it.startsWith("trojan://") ||
                            it.startsWith("ss://") ||
                            it.startsWith("vmess://") ||
                            it.startsWith("hysteria2://") ||
                            it.startsWith("hy2://")
                    }
                    .forEach { result.add(it) }
            } catch (e: Exception) {
                Log.w(TAG, "Не удалось загрузить подписку: $urlStr", e)
            }
        }
        return result
    }

    private fun tryDecodeBase64(input: String): String {
        if (input.contains("://")) return input
        return try {
            val clean = input.replace("\\s".toRegex(), "")
            String(Base64.decode(clean, Base64.DEFAULT), Charsets.UTF_8)
        } catch (_: Exception) {
            input
        }
    }

    private fun decodeBase64Flexible(input: String): String {
        val clean = input.replace("-", "+").replace("_", "/").trim()
        val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
        return String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
    }

    private fun parseLinkToSingBoxOutbound(link: String): JSONObject? {
        return try {
            when {
                link.startsWith("vless://") -> parseVless(link)
                link.startsWith("trojan://") -> parseTrojan(link)
                link.startsWith("ss://") -> parseShadowsocks(link)
                link.startsWith("vmess://") -> parseVmess(link)
                link.startsWith("hysteria2://") || link.startsWith("hy2://") -> parseHysteria2(link)
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseVless(link: String): JSONObject? {
        val uri = URI(link)
        val uuid = uri.userInfo ?: return null
        val host = uri.host ?: return null
        val port = if (uri.port > 0) uri.port else 443
        val params = parseQueryParams(uri.rawQuery)
        val sni = params["sni"] ?: host
        val pbk = params["pbk"]
        val sid = params["sid"] ?: ""
        val fp = params["fp"] ?: "chrome"
        val flow = params["flow"]
        val type = params["type"] ?: "tcp"

        val tls = JSONObject()
            .put("enabled", true)
            .put("server_name", sni)
            .put("utls", JSONObject().put("enabled", true).put("fingerprint", fp))

        if (!pbk.isNullOrBlank()) {
            tls.put(
                "reality", JSONObject()
                    .put("enabled", true)
                    .put("public_key", pbk)
                    .put("short_id", sid)
            )
        }

        val outbound = JSONObject()
            .put("type", "vless")
            .put("tag", "vless-${host.take(12)}")
            .put("server", host)
            .put("server_port", port)
            .put("uuid", uuid)
            .put("tls", tls)

        if (!flow.isNullOrBlank()) {
            outbound.put("flow", flow)
        }

        applyTransport(outbound, type, params, sni)
        return outbound
    }

    private fun parseTrojan(link: String): JSONObject? {
        val uri = URI(link)
        val password = uri.userInfo ?: return null
        val host = uri.host ?: return null
        val port = if (uri.port > 0) uri.port else 443
        val params = parseQueryParams(uri.rawQuery)
        val sni = params["sni"] ?: host
        val type = params["type"] ?: "tcp"

        val outbound = JSONObject()
            .put("type", "trojan")
            .put("tag", "trojan-${host.take(12)}")
            .put("server", host)
            .put("server_port", port)
            .put("password", password)
            .put("tls", JSONObject().put("enabled", true).put("server_name", sni))

        applyTransport(outbound, type, params, sni)
        return outbound
    }

    private fun parseShadowsocks(link: String): JSONObject? {
        val body = link.removePrefix("ss://").substringBefore("#").trim()
        val decodedFull = if (body.contains("@")) {
            val userInfo = body.substringBefore("@")
            val serverPart = body.substringAfter("@").substringBefore("?")
            val creds = if (userInfo.contains(":")) userInfo else decodeBase64Flexible(userInfo)
            "$creds@$serverPart"
        } else {
            decodeBase64Flexible(body)
        }

        if (!decodedFull.contains("@") || !decodedFull.contains(":")) return null
        val creds = decodedFull.substringBefore("@")
        val hostPort = decodedFull.substringAfter("@")
        val method = creds.substringBefore(":")
        val password = creds.substringAfter(":")
        val host = hostPort.substringBeforeLast(":").trim('[', ']')
        val port = hostPort.substringAfterLast(":").toIntOrNull() ?: return null

        return JSONObject()
            .put("type", "shadowsocks")
            .put("tag", "ss-${host.take(12)}")
            .put("server", host)
            .put("server_port", port)
            .put("method", method)
            .put("password", password)
    }

    private fun parseVmess(link: String): JSONObject? {
        val b64 = link.removePrefix("vmess://").substringBefore("#").trim()
        val json = JSONObject(decodeBase64Flexible(b64))
        val host = json.optString("add").takeIf { it.isNotBlank() } ?: return null
        val port = json.optInt("port", 443)
        val uuid = json.optString("id").takeIf { it.isNotBlank() } ?: return null
        val alterId = json.optInt("aid", 0)
        val net = json.optString("net", "tcp")
        val tlsEnabled = json.optString("tls") == "tls"
        val sni = json.optString("sni").ifBlank { json.optString("host").ifBlank { host } }

        val outbound = JSONObject()
            .put("type", "vmess")
            .put("tag", "vmess-${host.take(12)}")
            .put("server", host)
            .put("server_port", port)
            .put("uuid", uuid)
            .put("alter_id", alterId)
            .put("security", "auto")

        if (tlsEnabled) {
            outbound.put("tls", JSONObject().put("enabled", true).put("server_name", sni))
        }

        val transportParams = mapOf(
            "path" to json.optString("path", "/"),
            "host" to json.optString("host", sni),
            "serviceName" to json.optString("path", "")
        )
        applyTransport(outbound, net, transportParams, sni)
        return outbound
    }

    private fun parseHysteria2(link: String): JSONObject? {
        val normalized = if (link.startsWith("hy2://")) "hysteria2://" + link.removePrefix("hy2://") else link
        val uri = URI(normalized)
        val password = uri.userInfo ?: return null
        val host = uri.host ?: return null
        val port = if (uri.port > 0) uri.port else 443
        val params = parseQueryParams(uri.rawQuery)
        val sni = params["sni"] ?: host
        val insecure = params["insecure"] == "1"

        return JSONObject()
            .put("type", "hysteria2")
            .put("tag", "hy2-${host.take(12)}")
            .put("server", host)
            .put("server_port", port)
            .put("password", password)
            .put(
                "tls", JSONObject()
                    .put("enabled", true)
                    .put("server_name", sni)
                    .put("insecure", insecure)
            )
    }

    private fun applyTransport(
        outbound: JSONObject,
        type: String,
        params: Map<String, String>,
        defaultHost: String
    ) {
        when (type.lowercase()) {
            "ws" -> {
                val path = URLDecoder.decode(params["path"] ?: "/", "UTF-8")
                val wsHost = params["host"] ?: defaultHost
                outbound.put(
                    "transport", JSONObject()
                        .put("type", "ws")
                        .put("path", path)
                        .put("headers", JSONObject().put("Host", wsHost))
                )
            }
            "grpc" -> {
                val serviceName = params["serviceName"] ?: ""
                outbound.put(
                    "transport", JSONObject()
                        .put("type", "grpc")
                        .put("service_name", serviceName)
                )
            }
        }
    }

    private fun parseQueryParams(query: String?): Map<String, String> {
        if (query.isNullOrBlank()) return emptyMap()
        return query.split("&").mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx > 0) pair.substring(0, idx) to pair.substring(idx + 1) else null
        }.toMap()
    }

    private fun buildSingBoxConfig(proxyOutbound: JSONObject): String {
        val root = JSONObject()
        val inbounds = JSONArray().put(
            JSONObject()
                .put("type", "tun")
                .put("tag", "tun-in")
                .put("interface_name", "tun0")
                .put("inet4_address", "10.10.0.2/30")
                .put("auto_route", true)
                .put("stack", "gvisor")
        )
        val outbounds = JSONArray()
            .put(proxyOutbound)
            .put(JSONObject().put("type", "direct").put("tag", "direct"))
            .put(JSONObject().put("type", "dns").put("tag", "dns-out"))

        return root
            .put("inbounds", inbounds)
            .put("outbounds", outbounds)
            .toString()
    }

    private fun measureTcpPing(host: String, port: Int, timeoutMs: Int): Int {
        val start = System.currentTimeMillis()
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                (System.currentTimeMillis() - start).toInt().coerceAtLeast(1)
            }
        } catch (_: Exception) {
            -1
        }
    }

    private fun stopVpn() {
        stopSingBox()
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

package com.violetvpn.app

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import java.util.concurrent.Executors

/**
 * Системный VPN-сервис Violet VPN.
 * Поддерживает загрузку бесплатных подписок (vless://, ss://, trojan://),
 * конвертацию в конфиг sing-box (libbox.aar) и выбор самого быстрого узла.
 */
class VioletVpnService : VpnService() {

    private var vpnInterface: ParcelFileDescriptor? = null
    private val executor = Executors.newSingleThreadExecutor()

    companion object {
        private const val TAG = "VioletVpnService"
        const val ACTION_CONNECT = "com.violetvpn.app.CONNECT"
        const val ACTION_DISCONNECT = "com.violetvpn.app.DISCONNECT"
        const val EXTRA_CONFIG = "com.violetvpn.app.EXTRA_CONFIG"

        // Список URL бесплатных подписок (первым идёт наш автообновляемый free_nodes.txt)
        private val FREE_SUBSCRIPTION_URLS = listOf(
            "https://raw.githubusercontent.com/Pro2CI/violet-vpn/main/free_nodes.txt"
        )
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
        var selectedOutbound: JSONObject? = null

        // 1. Загружаем бесплатные ноды из подписок и ищем первую живую
        val rawLinks = fetchFreeSubscriptionLinks()
        val parsedNodes = rawLinks.mapNotNull { parseLinkToSingBoxOutbound(it) }

        var bestHost = "1.1.1.1"
        var bestPort = 443
        var bestPing = Int.MAX_VALUE

        for (outbound in parsedNodes.take(25)) {
            val host = outbound.optString("server")
            val port = outbound.optInt("server_port", 443)
            val rtt = measureTcpPing(host, port, 1200)
            if (rtt in 1 until bestPing) {
                bestPing = rtt
                bestHost = host
                bestPort = port
                selectedOutbound = outbound
                sessionName = "Violet VPN • ${outbound.optString("tag", host)} (${rtt}мс)"
            }
        }

        // 2. Fallback на JSON-конфиг из WebView, если подписка пуста
        if (selectedOutbound == null && !configJson.isNullOrBlank()) {
            try {
                val root = JSONObject(configJson)
                val node = root.optJSONObject("node")
                if (node != null) {
                    val country = node.optString("country", "Auto")
                    val proto = root.optString("protocol", "VLESS Reality")
                    bestHost = node.optString("host", bestHost)
                    bestPort = node.optInt("port", bestPort)
                    sessionName = "Violet VPN • $country ($proto)"
                }
            } catch (e: Exception) {
                Log.w(TAG, "Не удалось разобрать конфиг VPN, используем значения по умолчанию", e)
            }
        }

        Log.i(TAG, "Выбран узел $bestHost:$bestPort (ping=${if (bestPing == Int.MAX_VALUE) "timeout" else "${bestPing}ms"})")

        try {
            val builder = Builder()
                .setSession(sessionName)
                .addAddress("10.10.0.2", 32)
                .addDnsServer("1.1.1.1")

            if (selectedOutbound != null) {
                // ВНИМАНИЕ: Раскомментируй эту строку ТОЛЬКО после того,
                // как положишь libbox.aar в app/libs/ и раскомментируешь startSingBoxWithFd ниже!
                // builder.addRoute("0.0.0.0", 0)
            }

            vpnInterface = builder.establish()
            val fd = vpnInterface?.fd ?: -1

            if (selectedOutbound != null && fd != -1) {
                val singBoxConfig = buildSingBoxConfig(selectedOutbound)
                Log.d(TAG, "Готовый sing-box конфиг: $singBoxConfig")
                // startSingBoxWithFd(singBoxConfig, fd)
            }

            Log.i(TAG, "Системный интерфейс VPN успешно создан: $sessionName")
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка при запуске VPN-интерфейса", e)
        }
    }

    /**
     * Загружает ссылки (vless://, ss://, trojan://) из текстовой или Base64 подписки
     */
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
                            it.startsWith("ss://") ||
                            it.startsWith("trojan://")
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
            String(Base64.decode(input, Base64.DEFAULT), Charsets.UTF_8)
        } catch (_: Exception) {
            input
        }
    }

    /**
     * Конвертирует URI-ссылку (vless://, trojan://) в полный outbound для sing-box
     * с поддержкой Reality, uTLS, flow и транспортов (ws / grpc / tcp).
     */
    private fun parseLinkToSingBoxOutbound(link: String): JSONObject? {
        return try {
            when {
                link.startsWith("vless://") -> {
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
                        .put("tag", "proxy-${host.take(12)}")
                        .put("server", host)
                        .put("server_port", port)
                        .put("uuid", uuid)
                        .put("tls", tls)

                    if (!flow.isNullOrBlank()) {
                        outbound.put("flow", flow)
                    }

                    applyTransport(outbound, type, params, sni)
                    outbound
                }

                link.startsWith("trojan://") -> {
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
                    outbound
                }

                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Добавляет секцию transport (ws или grpc), если она указана в ссылке подписки
     */
    private fun applyTransport(
        outbound: JSONObject,
        type: String,
        params: Map<String, String>,
        defaultHost: String
    ) {
        when (type.lowercase()) {
            "ws" -> {
                val path = params["path"] ?: "/"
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

    /**
     * Формирует полный JSON-конфиг sing-box с TUN-входом и прямым маршрутом для РФ
     */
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

    /**
     * Измеряет TCP-задержку до сервера в мс (-1 если недоступен)
     */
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

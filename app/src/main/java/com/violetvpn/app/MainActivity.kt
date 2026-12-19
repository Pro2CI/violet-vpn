package com.violetvpn.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

/**
 * Главная активность приложения Violet VPN.
 * Отображает WebView с интерфейсом и связывает кнопки в HTML с системным VpnService.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var pendingConfigJson: String? = null

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            startVpnService(pendingConfigJson)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.webViewClient = WebViewClient()
        webView.addJavascriptInterface(VpnJsBridge(), "AndroidVPN")
        webView.loadUrl("file:///android_asset/index.html")
        setContentView(webView)
    }

    private fun startVpnService(configJson: String? = null) {
        val intent = Intent(this, VioletVpnService::class.java).apply {
            action = VioletVpnService.ACTION_CONNECT
            if (!configJson.isNullOrBlank()) {
                putExtra(VioletVpnService.EXTRA_CONFIG, configJson)
            }
        }
        startService(intent)
    }

    private fun stopVpnService() {
        val intent = Intent(this, VioletVpnService::class.java).apply {
            action = VioletVpnService.ACTION_DISCONNECT
        }
        startService(intent)
    }

    /**
     * JS-мост, доступный из index.html как window.AndroidVPN
     */
    inner class VpnJsBridge {

        @JavascriptInterface
        fun connect() {
            connectWithConfig("")
        }

        @JavascriptInterface
        fun connectWithConfig(configJson: String) {
            runOnUiThread {
                pendingConfigJson = configJson
                val prepareIntent = VpnService.prepare(this@MainActivity)
                if (prepareIntent != null) {
                    vpnPermissionLauncher.launch(prepareIntent)
                } else {
                    startVpnService(configJson)
                }
            }
        }

        @JavascriptInterface
        fun disconnect() {
            runOnUiThread {
                stopVpnService()
            }
        }
    }
}

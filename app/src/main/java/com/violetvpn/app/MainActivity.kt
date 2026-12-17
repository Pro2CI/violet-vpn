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

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            startVpnService()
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

    private fun startVpnService() {
        val intent = Intent(this, VioletVpnService::class.java).apply {
            action = VioletVpnService.ACTION_CONNECT
        }
        startService(intent)
    }

    private fun stopVpnService() {
        val intent = Intent(this, VioletVpnService::class.java).apply {
            action = VioletVpnService.ACTION_DISCONNECT
        }
        startService(intent)
    }

    inner class VpnJsBridge {
        @JavascriptInterface
        fun connect() {
            runOnUiThread {
                val prepareIntent = VpnService.prepare(this@MainActivity)
                if (prepareIntent != null) {
                    vpnPermissionLauncher.launch(prepareIntent)
                } else {
                    startVpnService()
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

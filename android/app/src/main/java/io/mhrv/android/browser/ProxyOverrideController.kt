package io.mhrv.android.browser

import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import kotlin.coroutines.resume

sealed class ProxyOverrideStatus {
    data object Uninitialized : ProxyOverrideStatus()
    data class Applied(val proxyUrl: String) : ProxyOverrideStatus()
    data class Unsupported(val message: String) : ProxyOverrideStatus()
    data class Failed(val message: String) : ProxyOverrideStatus()
}

object ProxyOverrideController {
    private val callbackExecutor = Executors.newSingleThreadExecutor()

    private val _status = MutableStateFlow<ProxyOverrideStatus>(ProxyOverrideStatus.Uninitialized)
    val status: StateFlow<ProxyOverrideStatus> = _status

    fun isSupported(): Boolean = runCatching {
        WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
    }.getOrDefault(false)

    fun isLocked(): Boolean = _status.value is ProxyOverrideStatus.Applied

    /**
     * Strictly binds Chromium WebView HTTP & HTTPS traffic to http://127.0.0.1:<port>.
     * Intentionally omits addDirect() and bypass rules so traffic NEVER leaks directly to ISP
     * if the local mhrv-rs engine is stopped or restarting.
     */
    suspend fun applyLocalProxy(host: String = "127.0.0.1", port: Int): ProxyOverrideStatus =
        withContext(Dispatchers.Main.immediate) {
            if (!isSupported()) {
                val unsupported = ProxyOverrideStatus.Unsupported(
                    "Android System WebView does not support PROXY_OVERRIDE. Please update Android System WebView."
                )
                _status.value = unsupported
                return@withContext unsupported
            }

            val proxyRule = "http://$host:$port"
            val proxyConfig = ProxyConfig.Builder()
                .addProxyRule(proxyRule, ProxyConfig.MATCH_HTTP)
                .addProxyRule(proxyRule, ProxyConfig.MATCH_HTTPS)
                .build()

            val result = runCatching {
                suspendCancellableCoroutine { cont ->
                    ProxyController.getInstance().setProxyOverride(
                        proxyConfig,
                        callbackExecutor
                    ) {
                        if (cont.isActive) {
                            cont.resume(ProxyOverrideStatus.Applied(proxyRule))
                        }
                    }
                }
            }.getOrElse { ex ->
                ProxyOverrideStatus.Failed(ex.message ?: "Failed to apply strict WebView proxy override")
            }

            _status.value = result
            result
        }
}

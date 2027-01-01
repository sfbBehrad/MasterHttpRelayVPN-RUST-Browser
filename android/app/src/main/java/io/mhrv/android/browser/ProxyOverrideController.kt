package io.mhrv.android.browser

import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import kotlin.coroutines.resume

sealed class ProxyOverrideStatus {
    data class Applied(val proxyUrl: String) : ProxyOverrideStatus()
    data class Unsupported(val message: String) : ProxyOverrideStatus()
    data class Failed(val message: String) : ProxyOverrideStatus()
    data object Cleared : ProxyOverrideStatus()
}

object ProxyOverrideController {
    private val callbackExecutor = Executors.newSingleThreadExecutor()

    fun isSupported(): Boolean = runCatching {
        WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
    }.getOrDefault(false)

    suspend fun applyLocalProxy(host: String = "127.0.0.1", port: Int): ProxyOverrideStatus =
        withContext(Dispatchers.Main.immediate) {
            if (!isSupported()) {
                return@withContext ProxyOverrideStatus.Unsupported(
                    "Android System WebView does not support PROXY_OVERRIDE. Please update WebView."
                )
            }

            val proxyRule = "http://$host:$port"
            val proxyConfig = ProxyConfig.Builder()
                .addProxyRule(proxyRule)
                .addBypassRule("<local>")
                .build()

            runCatching {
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
                ProxyOverrideStatus.Failed(ex.message ?: "Failed to apply WebView proxy override")
            }
        }

    suspend fun clearProxyOverride(): ProxyOverrideStatus =
        withContext(Dispatchers.Main.immediate) {
            if (!isSupported()) return@withContext ProxyOverrideStatus.Cleared
            runCatching {
                suspendCancellableCoroutine { cont ->
                    ProxyController.getInstance().clearProxyOverride(callbackExecutor) {
                        if (cont.isActive) {
                            cont.resume(ProxyOverrideStatus.Cleared)
                        }
                    }
                }
            }.getOrDefault(ProxyOverrideStatus.Cleared)
        }
}

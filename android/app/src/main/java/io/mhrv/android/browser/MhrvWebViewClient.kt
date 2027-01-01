package io.mhrv.android.browser

import android.graphics.Bitmap
import android.net.http.SslError
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import io.mhrv.android.security.CaVerificationResult
import io.mhrv.android.security.LocalCaTrustVerifier
import java.io.ByteArrayInputStream

data class SslSecurityWarning(
    val url: String,
    val reason: String,
    val subjectDn: String,
    val issuerDn: String
)

class MhrvWebViewClient(
    private val tabId: String,
    private val caVerifier: LocalCaTrustVerifier,
    private val isProxyReady: () -> Boolean,
    private val onPageMetaUpdated: (tabId: String, url: String, title: String?, isLoading: Boolean) -> Unit,
    private val onTlsVerified: (tabId: String, subjectDn: String, sha256: String) -> Unit,
    private val onUntrustedSslBlocked: (SslSecurityWarning) -> Unit,
    private val onLog: (level: String, message: String) -> Unit
) : WebViewClient() {

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val scheme = request.url?.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return true
        if (!isProxyReady()) {
            onLog("WARN", "Blocked direct navigation to ${request.url} (mhrv-rs proxy is stopped)")
            return true
        }
        return false
    }

    override fun shouldInterceptRequest(
        view: WebView,
        request: WebResourceRequest
    ): WebResourceResponse? {
        val scheme = request.url?.scheme?.lowercase()
        if ((scheme == "http" || scheme == "https") && !isProxyReady()) {
            return WebResourceResponse(
                "text/plain",
                "utf-8",
                503,
                "Proxy Not Running",
                emptyMap(),
                ByteArrayInputStream(ByteArray(0))
            )
        }
        return super.shouldInterceptRequest(view, request)
    }

    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
        super.onPageStarted(view, url, favicon)
        onPageMetaUpdated(tabId, url, view.title, true)
    }

    override fun onPageFinished(view: WebView, url: String) {
        super.onPageFinished(view, url)
        runCatching { CookieManager.getInstance().flush() }
        onPageMetaUpdated(tabId, url, view.title, false)
    }

    override fun onReceivedSslError(
        view: WebView,
        handler: SslErrorHandler,
        error: SslError
    ) {
        when (val result = caVerifier.verifyWebViewCertificate(error.certificate)) {
            is CaVerificationResult.TrustedByLocalCa -> {
                onLog(
                    "TLS",
                    "Verified leaf [${result.subjectDn}] signed by local mhrv-rs Root CA (${result.leafSha256.take(23)}...)"
                )
                onTlsVerified(tabId, result.subjectDn, result.leafSha256)
                handler.proceed()
            }
            is CaVerificationResult.Untrusted -> {
                onLog(
                    "ERROR",
                    "BLOCKED untrusted TLS cert for ${error.url}: ${result.reason}"
                )
                handler.cancel()
                onUntrustedSslBlocked(
                    SslSecurityWarning(
                        url = error.url ?: view.url.orEmpty(),
                        reason = result.reason,
                        subjectDn = result.subjectDn,
                        issuerDn = result.issuerDn
                    )
                )
            }
        }
    }
}

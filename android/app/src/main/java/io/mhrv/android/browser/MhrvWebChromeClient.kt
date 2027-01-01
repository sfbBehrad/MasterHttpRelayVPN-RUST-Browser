package io.mhrv.android.browser

import android.net.Uri
import android.view.View
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView

class MhrvWebChromeClient(
    private val tabId: String,
    private val onProgressChangedCb: (tabId: String, progress: Int) -> Unit,
    private val onTitleChangedCb: (tabId: String, title: String) -> Unit,
    private val onEnterFullscreen: (customView: View, callback: CustomViewCallback) -> Unit,
    private val onExitFullscreen: () -> Unit,
    private val onFileChooserRequest: (
        filePathCallback: ValueCallback<Array<Uri>>,
        params: FileChooserParams
    ) -> Boolean
) : WebChromeClient() {

    private var activeCustomViewCallback: CustomViewCallback? = null

    override fun onProgressChanged(view: WebView?, newProgress: Int) {
        onProgressChangedCb(tabId, newProgress)
    }

    override fun onReceivedTitle(view: WebView?, title: String?) {
        if (!title.isNullOrBlank()) {
            onTitleChangedCb(tabId, title)
        }
    }

    override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
        if (view == null || callback == null) return
        activeCustomViewCallback = callback
        onEnterFullscreen(view, callback)
    }

    override fun onHideCustomView() {
        activeCustomViewCallback?.onCustomViewHidden()
        activeCustomViewCallback = null
        onExitFullscreen()
    }

    override fun onShowFileChooser(
        webView: WebView?,
        filePathCallback: ValueCallback<Array<Uri>>?,
        fileChooserParams: FileChooserParams?
    ): Boolean {
        if (filePathCallback == null || fileChooserParams == null) return false
        return onFileChooserRequest(filePathCallback, fileChooserParams)
    }

    override fun onPermissionRequest(request: PermissionRequest?) {
        if (request == null) return
        val allowed = request.resources.filter { res ->
            res == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID ||
                res == PermissionRequest.RESOURCE_VIDEO_CAPTURE ||
                res == PermissionRequest.RESOURCE_AUDIO_CAPTURE
        }.toTypedArray()

        if (allowed.isNotEmpty()) {
            request.grant(allowed)
        } else {
            request.deny()
        }
    }
}

package io.mhrv.android.browser

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import io.mhrv.android.security.LocalCaTrustVerifier
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class BrowserTab(
    val id: String,
    val title: String = "New Tab",
    val url: String = DEFAULT_HOME_URL,
    val progress: Int = 0,
    val isLoading: Boolean = false,
    val desktopMode: Boolean = false,
    val textZoom: Int = 100,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val verifiedByLocalCa: Boolean = false,
    val lastCertFingerprint: String = ""
)

data class FindInPageState(
    val active: Boolean = false,
    val query: String = "",
    val activeMatchIndex: Int = 0,
    val totalMatches: Int = 0
)

data class BookmarkEntry(val id: String, val title: String, val url: String)
data class HistoryEntry(val id: String, val title: String, val url: String, val visitedAtMs: Long)

const val DEFAULT_HOME_URL = "https://www.youtube.com"

const val CHROME_MOBILE_UA =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/132.0.6834.163 Mobile Safari/537.36"

const val CHROME_DESKTOP_UA =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/132.0.6834.163 Safari/537.36"

class BrowserTabManager(
    private val appContext: Context,
    private val caVerifier: LocalCaTrustVerifier,
    private val downloadManager: ProxiedDownloadManager,
    private val getProxyPort: () -> Int,
    private val isProxyReady: () -> Boolean,
    private val onEnterFullscreen: (View, WebChromeClient.CustomViewCallback) -> Unit,
    private val onExitFullscreen: () -> Unit,
    private val onFileChooserRequest: (ValueCallback<Array<Uri>>, WebChromeClient.FileChooserParams) -> Boolean,
    private val onScrollChromeHidden: (Boolean) -> Unit,
    private val onLog: (level: String, message: String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val webViews = LinkedHashMap<String, WebView>()
    private val stateFile = File(appContext.filesDir, "browser_state.json")

    private val _tabs = MutableStateFlow<List<BrowserTab>>(emptyList())
    val tabs: StateFlow<List<BrowserTab>> = _tabs

    private val _activeTabId = MutableStateFlow<String?>(null)
    val activeTabId: StateFlow<String?> = _activeTabId

    private val _bookmarks = MutableStateFlow<List<BookmarkEntry>>(emptyList())
    val bookmarks: StateFlow<List<BookmarkEntry>> = _bookmarks

    private val _history = MutableStateFlow<List<HistoryEntry>>(emptyList())
    val history: StateFlow<List<HistoryEntry>> = _history

    private val _sslWarning = MutableStateFlow<SslSecurityWarning?>(null)
    val sslWarning: StateFlow<SslSecurityWarning?> = _sslWarning

    private val _findState = MutableStateFlow(FindInPageState())
    val findState: StateFlow<FindInPageState> = _findState

    init {
        loadPersistedBrowserState()
    }

    /**
     * Must be invoked ONLY AFTER ProxyOverrideController.applyLocalProxy() succeeds
     * so the very first WebView instance inherits the strict 127.0.0.1 proxy rule.
     */
    fun ensureInitialTabReady() {
        runOnMain {
            runCatching { CookieManager.getInstance().setAcceptCookie(true) }
            if (_tabs.value.isEmpty()) {
                createTab(DEFAULT_HOME_URL)
            }
        }
    }

    fun loadActiveTabIfReady() {
        if (!isProxyReady()) return
        runOnMain {
            val id = _activeTabId.value ?: return@runOnMain
            val tab = _tabs.value.firstOrNull { it.id == id } ?: return@runOnMain
            val wv = webViews[id] ?: return@runOnMain
            val currentLoaded = wv.url
            if (currentLoaded.isNullOrBlank() || currentLoaded == "about:blank") {
                wv.loadUrl(tab.url)
            }
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    fun dismissSslWarning() {
        _sslWarning.value = null
    }

    fun getActiveWebView(): WebView? = _activeTabId.value?.let { webViews[it] }

    @SuppressLint("SetJavaScriptEnabled")
    fun createTab(initialUrl: String = DEFAULT_HOME_URL, select: Boolean = true): String {
        val tabId = UUID.randomUUID().toString()
        runOnMain {
            val webView = WebView(appContext).apply {
                setLayerType(View.LAYER_TYPE_HARDWARE, null)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
                }

                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    cacheMode = WebSettings.LOAD_DEFAULT
                    mediaPlaybackRequiresUserGesture = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    builtInZoomControls = true
                    displayZoomControls = false
                    textZoom = 100
                    setSupportMultipleWindows(false)
                    userAgentString = CHROME_MOBILE_UA
                }

                runCatching {
                    val cookieManager = CookieManager.getInstance()
                    cookieManager.setAcceptCookie(true)
                    cookieManager.setAcceptThirdPartyCookies(this, true)
                }

                setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
                    val dy = scrollY - oldScrollY
                    if (dy > 24 && scrollY > 120) {
                        onScrollChromeHidden(true)
                    } else if (dy < -18 || scrollY < 48) {
                        onScrollChromeHidden(false)
                    }
                }

                setFindListener { activeOrdinal, numberOfMatches, _ ->
                    _findState.update {
                        it.copy(
                            activeMatchIndex = if (numberOfMatches > 0) activeOrdinal + 1 else 0,
                            totalMatches = numberOfMatches
                        )
                    }
                }

                webViewClient = MhrvWebViewClient(
                    tabId = tabId,
                    caVerifier = caVerifier,
                    isProxyReady = isProxyReady,
                    onPageMetaUpdated = { id, url, title, loading ->
                        updateTab(id) { tab ->
                            tab.copy(
                                url = url,
                                title = title?.takeIf { it.isNotBlank() } ?: tab.title,
                                isLoading = loading,
                                canGoBack = canGoBack(),
                                canGoForward = canGoForward()
                            )
                        }
                        if (!loading && url.startsWith("http")) {
                            recordHistory(title ?: url, url)
                        }
                    },
                    onTlsVerified = { id, _, sha256 ->
                        updateTab(id) { it.copy(verifiedByLocalCa = true, lastCertFingerprint = sha256) }
                    },
                    onUntrustedSslBlocked = { warning ->
                        _sslWarning.value = warning
                    },
                    onLog = onLog
                )

                webChromeClient = MhrvWebChromeClient(
                    tabId = tabId,
                    onProgressChangedCb = { id, progress ->
                        updateTab(id) { it.copy(progress = progress) }
                    },
                    onTitleChangedCb = { id, title ->
                        updateTab(id) { it.copy(title = title) }
                    },
                    onEnterFullscreen = onEnterFullscreen,
                    onExitFullscreen = onExitFullscreen,
                    onFileChooserRequest = onFileChooserRequest
                )

                setDownloadListener { url, ua, disposition, mimeType, _ ->
                    downloadManager.enqueueDownload(
                        url = url,
                        userAgent = ua,
                        contentDisposition = disposition,
                        mimeType = mimeType,
                        proxyPort = getProxyPort()
                    )
                    onLog("INFO", "Queued proxied download via 127.0.0.1:${getProxyPort()} -> $url")
                }

                if (isProxyReady()) {
                    loadUrl(initialUrl)
                } else {
                    onLog("WARN", "Deferred loading $initialUrl until mhrv-rs proxy is running")
                }
            }

            webViews[tabId] = webView
            _tabs.update { it + BrowserTab(id = tabId, url = initialUrl) }
            if (select) {
                _activeTabId.value = tabId
            }
        }
        return tabId
    }

    fun selectTab(tabId: String) {
        if (webViews.containsKey(tabId)) {
            closeFindInPage()
            _activeTabId.value = tabId
            onScrollChromeHidden(false)
            loadActiveTabIfReady()
        }
    }

    fun closeTab(tabId: String) {
        runOnMain {
            webViews.remove(tabId)?.apply {
                stopLoading()
                destroy()
            }
            _tabs.update { list -> list.filterNot { it.id == tabId } }
            if (_activeTabId.value == tabId) {
                val next = _tabs.value.lastOrNull()?.id
                if (next != null) {
                    _activeTabId.value = next
                } else {
                    createTab(DEFAULT_HOME_URL)
                }
            }
        }
    }

    fun navigateActive(input: String) {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return
        val resolved = when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.contains(".") && !trimmed.contains(" ") -> "https://$trimmed"
            else -> "https://www.google.com/search?q=${Uri.encode(trimmed)}"
        }
        val id = _activeTabId.value
        if (id != null) {
            updateTab(id) { it.copy(url = resolved) }
        }
        if (!isProxyReady()) {
            onLog("WARN", "Blocked direct load of $resolved — start mhrv-rs proxy first")
            return
        }
        runOnMain { getActiveWebView()?.loadUrl(resolved) }
    }

    fun reloadActive() {
        if (!isProxyReady()) {
            onLog("WARN", "Reload blocked — mhrv-rs proxy is stopped")
            return
        }
        runOnMain {
            val wv = getActiveWebView() ?: return@runOnMain
            val activeUrl = _tabs.value.firstOrNull { it.id == _activeTabId.value }?.url
            if (wv.url.isNullOrBlank() || wv.url == "about:blank") {
                activeUrl?.let { wv.loadUrl(it) }
            } else {
                wv.reload()
            }
        }
    }

    fun goBackActive() {
        runOnMain { getActiveWebView()?.takeIf { it.canGoBack() }?.goBack() }
    }

    fun goForwardActive() {
        runOnMain { getActiveWebView()?.takeIf { it.canGoForward() }?.goForward() }
    }

    fun toggleDesktopUserAgent() {
        runOnMain {
            val id = _activeTabId.value ?: return@runOnMain
            val wv = webViews[id] ?: return@runOnMain
            val currentDesktop = _tabs.value.firstOrNull { it.id == id }?.desktopMode ?: false
            val nextDesktop = !currentDesktop
            wv.settings.userAgentString = if (nextDesktop) CHROME_DESKTOP_UA else CHROME_MOBILE_UA
            wv.settings.useWideViewPort = true
            wv.settings.loadWithOverviewMode = nextDesktop
            updateTab(id) { it.copy(desktopMode = nextDesktop) }
            wv.reload()
        }
    }

    fun adjustZoom(deltaPercent: Int) {
        runOnMain {
            val id = _activeTabId.value ?: return@runOnMain
            val wv = webViews[id] ?: return@runOnMain
            val nextZoom = (wv.settings.textZoom + deltaPercent).coerceIn(75, 175)
            wv.settings.textZoom = nextZoom
            updateTab(id) { it.copy(textZoom = nextZoom) }
        }
    }

    fun resetZoom() {
        runOnMain {
            val id = _activeTabId.value ?: return@runOnMain
            val wv = webViews[id] ?: return@runOnMain
            wv.settings.textZoom = 100
            updateTab(id) { it.copy(textZoom = 100) }
        }
    }

    fun openFindInPage() {
        _findState.update { it.copy(active = true) }
    }

    fun updateFindQuery(query: String) {
        _findState.update { it.copy(query = query) }
        runOnMain {
            val wv = getActiveWebView() ?: return@runOnMain
            if (query.isBlank()) {
                wv.clearMatches()
                _findState.update { it.copy(activeMatchIndex = 0, totalMatches = 0) }
            } else {
                wv.findAllAsync(query)
            }
        }
    }

    fun findNext(forward: Boolean) {
        runOnMain { getActiveWebView()?.findNext(forward) }
    }

    fun closeFindInPage() {
        runOnMain { getActiveWebView()?.clearMatches() }
        _findState.value = FindInPageState()
    }

    fun clearCacheAndCookies() {
        runOnMain {
            webViews.values.forEach { wv -> wv.clearCache(true) }
            runCatching { WebStorage.getInstance().deleteAllData() }
            runCatching {
                val cm = CookieManager.getInstance()
                cm.removeAllCookies {
                    cm.flush()
                }
            }
            onLog("INFO", "Cleared WebView cache, WebStorage, and CookieManager cookies")
        }
    }

    fun toggleBookmarkForActive() {
        val active = _tabs.value.firstOrNull { it.id == _activeTabId.value } ?: return
        val exists = _bookmarks.value.any { it.url == active.url }
        _bookmarks.update { list ->
            if (exists) list.filterNot { it.url == active.url }
            else listOf(BookmarkEntry(UUID.randomUUID().toString(), active.title, active.url)) + list
        }
        persistBrowserState()
    }

    fun flushCookiesNow() {
        runOnMain { runCatching { CookieManager.getInstance().flush() } }
    }

    fun destroyAll() {
        runOnMain {
            flushCookiesNow()
            webViews.values.forEach { it.destroy() }
            webViews.clear()
        }
    }

    private fun updateTab(tabId: String, transform: (BrowserTab) -> BrowserTab) {
        _tabs.update { list -> list.map { if (it.id == tabId) transform(it) else it } }
    }

    private fun recordHistory(title: String, url: String) {
        _history.update { list ->
            (listOf(HistoryEntry(UUID.randomUUID().toString(), title, url, System.currentTimeMillis())) + list)
                .take(200)
        }
        persistBrowserState()
    }

    private fun loadPersistedBrowserState() {
        if (!stateFile.exists()) {
            _bookmarks.value = listOf(
                BookmarkEntry("bm-1", "YouTube", "https://www.youtube.com"),
                BookmarkEntry("bm-2", "Google Apps Script", "https://script.google.com"),
                BookmarkEntry("bm-3", "Instagram", "https://www.instagram.com"),
                BookmarkEntry("bm-4", "X", "https://x.com")
            )
            return
        }
        runCatching {
            val root = JSONObject(stateFile.readText())
            val bmArr = root.optJSONArray("bookmarks") ?: JSONArray()
            _bookmarks.value = buildList {
                for (i in 0 until bmArr.length()) {
                    val o = bmArr.getJSONObject(i)
                    add(BookmarkEntry(o.getString("id"), o.getString("title"), o.getString("url")))
                }
            }
            val histArr = root.optJSONArray("history") ?: JSONArray()
            _history.value = buildList {
                for (i in 0 until histArr.length()) {
                    val o = histArr.getJSONObject(i)
                    add(HistoryEntry(o.getString("id"), o.getString("title"), o.getString("url"), o.getLong("ts")))
                }
            }
        }
    }

    private fun persistBrowserState() {
        runCatching {
            val root = JSONObject().apply {
                put("bookmarks", JSONArray().apply {
                    _bookmarks.value.forEach { bm ->
                        put(JSONObject().apply {
                            put("id", bm.id)
                            put("title", bm.title)
                            put("url", bm.url)
                        })
                    }
                })
                put("history", JSONArray().apply {
                    _history.value.forEach { h ->
                        put(JSONObject().apply {
                            put("id", h.id)
                            put("title", h.title)
                            put("url", h.url)
                            put("ts", h.visitedAtMs)
                        })
                    }
                })
            }
            stateFile.writeText(root.toString())
        }
    }
}

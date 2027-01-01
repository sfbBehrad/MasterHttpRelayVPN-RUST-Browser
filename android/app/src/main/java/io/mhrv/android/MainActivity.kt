package io.mhrv.android

import android.content.pm.ActivityInfo
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import io.mhrv.android.browser.BrowserTabManager
import io.mhrv.android.browser.ProxiedDownloadManager
import io.mhrv.android.browser.ProxyOverrideController
import io.mhrv.android.browser.ProxyOverrideStatus
import io.mhrv.android.config.MhrvConfig
import io.mhrv.android.config.TomlSerializer
import io.mhrv.android.nativebridge.DiagnosticStage
import io.mhrv.android.nativebridge.MhrvNativeBridge
import io.mhrv.android.nativebridge.NativeLogRecord
import io.mhrv.android.nativebridge.NativeProxyStats
import io.mhrv.android.security.LocalCaTrustVerifier
import io.mhrv.android.service.MhrvProxyService
import io.mhrv.android.service.ProxyRunState
import io.mhrv.android.ui.screens.BrowserScreen
import io.mhrv.android.ui.screens.ConfigScreen
import io.mhrv.android.ui.screens.DashboardScreen
import io.mhrv.android.ui.screens.LogsScreen
import io.mhrv.android.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    private lateinit var caVerifier: LocalCaTrustVerifier
    private lateinit var downloadManager: ProxiedDownloadManager
    private lateinit var tabManager: BrowserTabManager

    private val configState = MutableStateFlow(MhrvConfig())
    private val logsState = MutableStateFlow<List<NativeLogRecord>>(emptyList())
    private val statsState = MutableStateFlow(NativeProxyStats(false, 0, 0, 0, 0, 0, 0))
    private val diagnosticsState = MutableStateFlow<List<DiagnosticStage>>(emptyList())
    private val isTestingState = MutableStateFlow(false)
    private val caFingerprintState = MutableStateFlow("Initializing...")
    private val browserFullscreenState = MutableStateFlow(false)
    private val customVideoFullscreenState = MutableStateFlow(false)
    private val scrollHideBottomBarState = MutableStateFlow(false)

    private var pendingFileCallback: ValueCallback<Array<Uri>>? = null
    private var fullscreenContainer: FrameLayout? = null
    private var fullscreenCustomView: View? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        pendingFileCallback?.onReceiveValue(uris.toTypedArray())
        pendingFileCallback = null
    }

    private val importTomlLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let {
            val raw = contentResolver.openInputStream(it)?.bufferedReader()?.readText().orEmpty()
            TomlSerializer.fromToml(raw).onSuccess { parsed ->
                configState.value = parsed
                saveConfigToDisk(parsed)
                appendUiLog("INFO", "Imported config.toml successfully")
            }
        }
    }

    private val exportTomlLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/toml")
    ) { uri ->
        uri?.let {
            contentResolver.openOutputStream(it)?.use { out ->
                out.write(TomlSerializer.toToml(configState.value).toByteArray())
            }
            appendUiLog("INFO", "Exported config.toml")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)

        loadConfigFromDisk()
        caVerifier = LocalCaTrustVerifier(filesDir)

        MhrvNativeBridge.ensurePrivateRootCa(filesDir)
            .onSuccess { meta ->
                caFingerprintState.value = meta.sha256Fingerprint
                caVerifier.loadLocalRootCa(forceReload = true)
            }
            .onFailure { err ->
                appendUiLog("ERROR", "Root CA bootstrap failed: ${err.message}")
            }

        downloadManager = ProxiedDownloadManager(applicationContext, caVerifier, lifecycleScope)
        tabManager = BrowserTabManager(
            appContext = this,
            caVerifier = caVerifier,
            downloadManager = downloadManager,
            getProxyPort = { configState.value.listenPort },
            isProxyReady = {
                MhrvProxyService.state.value == ProxyRunState.RUNNING &&
                    ProxyOverrideController.isLocked()
            },
            onEnterFullscreen = { view, cb -> enterVideoFullscreen(view, cb) },
            onExitFullscreen = { exitVideoFullscreen() },
            onFileChooserRequest = { callback, params ->
                pendingFileCallback?.onReceiveValue(null)
                pendingFileCallback = callback
                val types = params.acceptTypes.filter { it.isNotBlank() }.ifEmpty { listOf("*/*") }
                fileChooserLauncher.launch(types.toTypedArray())
                true
            },
            onScrollChromeHidden = { hidden ->
                scrollHideBottomBarState.value = hidden
            },
            onLog = { lvl, msg -> appendUiLog(lvl, msg) }
        )

        // CRITICAL: Apply strict WebView ProxyOverride BEFORE instantiating/loading any WebView tab
        lifecycleScope.launch {
            val port = configState.value.listenPort
            when (val status = ProxyOverrideController.applyLocalProxy("127.0.0.1", port)) {
                is ProxyOverrideStatus.Applied -> {
                    appendUiLog("INFO", "WebView strictly locked to ${status.proxyUrl} (zero direct fallback)")
                }
                is ProxyOverrideStatus.Unsupported -> {
                    appendUiLog("ERROR", status.message)
                }
                is ProxyOverrideStatus.Failed -> {
                    appendUiLog("ERROR", status.message)
                }
                is ProxyOverrideStatus.Uninitialized -> Unit
            }
            tabManager.ensureInitialTabReady()
        }

        lifecycleScope.launch(Dispatchers.IO) {
            while (true) {
                val polled = MhrvNativeBridge.pollLogs()
                if (polled.isNotEmpty()) {
                    logsState.update { (it + polled).takeLast(600) }
                }
                statsState.value = MhrvNativeBridge.getStats()
                delay(1200L)
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (fullscreenCustomView != null || browserFullscreenState.value) {
                    exitAnyFullscreen()
                    return
                }
                val wv = tabManager.getActiveWebView()
                if (wv != null && wv.canGoBack()) {
                    wv.goBack()
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })

        setContent {
            MhrvTheme {
                MhrvAppRoot()
            }
        }
    }

    @Composable
    private fun MhrvAppRoot() {
        var selectedNav by remember { mutableIntStateOf(0) }
        val proxyState by MhrvProxyService.state.collectAsState()
        val config by configState.collectAsState()
        val stats by statsState.collectAsState()
        val diagnostics by diagnosticsState.collectAsState()
        val isTesting by isTestingState.collectAsState()
        val logs by logsState.collectAsState()
        val caFp by caFingerprintState.collectAsState()
        val isBrowserFullscreen by browserFullscreenState.collectAsState()
        val isCustomVideoFullscreen by customVideoFullscreenState.collectAsState()
        val hideBottomByScroll by scrollHideBottomBarState.collectAsState()

        val anyFullscreen = isBrowserFullscreen || isCustomVideoFullscreen
        val showBottomBar = !anyFullscreen && !(selectedNav == 0 && hideBottomByScroll)

        // Highest-priority BackHandler: exits fullscreen or HTML5 video fullscreen without navigating WebView history
        BackHandler(enabled = anyFullscreen) {
            exitAnyFullscreen()
        }

        Scaffold(
            containerColor = ObsidianBg,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            bottomBar = {
                AnimatedVisibility(
                    visible = showBottomBar,
                    enter = slideInVertically { it } + fadeIn(tween(180)),
                    exit = slideOutVertically { it } + fadeOut(tween(180))
                ) {
                    SleekCompactBottomBar(
                        selectedIndex = selectedNav,
                        onSelect = { idx ->
                            selectedNav = idx
                            if (idx != 0) scrollHideBottomBarState.value = false
                        }
                    )
                }
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = if (showBottomBar) innerPadding.calculateBottomPadding() else 0.dp)
            ) {
                AnimatedContent(
                    targetState = selectedNav,
                    transitionSpec = {
                        fadeIn(tween(180)) togetherWith fadeOut(tween(140))
                    },
                    label = "mhrv_tab_transition"
                ) { tabIndex ->
                    when (tabIndex) {
                        0 -> BrowserScreen(
                            tabManager = tabManager,
                            downloadManager = downloadManager,
                            proxyState = proxyState,
                            isFullscreen = isBrowserFullscreen,
                            isCustomVideoViewActive = isCustomVideoFullscreen,
                            onSetFullscreen = { enabled -> setBrowserFullscreen(enabled) },
                            onExitFullscreen = { exitAnyFullscreen() },
                            onEnsureProxyStarted = { MhrvProxyService.start(this@MainActivity, config) }
                        )
                        1 -> DashboardScreen(
                            config = config,
                            proxyState = proxyState,
                            stats = stats,
                            diagnostics = diagnostics,
                            isTesting = isTesting,
                            caFingerprint = caFp,
                            onToggleStartStop = {
                                if (proxyState == ProxyRunState.RUNNING) MhrvProxyService.stop(this@MainActivity)
                                else MhrvProxyService.start(this@MainActivity, config)
                            },
                            onSelectMode = { mode ->
                                val next = config.copy(mode = mode)
                                configState.value = next
                                saveConfigToDisk(next)
                            },
                            onRunDiagnostics = { runDiagnostics() },
                            onToggleExternalProxy = { enabled ->
                                val next = config.copy(exposeExternalProxy = enabled)
                                configState.value = next
                                saveConfigToDisk(next)
                            }
                        )
                        2 -> ConfigScreen(
                            config = config,
                            onConfigUpdated = { updated ->
                                val portChanged = updated.listenPort != configState.value.listenPort
                                configState.value = updated
                                saveConfigToDisk(updated)
                                if (portChanged) {
                                    lifecycleScope.launch {
                                        ProxyOverrideController.applyLocalProxy("127.0.0.1", updated.listenPort)
                                    }
                                }
                            },
                            onImportToml = {
                                importTomlLauncher.launch(arrayOf("text/plain", "application/toml", "*/*"))
                            },
                            onExportToml = { exportTomlLauncher.launch("mhrv-config.toml") }
                        )
                        else -> LogsScreen(
                            logs = logs,
                            onClearLogs = { logsState.value = emptyList() }
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun SleekCompactBottomBar(
        selectedIndex: Int,
        onSelect: (Int) -> Unit
    ) {
        val items = listOf(
            "Browser" to Icons.Default.Public,
            "Dashboard" to Icons.Default.Dashboard,
            "Config" to Icons.Default.Tune,
            "Logs" to Icons.Default.Terminal
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(ObsidianCard)
                .border(width = 1.dp, color = ObsidianBorder, shape = RoundedCornerShape(0.dp))
                .navigationBarsPadding()
                .padding(horizontal = 10.dp, vertical = 6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceAround,
                verticalAlignment = Alignment.CenterVertically
            ) {
                items.forEachIndexed { idx, (label, icon) ->
                    CompactNavItem(
                        label = label,
                        icon = icon,
                        selected = selectedIndex == idx,
                        onClick = { onSelect(idx) }
                    )
                }
            }
        }
    }

    @Composable
    private fun CompactNavItem(
        label: String,
        icon: ImageVector,
        selected: Boolean,
        onClick: () -> Unit
    ) {
        val tint = if (selected) AccentEmerald else TextMuted
        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(if (selected) AccentEmerald.copy(alpha = 0.12f) else ObsidianCard)
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(19.dp))
            Text(
                text = label,
                color = tint,
                fontSize = 10.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            )
        }
    }

    private fun exitAnyFullscreen() {
        if (fullscreenCustomView != null || customVideoFullscreenState.value) {
            exitVideoFullscreen()
        } else if (browserFullscreenState.value) {
            setBrowserFullscreen(false)
        }
    }

    private fun setBrowserFullscreen(enabled: Boolean) {
        browserFullscreenState.value = enabled
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (enabled) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    private fun enterVideoFullscreen(customView: View, callback: WebChromeClient.CustomViewCallback) {
        val decor = window.decorView as ViewGroup
        val container = FrameLayout(this).apply {
            setBackgroundColor(AndroidColor.BLACK)
            addView(
                customView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        decor.addView(
            container,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        fullscreenContainer = container
        fullscreenCustomView = customView
        fullscreenCallback = callback
        customVideoFullscreenState.value = true
        browserFullscreenState.value = true
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        WindowCompat.getInsetsController(window, decor).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun exitVideoFullscreen() {
        val decor = window.decorView as ViewGroup
        fullscreenContainer?.let { decor.removeView(it) }
        val cb = fullscreenCallback
        fullscreenContainer = null
        fullscreenCustomView = null
        fullscreenCallback = null
        cb?.onCustomViewHidden()
        customVideoFullscreenState.value = false
        browserFullscreenState.value = false
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        WindowCompat.getInsetsController(window, decor).show(WindowInsetsCompat.Type.systemBars())
    }

    private fun runDiagnostics() {
        isTestingState.value = true
        lifecycleScope.launch(Dispatchers.IO) {
            diagnosticsState.value = MhrvNativeBridge.runConnectionDiagnostics()
            isTestingState.value = false
        }
    }

    private fun configFile(): File = File(filesDir, "config.toml")

    private fun loadConfigFromDisk() {
        val file = configFile()
        if (file.exists()) {
            TomlSerializer.fromToml(file.readText()).onSuccess { configState.value = it }
        }
    }

    private fun saveConfigToDisk(cfg: MhrvConfig) {
        runCatching { configFile().writeText(TomlSerializer.toToml(cfg)) }
    }

    private fun appendUiLog(level: String, message: String) {
        logsState.update {
            (it + NativeLogRecord(
                timestamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date()),
                source = "webview-proxy",
                level = level,
                message = message
            )).takeLast(600)
        }
    }

    override fun onPause() {
        super.onPause()
        runCatching { CookieManager.getInstance().flush() }
    }

    override fun onStop() {
        super.onStop()
        runCatching { CookieManager.getInstance().flush() }
    }

    override fun onDestroy() {
        tabManager.destroyAll()
        super.onDestroy()
    }
}

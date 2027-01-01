package io.mhrv.android.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import io.mhrv.android.browser.BrowserTabManager
import io.mhrv.android.browser.ProxiedDownloadManager
import io.mhrv.android.service.ProxyRunState
import io.mhrv.android.ui.theme.*
import kotlinx.coroutines.delay

@Composable
fun BrowserScreen(
    tabManager: BrowserTabManager,
    downloadManager: ProxiedDownloadManager,
    proxyState: ProxyRunState,
    isFullscreen: Boolean,
    isCustomVideoViewActive: Boolean,
    onSetFullscreen: (Boolean) -> Unit,
    onExitFullscreen: () -> Unit,
    onEnsureProxyStarted: () -> Unit
) {
    val context = LocalContext.current
    val tabs by tabManager.tabs.collectAsState()
    val activeTabId by tabManager.activeTabId.collectAsState()
    val bookmarks by tabManager.bookmarks.collectAsState()
    val history by tabManager.history.collectAsState()
    val downloads by downloadManager.downloads.collectAsState()
    val sslWarning by tabManager.sslWarning.collectAsState()
    val findState by tabManager.findState.collectAsState()

    val activeTab = tabs.firstOrNull { it.id == activeTabId }
    var urlInput by remember(activeTab?.id, activeTab?.url) { mutableStateOf(activeTab?.url.orEmpty()) }
    var showTabSwitcher by remember { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    var activeDrawer by remember { mutableStateOf<String?>(null) }
    var showClearDataConfirm by remember { mutableStateOf(false) }

    val anyFullscreen = isFullscreen || isCustomVideoViewActive
    var showExitPill by remember { mutableStateOf(false) }
    var revealTrigger by remember { mutableIntStateOf(0) }

    // Top-priority BackHandler: exits fullscreen cleanly without navigating WebView history or closing app
    BackHandler(enabled = anyFullscreen) {
        onExitFullscreen()
    }

    // Show subtle Exit Fullscreen / Back hint for 3s upon entering fullscreen or swiping down from top edge
    LaunchedEffect(anyFullscreen, revealTrigger) {
        if (anyFullscreen) {
            showExitPill = true
            delay(3000L)
            showExitPill = false
        } else {
            showExitPill = false
        }
    }

    LaunchedEffect(proxyState) {
        if (proxyState == ProxyRunState.RUNNING) {
            tabManager.loadActiveTabIfReady()
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(ObsidianBg)) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Sleek Obsidian Browser Top Chrome (auto-hides in Fullscreen Mode)
            AnimatedVisibility(
                visible = !isFullscreen,
                enter = slideInVertically { -it } + fadeIn(),
                exit = slideOutVertically { -it } + fadeOut()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(ObsidianCard)
                        .statusBarsPadding()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        IconButton(
                            onClick = { tabManager.goBackActive() },
                            enabled = activeTab?.canGoBack == true,
                            modifier = Modifier.size(34.dp)
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back",
                                modifier = Modifier.size(19.dp)
                            )
                        }

                        // Arc/Brave-style compact URL bar with Local CA Verified Shield
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .height(38.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(ObsidianBg)
                                .border(1.dp, ObsidianBorder, RoundedCornerShape(12.dp))
                                .padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = if (activeTab?.verifiedByLocalCa == true) Icons.Default.VerifiedUser else Icons.Default.Lock,
                                contentDescription = "TLS Verified",
                                tint = if (activeTab?.verifiedByLocalCa == true) AccentEmerald else TextMuted,
                                modifier = Modifier.size(16.dp)
                            )
                            BasicTextField(
                                value = urlInput,
                                onValueChange = { urlInput = it },
                                singleLine = true,
                                cursorBrush = SolidColor(AccentCyan),
                                textStyle = TextStyle(
                                    color = TextPrimary,
                                    fontSize = 13.sp,
                                    fontFamily = FontFamily.Monospace
                                ),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                keyboardActions = KeyboardActions(onGo = { tabManager.navigateActive(urlInput) }),
                                modifier = Modifier.weight(1f)
                            )
                        }

                        // Dedicated Fullscreen Toggle Button
                        IconButton(
                            onClick = { onSetFullscreen(true) },
                            modifier = Modifier.size(34.dp)
                        ) {
                            Icon(
                                Icons.Default.Fullscreen,
                                contentDescription = "Enter Fullscreen",
                                tint = AccentCyan,
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        // Multi-Tab Counter Button
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .border(1.5.dp, ObsidianBorder, RoundedCornerShape(9.dp))
                                .clickable { showTabSwitcher = !showTabSwitcher },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "${tabs.size}",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                color = TextPrimary
                            )
                        }

                        // Routine Browser Features Overflow Menu
                        Box {
                            IconButton(onClick = { showMenu = true }, modifier = Modifier.size(34.dp)) {
                                Icon(Icons.Default.MoreVert, contentDescription = "Browser Menu", modifier = Modifier.size(20.dp))
                            }
                            DropdownMenu(
                                expanded = showMenu,
                                onDismissRequest = { showMenu = false },
                                containerColor = ObsidianElevated
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Reload") },
                                    leadingIcon = { Icon(Icons.Default.Refresh, null) },
                                    onClick = { showMenu = false; tabManager.reloadActive() }
                                )
                                DropdownMenuItem(
                                    text = { Text("Forward") },
                                    leadingIcon = { Icon(Icons.AutoMirrored.Filled.ArrowForward, null) },
                                    onClick = { showMenu = false; tabManager.goForwardActive() }
                                )
                                DropdownMenuItem(
                                    text = { Text("Find in Page") },
                                    leadingIcon = { Icon(Icons.Default.Search, null) },
                                    onClick = { showMenu = false; tabManager.openFindInPage() }
                                )
                                DropdownMenuItem(
                                    text = { Text("Share URL") },
                                    leadingIcon = { Icon(Icons.Default.Share, null) },
                                    onClick = {
                                        showMenu = false
                                        val shareUrl = activeTab?.url.orEmpty()
                                        val intent = Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(Intent.EXTRA_TEXT, shareUrl)
                                        }
                                        context.startActivity(Intent.createChooser(intent, "Share URL"))
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Copy URL") },
                                    leadingIcon = { Icon(Icons.Default.ContentCopy, null) },
                                    onClick = {
                                        showMenu = false
                                        val cm = context.getSystemService(ClipboardManager::class.java)
                                        cm?.setPrimaryClip(ClipData.newPlainText("URL", activeTab?.url.orEmpty()))
                                    }
                                )
                                DropdownMenuItem(
                                    text = {
                                        Text(if (activeTab?.desktopMode == true) "Mobile Site" else "Desktop Site (Chrome)")
                                    },
                                    leadingIcon = { Icon(Icons.Default.DesktopWindows, null) },
                                    onClick = { showMenu = false; tabManager.toggleDesktopUserAgent() }
                                )
                                HorizontalDivider(color = ObsidianBorder)
                                // Inline Zoom Controls Row
                                DropdownMenuItem(
                                    text = {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Text("Zoom", fontSize = 13.sp)
                                            Spacer(Modifier.weight(1f))
                                            Text(
                                                "−",
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(6.dp))
                                                    .background(ObsidianCard)
                                                    .clickable { tabManager.adjustZoom(-15) }
                                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                                            )
                                            Text(
                                                "${activeTab?.textZoom ?: 100}%",
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 12.sp,
                                                modifier = Modifier.clickable { tabManager.resetZoom() }
                                            )
                                            Text(
                                                "+",
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(6.dp))
                                                    .background(ObsidianCard)
                                                    .clickable { tabManager.adjustZoom(15) }
                                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                                            )
                                        }
                                    },
                                    onClick = {}
                                )
                                HorizontalDivider(color = ObsidianBorder)
                                DropdownMenuItem(
                                    text = { Text("Bookmark Page") },
                                    leadingIcon = { Icon(Icons.Default.BookmarkAdd, null) },
                                    onClick = { showMenu = false; tabManager.toggleBookmarkForActive() }
                                )
                                DropdownMenuItem(
                                    text = { Text("Bookmarks (${bookmarks.size})") },
                                    onClick = { showMenu = false; activeDrawer = "bookmarks" }
                                )
                                DropdownMenuItem(
                                    text = { Text("History (${history.size})") },
                                    onClick = { showMenu = false; activeDrawer = "history" }
                                )
                                DropdownMenuItem(
                                    text = { Text("Downloads (${downloads.size})") },
                                    onClick = { showMenu = false; activeDrawer = "downloads" }
                                )
                                HorizontalDivider(color = ObsidianBorder)
                                DropdownMenuItem(
                                    text = { Text("Clear Cache & Cookies", color = StatusCrimson) },
                                    leadingIcon = { Icon(Icons.Default.DeleteSweep, null, tint = StatusCrimson) },
                                    onClick = { showMenu = false; showClearDataConfirm = true }
                                )
                            }
                        }
                    }

                    // Find-in-Page Bar
                    AnimatedVisibility(visible = findState.active) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(ObsidianElevated)
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            BasicTextField(
                                value = findState.query,
                                onValueChange = { tabManager.updateFindQuery(it) },
                                singleLine = true,
                                cursorBrush = SolidColor(AccentCyan),
                                textStyle = TextStyle(color = TextPrimary, fontSize = 13.sp),
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(ObsidianBg)
                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                            Text(
                                text = "${findState.activeMatchIndex}/${findState.totalMatches}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = TextMuted
                            )
                            IconButton(onClick = { tabManager.findNext(false) }, modifier = Modifier.size(30.dp)) {
                                Icon(Icons.Default.KeyboardArrowUp, "Previous match")
                            }
                            IconButton(onClick = { tabManager.findNext(true) }, modifier = Modifier.size(30.dp)) {
                                Icon(Icons.Default.KeyboardArrowDown, "Next match")
                            }
                            IconButton(onClick = { tabManager.closeFindInPage() }, modifier = Modifier.size(30.dp)) {
                                Icon(Icons.Default.Close, "Close find")
                            }
                        }
                    }

                    if (activeTab?.isLoading == true) {
                        LinearProgressIndicator(
                            progress = { (activeTab.progress.coerceIn(5, 100)) / 100f },
                            modifier = Modifier.fillMaxWidth().height(2.dp),
                            color = AccentCyan,
                            trackColor = ObsidianBg
                        )
                    } else {
                        HorizontalDivider(color = ObsidianBorder, thickness = 1.dp)
                    }
                }
            }

            // Native SwipeRefreshLayout wrapping retained live WebView (strictly top-only Pull-to-Refresh)
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        SwipeRefreshLayout(ctx).apply {
                            setColorSchemeColors(0xFF10B981.toInt(), 0xFF06B6D4.toInt())
                            setProgressBackgroundColorSchemeColor(0xFF141923.toInt())
                            setDistanceToTriggerSync(280)
                            val host = FrameLayout(ctx)
                            addView(
                                host,
                                ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                            )
                            // CRITICAL: SwipeRefreshLayout's direct child is a FrameLayout, NOT the WebView.
                            // Strictly block pull-to-refresh whenever the WebView is not at scrollY == 0.
                            setOnChildScrollUpCallback { _, _ ->
                                val wv = tabManager.getActiveWebView()
                                wv == null || wv.scrollY > 0 || wv.canScrollVertically(-1)
                            }
                            setOnRefreshListener {
                                val wv = tabManager.getActiveWebView()
                                if (wv == null || wv.scrollY > 0 || wv.canScrollVertically(-1)) {
                                    isRefreshing = false
                                } else {
                                    tabManager.reloadActive()
                                    isRefreshing = false
                                }
                            }
                        }
                    },
                    update = { swipeLayout ->
                        swipeLayout.isEnabled = !anyFullscreen && proxyState == ProxyRunState.RUNNING
                        swipeLayout.isRefreshing =
                            proxyState == ProxyRunState.RUNNING &&
                            activeTab?.isLoading == true &&
                            (activeTab.progress < 25)
                        val host = swipeLayout.getChildAt(0) as? FrameLayout ?: return@AndroidView
                        val currentWv = tabManager.getActiveWebView() ?: return@AndroidView
                        if (host.childCount != 1 || host.getChildAt(0) !== currentWv) {
                            host.removeAllViews()
                            (currentWv.parent as? ViewGroup)?.removeView(currentWv)
                            host.addView(
                                currentWv,
                                FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                            )
                        }
                    }
                )

                // Zero-Direct-Fallback Guard: Never allow direct ISP IP leak when local proxy is stopped
                if (proxyState != ProxyRunState.RUNNING && !showTabSwitcher) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(ObsidianBg.copy(alpha = 0.96f))
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MhrvCardShape)
                                .border(1.dp, ObsidianBorder, MhrvCardShape)
                                .background(ObsidianCard)
                                .padding(22.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Shield,
                                contentDescription = null,
                                tint = if (proxyState == ProxyRunState.STARTING) StatusAmber else StatusCrimson,
                                modifier = Modifier.size(40.dp)
                            )
                            Text(
                                text = when (proxyState) {
                                    ProxyRunState.STARTING -> "Starting mhrv-rs Relay Engine..."
                                    ProxyRunState.DEGRADED -> "Proxy Error — Direct Traffic Blocked"
                                    else -> "Proxy Not Running"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = TextPrimary
                            )
                            Text(
                                text = "Browser traffic is strictly locked to 127.0.0.1 with zero direct fallback so your real IP can never leak.",
                                fontSize = 13.sp,
                                color = TextMuted
                            )
                            Button(
                                onClick = onEnsureProxyStarted,
                                enabled = proxyState != ProxyRunState.STARTING,
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = AccentEmerald)
                            ) {
                                Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    if (proxyState == ProxyRunState.STARTING) "Connecting..." else "Start mhrv-rs Engine",
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }

                // Multi-Tab Switcher Grid Overlay
                if (showTabSwitcher) {
                    Surface(modifier = Modifier.fillMaxSize(), color = ObsidianBg) {
                        Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "Open Tabs (${tabs.size})",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Button(
                                    onClick = {
                                        tabManager.createTab()
                                        showTabSwitcher = false
                                    },
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Icon(Icons.Default.Add, null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("New Tab")
                                }
                            }
                            Spacer(Modifier.height(14.dp))
                            LazyVerticalGrid(
                                columns = GridCells.Fixed(2),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                items(tabs, key = { it.id }) { tab ->
                                    val selected = tab.id == activeTabId
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(MhrvCardShape)
                                            .border(
                                                width = if (selected) 1.5.dp else 1.dp,
                                                color = if (selected) AccentEmerald else ObsidianBorder,
                                                shape = MhrvCardShape
                                            )
                                            .background(ObsidianCard)
                                            .clickable {
                                                tabManager.selectTab(tab.id)
                                                showTabSwitcher = false
                                            }
                                            .padding(14.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = tab.title,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                fontWeight = FontWeight.SemiBold,
                                                fontSize = 13.sp,
                                                modifier = Modifier.weight(1f)
                                            )
                                            IconButton(
                                                onClick = { tabManager.closeTab(tab.id) },
                                                modifier = Modifier.size(24.dp)
                                            ) {
                                                Icon(Icons.Default.Close, "Close Tab", modifier = Modifier.size(15.dp))
                                            }
                                        }
                                        Spacer(Modifier.height(6.dp))
                                        Text(
                                            text = tab.url,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            color = TextMuted
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Invisible top-edge swipe-down sensor to temporarily reveal Exit Fullscreen pill for 3s
        if (anyFullscreen) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .height(36.dp)
                    .pointerInput(Unit) {
                        detectVerticalDragGestures { _, dragAmount ->
                            if (dragAmount > 12f) {
                                revealTrigger++
                            }
                        }
                    }
            )
        }

        // Auto-hiding semi-transparent Exit Fullscreen pill (fades out after 3s)
        AnimatedVisibility(
            visible = anyFullscreen && showExitPill,
            enter = fadeIn() + slideInVertically { -it },
            exit = fadeOut() + slideOutVertically { -it },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 18.dp)
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(ObsidianCard.copy(alpha = 0.82f))
                    .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(14.dp))
                    .clickable { onExitFullscreen() }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    Icons.Default.FullscreenExit,
                    contentDescription = "Exit Fullscreen",
                    tint = AccentCyan,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    "Exit Fullscreen • Press Back",
                    color = TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }

    // Strict SSL Security Warning Modal
    sslWarning?.let { warning ->
        AlertDialog(
            onDismissRequest = { tabManager.dismissSslWarning() },
            containerColor = ObsidianCard,
            icon = { Icon(Icons.Default.GppBad, contentDescription = null, tint = StatusCrimson) },
            title = { Text("Untrusted Certificate Blocked") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Connection aborted because the presented TLS certificate was NOT signed by this app's private mhrv-rs Root CA.")
                    Text("URL: ${warning.url}", fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    Text("Reason: ${warning.reason}", fontSize = 12.sp, color = StatusCrimson)
                    Text("Issuer: ${warning.issuerDn}", fontSize = 11.sp, color = TextMuted)
                }
            },
            confirmButton = {
                TextButton(onClick = { tabManager.dismissSslWarning() }) { Text("Close") }
            }
        )
    }

    // Confirm Clear Cache & Cookies
    if (showClearDataConfirm) {
        AlertDialog(
            onDismissRequest = { showClearDataConfirm = false },
            containerColor = ObsidianCard,
            title = { Text("Clear Cache & Cookies?") },
            text = { Text("This clears cached pages, WebStorage, and saved site cookies across all tabs.") },
            confirmButton = {
                TextButton(onClick = {
                    tabManager.clearCacheAndCookies()
                    showClearDataConfirm = false
                }) { Text("Clear", color = StatusCrimson) }
            },
            dismissButton = {
                TextButton(onClick = { showClearDataConfirm = false }) { Text("Cancel") }
            }
        )
    }

    // Bookmarks / History / Downloads Dialog
    activeDrawer?.let { drawer ->
        AlertDialog(
            onDismissRequest = { activeDrawer = null },
            containerColor = ObsidianCard,
            title = { Text(drawer.replaceFirstChar { it.uppercase() }) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    when (drawer) {
                        "bookmarks" -> bookmarks.forEach { bm ->
                            Text(
                                text = "${bm.title} — ${bm.url}",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth().clickable {
                                    tabManager.navigateActive(bm.url)
                                    activeDrawer = null
                                }
                            )
                        }
                        "history" -> history.take(15).forEach { h ->
                            Text(
                                text = "${h.title} — ${h.url}",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth().clickable {
                                    tabManager.navigateActive(h.url)
                                    activeDrawer = null
                                }
                            )
                        }
                        "downloads" -> if (downloads.isEmpty()) {
                            Text("No downloads yet. Files download via 127.0.0.1 proxy.")
                        } else {
                            downloads.forEach { dl ->
                                Text("${dl.fileName} (${dl.status})", fontSize = 13.sp)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { activeDrawer = null }) { Text("Done") }
            }
        )
    }
}

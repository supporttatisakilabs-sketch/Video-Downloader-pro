package com.example.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.R
import com.example.core.FastMetadataProvider
import com.example.core.MediaFormatters
import com.example.core.MediaPrefetchCoordinator
import com.example.core.PrefetchStatus

private const val SPA_URL_HOOK_JS = """
(function() {
  if (window.__vdpUrlHookInstalled) return;
  window.__vdpUrlHookInstalled = true;
  var lastUrl = location.href;
  var lastPlayedUrl = '';
  var lastMetaSig = '';
  function sendMeta() {
    if (!window.AndroidUrlBridge || !window.AndroidUrlBridge.onPageMeta) return;
    var title = document.title || '';
    var og = document.querySelector('meta[property="og:image"]') || document.querySelector('meta[name="twitter:image"]');
    var thumb = og ? (og.getAttribute('content') || '') : '';
    var v = document.querySelector('video');
    var dur = (v && isFinite(v.duration) && v.duration > 0) ? Math.floor(v.duration) : 0;
    var sig = location.href + '|' + title + '|' + thumb + '|' + dur;
    if (sig !== lastMetaSig && (title || thumb || dur > 0)) {
      lastMetaSig = sig;
      window.AndroidUrlBridge.onPageMeta(location.href, title, thumb, dur);
    }
  }
  function notify() {
    if (location.href !== lastUrl) {
      lastUrl = location.href;
      lastPlayedUrl = '';
      lastMetaSig = '';
      if (window.AndroidUrlBridge && window.AndroidUrlBridge.onUrlChanged) {
        window.AndroidUrlBridge.onUrlChanged(location.href);
      }
      setTimeout(sendMeta, 250);
    }
  }
  var origPush = history.pushState;
  history.pushState = function() {
    var ret = origPush.apply(this, arguments);
    setTimeout(notify, 40);
    return ret;
  };
  var origReplace = history.replaceState;
  history.replaceState = function() {
    var ret = origReplace.apply(this, arguments);
    setTimeout(notify, 40);
    return ret;
  };
  window.addEventListener('popstate', notify);
  window.addEventListener('hashchange', notify);
  document.addEventListener('loadedmetadata', function(e) {
    if (e && e.target && e.target.tagName === 'VIDEO') {
      sendMeta();
    }
  }, true);
  document.addEventListener('play', function(e) {
    if (e && e.target && e.target.tagName === 'VIDEO') {
      sendMeta();
      if (location.href !== lastPlayedUrl) {
        lastPlayedUrl = location.href;
        if (window.AndroidUrlBridge && window.AndroidUrlBridge.onVideoPlay) {
          window.AndroidUrlBridge.onVideoPlay(location.href);
        }
      }
    }
  }, true);
  sendMeta();
  setInterval(notify, 800);
})();
"""

private class UrlBridge(
    private val onChanged: (String) -> Unit,
    private val onVideoPlay: (String) -> Unit,
    private val onPageMeta: (String, String?, String?, Long?) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun onUrlChanged(url: String?) {
        if (!url.isNullOrBlank()) {
            mainHandler.post { onChanged(url) }
        }
    }

    @JavascriptInterface
    fun onVideoPlay(url: String?) {
        if (!url.isNullOrBlank()) {
            mainHandler.post { onVideoPlay(url) }
        }
    }

    @JavascriptInterface
    fun onPageMeta(url: String?, title: String?, thumb: String?, durationSec: Long) {
        if (!url.isNullOrBlank()) {
            val dur = durationSec.takeIf { it > 0L }
            mainHandler.post { onPageMeta(url, title, thumb, dur) }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserScreen(
    initialUrl: String,
    pendingTargetUrl: String?,
    onUrlChanged: (String) -> Unit,
    onVideoPlayDetected: (String) -> Unit,
    onPageMetaDetected: (String, String?, String?, Long?) -> Unit,
    onDirectStreamDetected: (String, String) -> Unit,
    onTargetUrlConsumed: () -> Unit,
    isEngineReady: Boolean,
    prefetchStatuses: Map<String, PrefetchStatus>,
    directStreamKeys: Set<String>,
    onDownloadCurrentUrl: (String) -> Unit
) {
    val context = LocalContext.current
    val startUrl = pendingTargetUrl ?: initialUrl
    var addressInput by remember { mutableStateOf(startUrl) }
    var currentUrl by remember { mutableStateOf(startUrl) }
    var playingVideoCanonicalUrl by remember { mutableStateOf<String?>(null) }
    var loadProgress by remember { mutableIntStateOf(0) }
    var canGoBack by remember { mutableStateOf(false) }
    var canGoForward by remember { mutableStateOf(false) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val latestPageUrlRef = remember { java.util.concurrent.atomic.AtomicReference(startUrl) }

    val webView = remember(context) {
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.setSupportZoom(true)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false

            addJavascriptInterface(
                UrlBridge(
                    onChanged = { spaUrl ->
                        latestPageUrlRef.set(spaUrl)
                        currentUrl = spaUrl
                        addressInput = spaUrl
                        onUrlChanged(spaUrl)
                        canGoBack = this.canGoBack()
                        canGoForward = this.canGoForward()
                    },
                    onVideoPlay = { playedUrl ->
                        latestPageUrlRef.set(playedUrl)
                        currentUrl = playedUrl
                        addressInput = playedUrl
                        playingVideoCanonicalUrl = MediaPrefetchCoordinator.canonicalizeUrl(playedUrl)
                        onVideoPlayDetected(playedUrl)
                    },
                    onPageMeta = { metaUrl, title, thumb, durationSec ->
                        onPageMetaDetected(metaUrl, title, thumb, durationSec)
                    }
                ),
                "AndroidUrlBridge"
            )

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    loadProgress = newProgress
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val scheme = request?.url?.scheme?.lowercase()
                    return scheme != "http" && scheme != "https"
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val reqUrl = request?.url?.toString()
                    if (!reqUrl.isNullOrBlank() && FastMetadataProvider.isDirectMediaUrl(reqUrl)) {
                        val pageUrl = latestPageUrlRef.get().orEmpty()
                        if (pageUrl.isNotBlank()) {
                            mainHandler.post { onDirectStreamDetected(pageUrl, reqUrl) }
                        }
                    }
                    // Strictly non-blocking read-only observation.
                    return null
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    if (!url.isNullOrBlank()) {
                        latestPageUrlRef.set(url)
                        currentUrl = url
                        addressInput = url
                        onUrlChanged(url)
                    }
                    canGoBack = view?.canGoBack() == true
                    canGoForward = view?.canGoForward() == true
                    view?.evaluateJavascript(SPA_URL_HOOK_JS, null)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (!url.isNullOrBlank()) {
                        latestPageUrlRef.set(url)
                        currentUrl = url
                        addressInput = url
                        onUrlChanged(url)
                    }
                    canGoBack = view?.canGoBack() == true
                    canGoForward = view?.canGoForward() == true
                    view?.evaluateJavascript(SPA_URL_HOOK_JS, null)
                }

                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                    if (!url.isNullOrBlank()) {
                        latestPageUrlRef.set(url)
                        currentUrl = url
                        addressInput = url
                        onUrlChanged(url)
                    }
                    canGoBack = view?.canGoBack() == true
                    canGoForward = view?.canGoForward() == true
                    view?.evaluateJavascript(SPA_URL_HOOK_JS, null)
                }
            }
            loadUrl(startUrl)
        }
    }

    LaunchedEffect(pendingTargetUrl) {
        if (!pendingTargetUrl.isNullOrBlank()) {
            latestPageUrlRef.set(pendingTargetUrl)
            addressInput = pendingTargetUrl
            currentUrl = pendingTargetUrl
            onUrlChanged(pendingTargetUrl)
            webView.loadUrl(pendingTargetUrl)
            onTargetUrlConsumed()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webView.stopLoading()
            webView.destroy()
        }
    }

    val canonicalCurrentUrl = remember(currentUrl) {
        MediaPrefetchCoordinator.canonicalizeUrl(currentUrl)
    }
    val prefetchStatus = prefetchStatuses[canonicalCurrentUrl] ?: PrefetchStatus.Idle
    val hasDirectStream = canonicalCurrentUrl in directStreamKeys
    val isVideoPage = remember(currentUrl, canonicalCurrentUrl, playingVideoCanonicalUrl, hasDirectStream) {
        MediaFormatters.isLikelyVideoPage(currentUrl) ||
            playingVideoCanonicalUrl == canonicalCurrentUrl ||
            hasDirectStream
    }

    val navigateToInput = {
        val raw = addressInput.trim()
        val normalized = when {
            raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true) -> raw
            raw.contains(".") && !raw.contains(" ") -> "https://$raw"
            else -> "https://www.google.com/search?q=${raw.replace(" ", "+")}"
        }
        webView.loadUrl(normalized)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surfaceContainer,
            tonalElevation = 2.dp
        ) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = { if (webView.canGoBack()) webView.goBack() },
                        enabled = canGoBack,
                        modifier = Modifier.testTag("browser_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.cd_browser_back),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    IconButton(
                        onClick = { if (webView.canGoForward()) webView.goForward() },
                        enabled = canGoForward,
                        modifier = Modifier.testTag("browser_forward_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                            contentDescription = stringResource(R.string.cd_browser_forward),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    OutlinedTextField(
                        value = addressInput,
                        onValueChange = { addressInput = it },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("browser_address_input"),
                        placeholder = { Text(stringResource(R.string.browser_url_placeholder)) },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { navigateToInput() }),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow
                        ),
                        trailingIcon = {
                            IconButton(
                                onClick = navigateToInput,
                                modifier = Modifier.testTag("browser_go_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Search,
                                    contentDescription = stringResource(R.string.cd_browser_go),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    )
                    IconButton(
                        onClick = { webView.reload() },
                        modifier = Modifier.testTag("browser_refresh_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = stringResource(R.string.cd_browser_refresh),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                if (loadProgress in 1..99) {
                    LinearProgressIndicator(
                        progress = { loadProgress / 100f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp),
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                factory = { webView },
                modifier = Modifier.fillMaxSize()
            )

            Surface(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 12.dp, bottom = 18.dp, end = 160.dp),
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f),
                border = BorderStroke(
                    1.dp,
                    if (isVideoPage) MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
                    else MaterialTheme.colorScheme.outlineVariant
                )
            ) {
                Text(
                    text = when {
                        !isVideoPage -> stringResource(R.string.browser_no_video_detected)
                        prefetchStatus is PrefetchStatus.Ready -> stringResource(R.string.browser_prefetch_ready)
                        prefetchStatus is PrefetchStatus.Loading -> stringResource(R.string.browser_prefetch_loading)
                        else -> stringResource(R.string.browser_video_detected)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isVideoPage) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            val fabActive = isVideoPage && isEngineReady
            ExtendedFloatingActionButton(
                onClick = {
                    if (fabActive) {
                        onDownloadCurrentUrl(currentUrl)
                    }
                },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp)
                    .testTag("browser_download_fab"),
                containerColor = if (fabActive) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                },
                contentColor = if (fabActive) {
                    MaterialTheme.colorScheme.onPrimary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                expanded = true,
                icon = {
                    when {
                        fabActive && prefetchStatus is PrefetchStatus.Loading -> {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                        }
                        fabActive && prefetchStatus is PrefetchStatus.Ready -> {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = stringResource(R.string.cd_prefetch_ready),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        else -> {
                            Icon(
                                imageVector = Icons.Rounded.Download,
                                contentDescription = stringResource(R.string.browser_fab_download)
                            )
                        }
                    }
                },
                text = {
                    Text(stringResource(R.string.browser_fab_download))
                }
            )
        }
    }
}

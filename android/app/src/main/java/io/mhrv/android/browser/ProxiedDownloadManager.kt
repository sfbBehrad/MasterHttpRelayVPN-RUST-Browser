package io.mhrv.android.browser

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.CookieManager
import android.webkit.URLUtil
import io.mhrv.android.security.LocalCaTrustVerifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit

data class DownloadRecord(
    val id: String,
    val fileName: String,
    val url: String,
    val mimeType: String,
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val status: String
)

class ProxiedDownloadManager(
    private val context: Context,
    private val verifier: LocalCaTrustVerifier,
    private val scope: CoroutineScope
) {
    private val _downloads = MutableStateFlow<List<DownloadRecord>>(emptyList())
    val downloads: StateFlow<List<DownloadRecord>> = _downloads

    fun enqueueDownload(
        url: String,
        userAgent: String,
        contentDisposition: String?,
        mimeType: String?,
        proxyHost: String = "127.0.0.1",
        proxyPort: Int = 8085
    ) {
        val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
        val resolvedMime = mimeType ?: "application/octet-stream"
        val id = UUID.randomUUID().toString()

        _downloads.update {
            listOf(DownloadRecord(id, fileName, url, resolvedMime, 0L, -1L, "Downloading")) + it
        }

        scope.launch(Dispatchers.IO) {
            try {
                val (sslContext, trustManager) = verifier.createCompositeSslContext()
                val client = OkHttpClient.Builder()
                    .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(proxyHost, proxyPort)))
                    .sslSocketFactory(sslContext.socketFactory, trustManager)
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .readTimeout(60, TimeUnit.SECONDS)
                    .build()

                val cookies = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("User-Agent", userAgent)
                if (!cookies.isNullOrBlank()) {
                    reqBuilder.header("Cookie", cookies)
                }

                client.newCall(reqBuilder.build()).execute().use { response ->
                    check(response.isSuccessful) { "HTTP ${response.code}" }
                    val body = response.body ?: error("Empty response body")
                    val total = body.contentLength()

                    openDownloadStream(fileName, resolvedMime).use { out ->
                        val buffer = ByteArray(16 * 1024)
                        var copied = 0L
                        val input = body.byteStream()
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            copied += read
                            updateRecord(id, copied, total, "Downloading")
                        }
                        out.flush()
                        updateRecord(id, copied, total, "Completed")
                    }
                }
            } catch (ex: Exception) {
                updateRecord(id, 0L, -1L, "Failed: ${ex.message}")
            }
        }
    }

    private fun openDownloadStream(fileName: String, mimeType: String): OutputStream {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/mhrv-rs")
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Unable to create MediaStore download entry")
            context.contentResolver.openOutputStream(uri) ?: error("Unable to open output stream")
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "mhrv-rs"
            ).apply { mkdirs() }
            File(dir, fileName).outputStream()
        }
    }

    private fun updateRecord(id: String, downloaded: Long, total: Long, status: String) {
        _downloads.update { list ->
            list.map {
                if (it.id == id) it.copy(bytesDownloaded = downloaded, totalBytes = total, status = status)
                else it
            }
        }
    }
}

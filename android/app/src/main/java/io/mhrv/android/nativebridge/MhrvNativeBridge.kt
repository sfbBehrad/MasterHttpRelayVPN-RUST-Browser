package io.mhrv.android.nativebridge

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class LocalCaMetadata(
    val certPath: String,
    val keyPath: String,
    val sha256Fingerprint: String,
    val subjectCn: String,
    val createdFresh: Boolean
)

data class DiagnosticStage(
    val stage: String,
    val passed: Boolean,
    val latencyMs: Long,
    val detail: String
)

data class NativeProxyStats(
    val running: Boolean,
    val bytesTx: Long,
    val bytesRx: Long,
    val activeConnections: Long,
    val dnsCacheEntries: Long,
    val dnsCacheHits: Long,
    val caSignedLeafCount: Long
)

data class NativeLogRecord(
    val timestamp: String,
    val source: String,
    val level: String,
    val message: String
)

object MhrvNativeBridge {
    private val libraryLoaded: Boolean = runCatching {
        System.loadLibrary("mhrv_android")
        true
    }.getOrDefault(false)

    @JvmStatic
    private external fun nativeEnsureRootCa(certDir: String): String

    @JvmStatic
    private external fun nativeValidateToml(tomlRaw: String): String

    @JvmStatic
    private external fun nativeStartProxy(tomlRaw: String, certDir: String): String

    @JvmStatic
    private external fun nativeStopProxy()

    @JvmStatic
    private external fun nativeIsRunning(): Boolean

    @JvmStatic
    private external fun nativeTestConnection(): String

    @JvmStatic
    private external fun nativeGetStatsJson(): String

    @JvmStatic
    private external fun nativePollLogs(): String

    fun ensurePrivateRootCa(filesDir: File): Result<LocalCaMetadata> {
        if (!libraryLoaded) {
            return Result.failure(IllegalStateException("libmhrv_android.so is not loaded for this ABI"))
        }
        return runCatching {
            val certDir = File(filesDir, "certs")
            val raw = nativeEnsureRootCa(certDir.absolutePath)
            val json = JSONObject(raw)
            if (json.has("error")) {
                error(json.getString("error"))
            }
            LocalCaMetadata(
                certPath = json.getString("cert_path"),
                keyPath = json.getString("key_path"),
                sha256Fingerprint = json.getString("sha256_fingerprint"),
                subjectCn = json.getString("subject_cn"),
                createdFresh = json.optBoolean("created_fresh", false)
            )
        }
    }

    fun validateToml(tomlRaw: String): Result<Unit> {
        if (!libraryLoaded) return Result.success(Unit)
        val res = nativeValidateToml(tomlRaw)
        return if (res == "OK") Result.success(Unit)
        else Result.failure(IllegalArgumentException(res))
    }

    fun startProxy(tomlRaw: String, filesDir: File): Result<Unit> {
        if (!libraryLoaded) {
            return Result.failure(IllegalStateException("libmhrv_android.so missing in jniLibs"))
        }
        val certDir = File(filesDir, "certs").absolutePath
        val res = nativeStartProxy(tomlRaw, certDir)
        return if (res == "OK") Result.success(Unit)
        else Result.failure(IllegalStateException(res.removePrefix("ERR: ")))
    }

    fun stopProxy() {
        if (libraryLoaded) nativeStopProxy()
    }

    fun isRunning(): Boolean = libraryLoaded && nativeIsRunning()

    fun runConnectionDiagnostics(): List<DiagnosticStage> {
        if (!libraryLoaded) {
            return listOf(
                DiagnosticStage(
                    stage = "local_proxy",
                    passed = false,
                    latencyMs = 0L,
                    detail = "Native Rust library libmhrv_android.so not loaded."
                )
            )
        }
        return runCatching {
            val arr = JSONArray(nativeTestConnection())
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        DiagnosticStage(
                            stage = obj.getString("stage"),
                            passed = obj.getBoolean("passed"),
                            latencyMs = obj.optLong("latency_ms", 0L),
                            detail = obj.getString("detail")
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun getStats(): NativeProxyStats {
        if (!libraryLoaded) return NativeProxyStats(false, 0, 0, 0, 0, 0, 0)
        return runCatching {
            val obj = JSONObject(nativeGetStatsJson())
            NativeProxyStats(
                running = obj.optBoolean("running", false),
                bytesTx = obj.optLong("bytes_tx", 0L),
                bytesRx = obj.optLong("bytes_rx", 0L),
                activeConnections = obj.optLong("active_connections", 0L),
                dnsCacheEntries = obj.optLong("dns_cache_entries", 0L),
                dnsCacheHits = obj.optLong("dns_cache_hits", 0L),
                caSignedLeafCount = obj.optLong("ca_signed_leaf_count", 0L)
            )
        }.getOrDefault(NativeProxyStats(false, 0, 0, 0, 0, 0, 0))
    }

    fun pollLogs(): List<NativeLogRecord> {
        if (!libraryLoaded) return emptyList()
        return runCatching {
            val arr = JSONArray(nativePollLogs())
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        NativeLogRecord(
                            timestamp = obj.getString("timestamp"),
                            source = obj.getString("source"),
                            level = obj.getString("level"),
                            message = obj.getString("message")
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }
}

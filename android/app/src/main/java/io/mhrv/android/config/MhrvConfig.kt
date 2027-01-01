package io.mhrv.android.config

enum class OperatingMode(val tomlValue: String, val displayName: String, val description: String) {
    APPS_SCRIPT(
        "apps_script",
        "Apps Script Relay",
        "Routes traffic through rotating Google Apps Script deployments with SNI concealment."
    ),
    DIRECT(
        "direct",
        "Direct SNI Rewrite",
        "SNI-rewrite tunnel only for Google domains (useful to reach script.google.com)."
    ),
    EXIT_NODE(
        "exit_node",
        "Exit Node Bridge",
        "Chains Apps Script relay into your custom Deno/Fly/VPS exit node to bypass bot walls."
    ),
    FULL_TUNNEL(
        "full_tunnel",
        "Full Tunnel (VPS)",
        "Custom VPS full-duplex tunnel for unrestricted YouTube, HD video, and streaming."
    );

    companion object {
        fun fromToml(value: String): OperatingMode =
            entries.firstOrNull { it.tomlValue.equals(value.trim(), ignoreCase = true) } ?: APPS_SCRIPT
    }
}

enum class RotationPolicy(val tomlValue: String, val label: String) {
    ROUND_ROBIN("round_robin", "Round Robin"),
    LEAST_LATENCY("least_latency", "Least Latency"),
    FAILOVER("failover", "Failover");

    companion object {
        fun fromToml(value: String): RotationPolicy =
            entries.firstOrNull { it.tomlValue.equals(value.trim(), ignoreCase = true) } ?: ROUND_ROBIN
    }
}

data class FrontingGroup(
    val name: String,
    val sni: String,
    val frontDomain: String,
    val edgeIps: List<String>,
    val priority: Int = 1
)

data class MhrvConfig(
    val mode: OperatingMode = OperatingMode.APPS_SCRIPT,
    val deploymentIds: List<String> = listOf("AKfycbx_REPLACE_WITH_YOUR_DEPLOYMENT_ID"),
    val rotationPolicy: RotationPolicy = RotationPolicy.ROUND_ROBIN,
    val authKey: String = "change-me-strong-auth-key",
    val exitNodeUrl: String = "https://exit.example.workers.dev/relay",
    val exitNodeAuth: String = "",
    val fullTunnelEndpoint: String = "wss://tunnel.example.com:443/mhrv",
    val fullTunnelKey: String = "",
    val listenHost: String = "127.0.0.1",
    val listenPort: Int = 8085,
    val socks5Port: Int = 8086,
    val exposeExternalProxy: Boolean = false,
    val enableVpnService: Boolean = false,
    val hosts: Map<String, String> = linkedMapOf(
        "google.com" to "www.google.com",
        "youtube.com" to "www.youtube.com",
        "fonts.googleapis.com" to "fonts.googleapis.com"
    ),
    val passthroughHosts: List<String> = listOf(
        ".googlevideo.com",
        "redirector.googlevideo.com"
    ),
    val frontingGroups: List<FrontingGroup> = listOf(
        FrontingGroup(
            name = "google_edge_primary",
            sni = "www.google.com",
            frontDomain = "script.google.com",
            edgeIps = listOf("216.239.38.120", "142.250.185.14"),
            priority = 1
        ),
        FrontingGroup(
            name = "google_edge_fallback",
            sni = "accounts.google.com",
            frontDomain = "script.googleusercontent.com",
            edgeIps = listOf("172.217.16.206"),
            priority = 2
        )
    ),
    val dohEnabled: Boolean = true,
    val dohUrl: String = "https://dns.google/dns-query",
    val dnsCacheMaxEntries: Int = 2048,
    val dnsCacheTtlSecs: Long = 300L
)

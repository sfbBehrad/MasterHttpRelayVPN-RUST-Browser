package io.mhrv.android.config

object TomlSerializer {

    private fun escape(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun formatStringArray(values: List<String>): String =
        values.joinToString(prefix = "[", postfix = "]", separator = ", ") { "\"${escape(it)}\"" }

    fun toToml(config: MhrvConfig): String = buildString {
        appendLine("# MasterHttpRelayVPN-RUST (mhrv-rs) Canonical Configuration")
        appendLine()
        appendLine("[relay]")
        appendLine("mode = \"${config.mode.tomlValue}\"")
        appendLine("deployment_ids = ${formatStringArray(config.deploymentIds)}")
        appendLine("rotation_policy = \"${config.rotationPolicy.tomlValue}\"")
        appendLine("auth_key = \"${escape(config.authKey)}\"")
        appendLine()
        appendLine("[network]")
        appendLine("listen_host = \"${escape(config.listenHost)}\"")
        appendLine("listen_port = ${config.listenPort}")
        appendLine("socks5_port = ${config.socks5Port}")
        appendLine("expose_external_proxy = ${config.exposeExternalProxy}")
        appendLine()
        appendLine("[exit_node]")
        appendLine("url = \"${escape(config.exitNodeUrl)}\"")
        appendLine("auth_token = \"${escape(config.exitNodeAuth)}\"")
        appendLine()
        appendLine("[full_tunnel]")
        appendLine("endpoint = \"${escape(config.fullTunnelEndpoint)}\"")
        appendLine("pre_shared_key = \"${escape(config.fullTunnelKey)}\"")
        appendLine()
        appendLine("[routing]")
        appendLine("passthrough_hosts = ${formatStringArray(config.passthroughHosts)}")
        appendLine()
        appendLine("[hosts]")
        config.hosts.forEach { (domain, sniTarget) ->
            appendLine("\"${escape(domain)}\" = \"${escape(sniTarget)}\"")
        }
        appendLine()
        config.frontingGroups.forEach { group ->
            appendLine("[[fronting_groups]]")
            appendLine("name = \"${escape(group.name)}\"")
            appendLine("sni = \"${escape(group.sni)}\"")
            appendLine("front_domain = \"${escape(group.frontDomain)}\"")
            appendLine("edge_ips = ${formatStringArray(group.edgeIps)}")
            appendLine("priority = ${group.priority}")
            appendLine()
        }
        appendLine("[dns]")
        appendLine("doh_enabled = ${config.dohEnabled}")
        appendLine("doh_url = \"${escape(config.dohUrl)}\"")
        appendLine("cache_max_entries = ${config.dnsCacheMaxEntries}")
        appendLine("cache_ttl_secs = ${config.dnsCacheTtlSecs}")
    }

    fun fromToml(raw: String): Result<MhrvConfig> = runCatching {
        var mode = OperatingMode.APPS_SCRIPT
        var deploymentIds = emptyList<String>()
        var rotationPolicy = RotationPolicy.ROUND_ROBIN
        var authKey = ""
        var listenHost = "127.0.0.1"
        var listenPort = 8085
        var socks5Port = 8086
        var exposeExternalProxy = false
        var exitNodeUrl = ""
        var exitNodeAuth = ""
        var fullTunnelEndpoint = ""
        var fullTunnelKey = ""
        var passthroughHosts = emptyList<String>()
        val hosts = linkedMapOf<String, String>()
        val frontingGroups = mutableListOf<FrontingGroup>()
        var dohEnabled = true
        var dohUrl = "https://dns.google/dns-query"
        var dnsCacheMax = 2048
        var dnsCacheTtl = 300L

        var section = ""
        var currentGroupName = ""
        var currentGroupSni = ""
        var currentGroupFront = ""
        var currentGroupIps = emptyList<String>()
        var currentGroupPriority = 1

        fun flushFrontingGroup() {
            if (currentGroupName.isNotEmpty()) {
                frontingGroups += FrontingGroup(
                    name = currentGroupName,
                    sni = currentGroupSni,
                    frontDomain = currentGroupFront,
                    edgeIps = currentGroupIps,
                    priority = currentGroupPriority
                )
                currentGroupName = ""
                currentGroupSni = ""
                currentGroupFront = ""
                currentGroupIps = emptyList()
                currentGroupPriority = 1
            }
        }

        raw.lineSequence().forEachIndexed { idx, rawLine ->
            val line = rawLine.substringBefore("#").trim()
            if (line.isEmpty()) return@forEachIndexed

            if (line == "[[fronting_groups]]") {
                flushFrontingGroup()
                section = "fronting_groups"
                return@forEachIndexed
            }
            if (line.startsWith("[") && line.endsWith("]")) {
                flushFrontingGroup()
                section = line.removeSurrounding("[", "]").trim()
                return@forEachIndexed
            }

            val eq = line.indexOf('=')
            require(eq > 0) { "TOML syntax error at line ${idx + 1}: expected key = value" }
            val key = line.substring(0, eq).trim().removeSurrounding("\"")
            val value = line.substring(eq + 1).trim()

            when (section) {
                "relay" -> when (key) {
                    "mode" -> mode = OperatingMode.fromToml(unquote(value))
                    "deployment_ids" -> deploymentIds = parseStringArray(value)
                    "rotation_policy" -> rotationPolicy = RotationPolicy.fromToml(unquote(value))
                    "auth_key" -> authKey = unquote(value)
                }
                "network" -> when (key) {
                    "listen_host" -> listenHost = unquote(value)
                    "listen_port" -> listenPort = value.toInt()
                    "socks5_port" -> socks5Port = value.toInt()
                    "expose_external_proxy" -> exposeExternalProxy = value.toBooleanStrict()
                }
                "exit_node" -> when (key) {
                    "url" -> exitNodeUrl = unquote(value)
                    "auth_token" -> exitNodeAuth = unquote(value)
                }
                "full_tunnel" -> when (key) {
                    "endpoint" -> fullTunnelEndpoint = unquote(value)
                    "pre_shared_key" -> fullTunnelKey = unquote(value)
                }
                "routing" -> when (key) {
                    "passthrough_hosts" -> passthroughHosts = parseStringArray(value)
                }
                "hosts" -> hosts[key] = unquote(value)
                "fronting_groups" -> when (key) {
                    "name" -> currentGroupName = unquote(value)
                    "sni" -> currentGroupSni = unquote(value)
                    "front_domain" -> currentGroupFront = unquote(value)
                    "edge_ips" -> currentGroupIps = parseStringArray(value)
                    "priority" -> currentGroupPriority = value.toInt()
                }
                "dns" -> when (key) {
                    "doh_enabled" -> dohEnabled = value.toBooleanStrict()
                    "doh_url" -> dohUrl = unquote(value)
                    "cache_max_entries" -> dnsCacheMax = value.toInt()
                    "cache_ttl_secs" -> dnsCacheTtl = value.toLong()
                }
            }
        }
        flushFrontingGroup()

        MhrvConfig(
            mode = mode,
            deploymentIds = deploymentIds,
            rotationPolicy = rotationPolicy,
            authKey = authKey,
            exitNodeUrl = exitNodeUrl,
            exitNodeAuth = exitNodeAuth,
            fullTunnelEndpoint = fullTunnelEndpoint,
            fullTunnelKey = fullTunnelKey,
            listenHost = listenHost,
            listenPort = listenPort,
            socks5Port = socks5Port,
            exposeExternalProxy = exposeExternalProxy,
            hosts = if (hosts.isEmpty()) MhrvConfig().hosts else hosts,
            passthroughHosts = passthroughHosts,
            frontingGroups = frontingGroups,
            dohEnabled = dohEnabled,
            dohUrl = dohUrl,
            dnsCacheMaxEntries = dnsCacheMax,
            dnsCacheTtlSecs = dnsCacheTtl
        )
    }

    private fun unquote(raw: String): String =
        raw.trim().removeSurrounding("\"").replace("\\\"", "\"").replace("\\\\", "\\")

    private fun parseStringArray(raw: String): List<String> {
        val inner = raw.trim().removeSurrounding("[", "]").trim()
        if (inner.isEmpty()) return emptyList()
        return inner.split(",").map { unquote(it) }.filter { it.isNotEmpty() }
    }
}

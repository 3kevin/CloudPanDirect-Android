package com.cpi.direct

import org.json.JSONObject

data class GatewayEndpoint(val name: String, val host: String)

/** 从 svpn.json / fraud-svpn.json 结构解析出的免流配置（与 iOS ConfigStore 同源字段）。 */
data class FreeConfig(
    val name: String,
    val kind: String,
    val pathHost: String,
    val matchHosts: List<String>,
    val httpGateway: String,
    val httpPort: Int,
    val auth: String,
    val gateways: List<GatewayEndpoint>,
    val dns: String,
    val rawJSON: String
) {
    companion object {
        val GATEWAYS = listOf(
            GatewayEndpoint("云盘官方", "220.181.7.1"),
            GatewayEndpoint("保定联通A", "110.242.70.68"),
            GatewayEndpoint("保定联通B", "110.242.70.69"),
            GatewayEndpoint("南京联通A", "153.3.237.117"),
            GatewayEndpoint("苏州联通A", "157.0.146.158"),
            GatewayEndpoint("北京联通D", "39.156.69.198")
        )

        fun defaultJSON(kind: String): String =
            if (kind == "fraud") FRAUD_DEFAULT_JSON else PAN_DEFAULT_JSON

        const val PAN_DEFAULT_JSON =
            "{\n" +
            "    \"name\": \"联通云盘直连\",\n" +
            "    \"core\": {\n" +
            "        \"dns\": { \"server\": \"119.29.29.29\" },\n" +
            "        \"http\": {\n" +
            "            \"ip\": \"\", \"port\": 443, \"del\": \"Host,X-Online-Host,X-T5-Auth\",\n" +
            "            \"first\": \"[M] http://[H][U] [V]\\r\\nHost: 153.3.236.22\\r\\nX-T5-Auth: 683556433\\r\\n\"\n" +
            "        },\n" +
            "        \"https\": {\n" +
            "            \"ip\": \"220.181.7.1\", \"port\": 443, \"forward\": false, \"del\": \"Host,X-Online-Host\",\n" +
            "            \"first\": \"[M] [H]@hydownload.pan.wo.cn [V]\\r\\n\"\n" +
            "        }\n" +
            "    }\n" +
            "}"

        const val FRAUD_DEFAULT_JSON =
            "{\n" +
            "    \"name\": \"联通反诈直连\",\n" +
            "    \"core\": {\n" +
            "        \"dns\": { \"server\": \"119.29.29.29\" },\n" +
            "        \"http\": {\n" +
            "            \"ip\": \"\", \"port\": 443, \"del\": \"Host,X-Online-Host,X-T5-Auth\",\n" +
            "            \"first\": \"[M] http://[H][U] [V]\\r\\nHost: 153.3.236.22\\r\\nX-T5-Auth: 683556433\\r\\n\"\n" +
            "        },\n" +
            "        \"https\": {\n" +
            "            \"ip\": \"\", \"port\": 443, \"forward\": false, \"del\": \"Host,X-Online-Host\",\n" +
            "            \"first\": \"[M] [H]@dm.wo.com.cn:18080 [V]\\r\\n\"\n" +
            "        }\n" +
            "    }\n" +
            "}"

        /** 解析 svpn.json 结构（org.json 内置解析，字段与 iOS ConfigStore 一致）。 */
        fun fromJSON(kind: String, jsonText: String, gateways: List<GatewayEndpoint> = GATEWAYS): FreeConfig {
            val root = JSONObject(jsonText)
            val core = root.optJSONObject("core") ?: JSONObject()
            val dns = core.optJSONObject("dns") ?: JSONObject()
            val http = core.optJSONObject("http") ?: JSONObject()
            val https = core.optJSONObject("https") ?: JSONObject()
            val first = https.optString("first")
            var pathHost = whitelistHost(first)
            if (pathHost == null) {
                pathHost = if (kind == "fraud") "dm.wo.com.cn:18080" else "hydownload.pan.wo.cn"
            }
            val matchHosts = mutableListOf<String>()
            whitelistHost(first)?.let { addHost(matchHosts, it) }
            domainsIn(http.optString("first")).forEach { addHost(matchHosts, it) }
            domainsIn(first).forEach { addHost(matchHosts, it) }
            var auth = "683556433"
            val authIdx = http.optString("first").indexOf("X-T5-Auth: ")
            if (authIdx >= 0) {
                val tail = http.optString("first").substring(authIdx + 11)
                val cr = tail.indexOf("\r")
                val v = if (cr >= 0) tail.substring(0, cr) else tail
                if (v.isNotEmpty()) auth = v.trim()
            }
            return FreeConfig(
                name = root.optString("name", if (kind == "fraud") "联通反诈直连" else "联通云盘直连"),
                kind = kind,
                pathHost = pathHost,
                matchHosts = matchHosts,
                httpGateway = http.optString("ip").ifEmpty { "153.3.236.22" },
                httpPort = if (http.optInt("port", 443) == 0) 443 else http.optInt("port", 443),
                auth = auth,
                gateways = gateways,
                dns = dns.optString("server", "119.29.29.29").ifEmpty { "119.29.29.29" },
                rawJSON = jsonText
            )
        }

        private fun whitelistHost(template: String): String? {
            val at = template.indexOf('@')
            if (at < 0) return null
            val tail = template.substring(at + 1)
            val host = tail.split(" ", "\r", "\n", "/").firstOrNull() ?: return null
            return if (host.isEmpty()) null else host
        }

        private fun domainsIn(template: String): List<String> {
            val re = Regex("(?:https?://|@)([A-Za-z0-9.\\-]+)")
            return re.findAll(template).map { it.groupValues[1] }.toList()
        }

        private fun addHost(list: MutableList<String>, value: String) {
            if (value.isEmpty()) return
            if (Regex("\\d+\\.\\d+\\.\\d+\\.\\d+").matches(value)) return
            if (list.none { it.equals(value, ignoreCase = true) }) list.add(value.lowercase())
        }
    }
}

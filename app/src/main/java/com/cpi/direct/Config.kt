package com.cpi.direct

import org.json.JSONObject

data class GatewayEndpoint(val name: String, val host: String)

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

        val PAN_JSON = "{\n" +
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

        val FRAUD_JSON = "{\n" +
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

        fun fromJSON(kind: String, jsonText: String): FreeConfig {
            val root = JSONObject(jsonText)
            val core = root.optJSONObject("core") ?: JSONObject()
            val dns = core.optJSONObject("dns") ?: JSONObject()
            val http = core.optJSONObject("http") ?: JSONObject()
            val https = core.optJSONObject("https") ?: JSONObject()
            val first = https.optString("first")
            val suffix = Regex("@([A-Za-z0-9.:\-]+)").find(first)?.groupValues?.get(1)
                ?: if (kind == "fraud") "dm.wo.com.cn:18080" else "hydownload.pan.wo.cn"
            val matchHosts = mutableListOf<String>()
            matchHosts.add(suffix.substringBefore(':'))
            Regex("([A-Za-z0-9\-.]+)\.pan\.wo\.cn").findAll(http.optString("first") + " " + https.optString("first")).forEach { m ->
                val h = m.groupValues[1] + ".pan.wo.cn"
                if (h !in matchHosts) matchHosts.add(h)
            }
            val auth = Regex("X-T5-Auth: ([0-9]+)").find(http.optString("first"))?.groupValues?.get(1) ?: "683556433"
            return FreeConfig(
                name = root.optString("name", if (kind == "fraud") "联通反诈直连" else "联通云盘直连"),
                kind = kind,
                pathHost = suffix,
                matchHosts = matchHosts,
                httpGateway = http.optString("ip").ifEmpty { "153.3.236.22" },
                httpPort = http.optInt("port", 443),
                auth = auth,
                gateways = GATEWAYS,
                dns = dns.optString("server", "119.29.29.29").ifEmpty { "119.29.29.29" },
                rawJSON = jsonText
            )
        }
    }
}

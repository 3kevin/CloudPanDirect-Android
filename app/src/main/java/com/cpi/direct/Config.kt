package com.cpi.direct

import org.json.JSONObject

data class GatewayEndpoint(val name: String, val host: String)

/** v110：网关延迟缓存（host → 毫秒），「测延迟」按钮写入，选路时排前。 */
val gatewayLatency = java.util.concurrent.ConcurrentHashMap<String, Int>()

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
            /** v123：网关池改为「联通云盘自家网段」—— 153.3.x 与免流模板服务器 153.3.236.22 同段，
             *  157.0.x 为江苏联通。原来的 220.181.7.1/110.242.x 是百度机房、39.156.x 是移动机房，
             *  流量走到那里运营商照常计费（免流权益只覆盖云盘自家服务器网段）。 */
            GatewayEndpoint("云盘服务器A", "153.3.236.22"),
            GatewayEndpoint("云盘服务器B", "153.3.237.117"),
            GatewayEndpoint("云盘服务器C", "157.0.146.158")
        )

        /** v110：百度隧道独立网关池（与 iOS ProxyConfig.baiduGateways 对齐）。 */
        val BAIDU_GATEWAYS = listOf(
            GatewayEndpoint("百度域名A", "cloudnproxy.n.shifen.com"),
            GatewayEndpoint("百度域名B", "cloudnproxy.baidu.com")
        )

        /** v110：百度免流的域名族（百度网盘下载走 baidupcs.com）。 */
        val BAIDU_MATCH = listOf(
            "baidu.com", "bcebos.com", "baidubce.com",
            "bdstatic.com", "bdimg.com", "baidupcs.com", "shifen.com"
        )

        fun pan() = FreeConfig(
            name = "联通云盘直连", kind = "pan", pathHost = "hydownload.pan.wo.cn",
            matchHosts = listOf("hydownload.pan.wo.cn", "h5.pan.wo.cn", "pan.wo.cn"),
            httpGateway = "153.3.236.22", httpPort = 443, auth = "683556433",
            gateways = GATEWAYS, dns = "119.29.29.29", rawJSON = ""
        )

        fun fraud(suffix: String = "dm.wo.com.cn") = FreeConfig(
            name = "联通反诈直连", kind = "fraud", pathHost = suffix,
            matchHosts = listOf(suffix.substringBefore(':')),
            httpGateway = "153.3.236.22", httpPort = 443, auth = "683556433",
            gateways = GATEWAYS, dns = "119.29.29.29", rawJSON = ""
        )

        /** v110：百度直连（对齐 iOS ProxyConfig.baiduDirect）。 */
        fun baidu() = FreeConfig(
            name = "联通百度直连", kind = "baidu", pathHost = "cloudnproxy.baidu.com",
            matchHosts = BAIDU_MATCH,
            httpGateway = "153.3.236.22", httpPort = 443, auth = "683556433",
            gateways = BAIDU_GATEWAYS, dns = "119.29.29.29", rawJSON = ""
        )

        fun defaultJSON(kind: String): String =
            if (kind == "fraud") FRAUD_JSON else if (kind == "baidu") BAIDU_JSON else PAN_JSON

        const val PAN_JSON = "{\n    \"name\": \"联通云盘直连\",\n    \"core\": {\n        \"dns\": { \"server\": \"119.29.29.29\" },\n        \"http\": { \"ip\": \"\", \"port\": 443, \"del\": \"Host,X-Online-Host,X-T5-Auth\", \"first\": \"[M] http://[H][U] [V]\\r\\nHost: 153.3.236.22\\r\\nX-T5-Auth: 683556433\\r\\n\" },\n        \"https\": { \"ip\": \"220.181.7.1\", \"port\": 443, \"forward\": false, \"del\": \"Host,X-Online-Host\", \"first\": \"[M] [H]@hydownload.pan.wo.cn [V]\\r\\n\" }\n    }\n}"

        const val FRAUD_JSON = "{\n    \"name\": \"联通反诈直连\",\n    \"core\": {\n        \"dns\": { \"server\": \"119.29.29.29\" },\n        \"http\": { \"ip\": \"\", \"port\": 443, \"del\": \"Host,X-Online-Host,X-T5-Auth\", \"first\": \"[M] http://[H][U] [V]\\r\\nHost: 153.3.236.22\\r\\nX-T5-Auth: 683556433\\r\\n\" },\n        \"https\": { \"ip\": \"\", \"port\": 443, \"forward\": false, \"del\": \"Host,X-Online-Host\", \"first\": \"[M] [H]@dm.wo.com.cn:18080 [V]\\r\\n\" }\n    }\n}"

        const val BAIDU_JSON = "{\n    \"name\": \"联通百度直连\",\n    \"core\": {\n        \"dns\": { \"server\": \"119.29.29.29\" },\n        \"http\": { \"ip\": \"\", \"port\": 443, \"del\": \"Host,X-Online-Host,X-T5-Auth\", \"first\": \"[M] http://[H][U] [V]\\r\\nHost: 153.3.236.22\\r\\nX-T5-Auth: 683556433\\r\\n\" },\n        \"https\": { \"ip\": \"\", \"port\": 443, \"forward\": false, \"del\": \"Host,X-Online-Host\", \"first\": \"[M] [H]@cloudnproxy.baidu.com [V]\\r\\n\" }\n    }\n}"

        fun fromJSON(kind: String, jsonText: String): FreeConfig {
            val root = JSONObject(jsonText)
            val core = root.optJSONObject("core") ?: JSONObject()
            val dns = core.optJSONObject("dns") ?: JSONObject()
            val https = core.optJSONObject("https") ?: JSONObject()
            val first = https.optString("first")
            val fallback = when (kind) {
                "fraud" -> "dm.wo.com.cn"
                "baidu" -> "cloudnproxy.baidu.com"
                else -> "hydownload.pan.wo.cn"
            }
            val suffix = Regex("@([A-Za-z0-9.:\\-]+)").find(first)?.groupValues?.get(1) ?: fallback
            val matchHosts = mutableListOf(suffix.substringBefore(':'))
            // 与 iOS 生效规则一致：云盘隧道补充 h5/pan.wo.cn 家族；百度用整组域名族
            if (kind == "pan") {
                val base = suffix.substringBefore(':')
                if (base == "hydownload.pan.wo.cn") {
                    if ("h5.pan.wo.cn" !in matchHosts) matchHosts.add("h5.pan.wo.cn")
                    if ("pan.wo.cn" !in matchHosts) matchHosts.add("pan.wo.cn")
                }
            } else if (kind == "baidu") {
                matchHosts.clear(); matchHosts.addAll(BAIDU_MATCH)
            }
            val auth = Regex("X-T5-Auth: ([0-9]+)").find(first)?.groupValues?.get(1) ?: "683556433"
            // v114：规则条目统一清洗（小写、去尾点、剔不可见字符）—— 脏规则会让 endsWith 永远失败
            val cleanHosts = matchHosts.map { it.trim().trimEnd('.').lowercase().filter { c -> c.code in 0x21..0x7e } }
            return FreeConfig(
                name = root.optString("name", if (kind == "fraud") "联通反诈直连" else if (kind == "baidu") "联通百度直连" else "联通云盘直连"),
                kind = kind, pathHost = suffix, matchHosts = cleanHosts,
                httpGateway = "153.3.236.22", httpPort = 443, auth = auth,
                gateways = if (kind == "baidu") BAIDU_GATEWAYS else GATEWAYS,
                dns = dns.optString("server", "119.29.29.29").ifEmpty { "119.29.29.29" },
                rawJSON = jsonText
            )
        }
    }
}

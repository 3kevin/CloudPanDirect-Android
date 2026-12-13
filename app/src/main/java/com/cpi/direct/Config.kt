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
    val rawJSON: String,
    /** v124：握手形态（对齐 iOS GatewayHandshake.connectRequest）。
     *  云盘/反诈：delHost=true、无身份头 → `CONNECT h:p@白名单域名`（裸请求行）。
     *  百度：pathHost 空、身份头 = Host:153.3.236.22:443 + X-T5-Auth（DPI 认这两行）。 */
    val delHost: Boolean = true,
    val identityHeaders: List<String>? = null,
    /** v130：免流身份后缀轮换表（对齐 iOS GatewayPolicy.suffixHosts）。
     *  有些网关只认特定后缀，按尝试次数轮换能提高命中率；baidu 用 identityHeaders，此表为空。 */
    val suffixes: List<String> = emptyList()
) {
    companion object {
        /** v124：网关池恢复 iOS cloudPanDirect 原版 6 个（220.181.7.1 等）——
         *  免流判定在 CONNECT 行的 @白名单后缀，与网关 IP 归属无关，网关池照 iOS 原样。 */
        val GATEWAYS = listOf(
            GatewayEndpoint("云盘官方", "220.181.7.1"),
            GatewayEndpoint("保定联通A", "110.242.70.68"),
            GatewayEndpoint("保定联通B", "110.242.70.69"),
            GatewayEndpoint("南京联通A", "153.3.237.117"),
            GatewayEndpoint("苏州联通A", "157.0.146.158"),
            GatewayEndpoint("北京联通D", "39.156.69.198")
        )

        /** v124：百度隧道网关池 = iOS baiduGateways 原样 17 个（百度 CDN 骨干 + 两个域名）。 */
        val BAIDU_GATEWAYS = listOf(
            GatewayEndpoint("南京电信A", "180.101.50.208"),
            GatewayEndpoint("南京电信B", "180.101.50.249"),
            GatewayEndpoint("北京电信A", "220.181.7.1"),
            GatewayEndpoint("北京电信B", "220.181.33.174"),
            GatewayEndpoint("北京电信C", "220.181.111.189"),
            GatewayEndpoint("广州电信A", "14.215.182.75"),
            GatewayEndpoint("保定联通A", "110.242.70.68"),
            GatewayEndpoint("保定联通C", "110.242.70.69"),
            GatewayEndpoint("南京联通A", "153.3.237.117"),
            GatewayEndpoint("苏州联通A", "157.0.146.158"),
            GatewayEndpoint("南京移动A", "36.155.169.188"),
            GatewayEndpoint("广州移动A", "183.240.98.84"),
            GatewayEndpoint("百度域名A", "cloudnproxy.n.shifen.com"),
            GatewayEndpoint("百度域名B", "cloudnproxy.baidu.com"),
            GatewayEndpoint("北京电信D", "39.156.69.198"),
            GatewayEndpoint("北京联通D", "39.156.69.198"),
            GatewayEndpoint("北京移动D", "39.156.69.198")
        )

        /** v124：百度免流身份头（对齐 iOS baiduDirect.identityHeaders）。 */
        val BAIDU_IDENTITY = listOf("Host: 153.3.236.22:443", "X-T5-Auth: 683556433")

        /** v110：百度免流的域名族（百度网盘下载走 baidupcs.com）。 */
        val BAIDU_MATCH = listOf(
            "baidu.com", "bcebos.com", "baidubce.com",
            "bdstatic.com", "bdimg.com", "baidupcs.com", "shifen.com"
        )

        fun pan() = FreeConfig(
            name = "联通云盘直连", kind = "pan", pathHost = "hydownload.pan.wo.cn",
            matchHosts = listOf("hydownload.pan.wo.cn", "h5.pan.wo.cn", "pan.wo.cn"),
            httpGateway = "153.3.236.22", httpPort = 443, auth = "683556433",
            gateways = GATEWAYS, dns = "119.29.29.29", rawJSON = "",
            delHost = true, identityHeaders = null,
            suffixes = listOf("hydownload.pan.wo.cn", "h5.pan.wo.cn", "pan.wo.cn")
        )

        fun fraud(suffix: String = "dm.wo.com.cn") = FreeConfig(
            name = "联通反诈直连", kind = "fraud", pathHost = suffix,
            matchHosts = listOf(suffix.substringBefore(':')),
            httpGateway = "153.3.236.22", httpPort = 443, auth = "683556433",
            gateways = GATEWAYS, dns = "119.29.29.29", rawJSON = "",
            delHost = true, identityHeaders = null,
            suffixes = listOf(suffix)
        )
        fun baidu() = FreeConfig(
            name = "联通百度直连", kind = "baidu", pathHost = "",
            matchHosts = BAIDU_MATCH,
            httpGateway = "153.3.236.22", httpPort = 443, auth = "683556433",
            gateways = BAIDU_GATEWAYS, dns = "119.29.29.29", rawJSON = "",
            delHost = true, identityHeaders = BAIDU_IDENTITY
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
            // v124：握手形态按方案定（对齐 iOS）—— 云盘/反诈用 @后缀裸请求行；百度用身份头、无 @后缀
            val baiduId = BAIDU_IDENTITY
            val useSuffix = kind != "baidu"
            return FreeConfig(
                name = root.optString("name", if (kind == "fraud") "联通反诈直连" else if (kind == "baidu") "联通百度直连" else "联通云盘直连"),
                kind = kind,
                pathHost = if (useSuffix) suffix else "",
                matchHosts = cleanHosts,
                httpGateway = "153.3.236.22", httpPort = 443, auth = auth,
                gateways = if (kind == "baidu") BAIDU_GATEWAYS else GATEWAYS,
                dns = dns.optString("server", "119.29.29.29").ifEmpty { "119.29.29.29" },
                rawJSON = jsonText,
                delHost = true,
                identityHeaders = if (kind == "baidu") baiduId else null,
                suffixes = when (kind) {
                    "pan" -> listOf("hydownload.pan.wo.cn", "h5.pan.wo.cn", "pan.wo.cn")
                    "fraud" -> listOf(suffix)
                    else -> emptyList()
                }
            )
        }
    }
}

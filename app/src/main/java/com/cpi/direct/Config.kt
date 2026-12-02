package com.cpi.direct

/**
 * 免流配置（与 iOS CloudPanDirect 同源）：
 * 双隧道（云盘直连 svpn / 反诈直连 fraud），各带自己的后缀、白名单与网关池。
 */
data class GatewayEndpoint(val name: String, val host: String)

data class FreeConfig(
    val name: String,
    val kind: String,                       // "pan" / "fraud"
    val pathHost: String,                   // CONNECT 伪装后缀（可带 :18080）
    val matchHosts: List<String>,           // 规则点名的域名，命中才改写/走网关
    val httpGateway: String = "153.3.236.22",
    val httpPort: Int = 443,
    val auth: String = "683556433",
    val gateways: List<GatewayEndpoint>,
    val dns: String = "119.29.29.29"
) {
    companion object {
        // 网关池：与 iOS 一致
        val GATEWAYS = listOf(
            GatewayEndpoint("云盘官方", "220.181.7.1"),
            GatewayEndpoint("保定联通A", "110.242.70.68"),
            GatewayEndpoint("保定联通B", "110.242.70.69"),
            GatewayEndpoint("南京联通A", "153.3.237.117"),
            GatewayEndpoint("苏州联通A", "157.0.146.158"),
            GatewayEndpoint("北京联通D", "39.156.69.198")
        )

        fun pan() = FreeConfig(
            name = "联通云盘直连",
            kind = "pan",
            pathHost = "hydownload.pan.wo.cn",
            matchHosts = listOf("hydownload.pan.wo.cn", "h5.pan.wo.cn", "pan.wo.cn"),
            gateways = GATEWAYS
        )

        fun fraud(suffix: String = "dm.wo.com.cn") = FreeConfig(
            name = "联通反诈直连",
            kind = "fraud",
            pathHost = suffix,
            matchHosts = listOf(suffix.substringBefore(':')),
            gateways = GATEWAYS
        )
    }
}

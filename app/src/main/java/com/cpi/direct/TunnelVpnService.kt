package com.cpi.direct

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.net.ProxyInfo
import android.net.VpnService
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import kotlin.concurrent.thread

/**
 * v21 架构（与 iOS 版同模型，彻底移除 hev-socks5-tunnel）：
 *  1) VPN 默认路由（/1+/1）让系统代理生效
 *  2) setHttpProxy → 本机 7078 免流代理（HTTP/HTTPS 全走这里）
 *  3) tun 内只处理 DNS（UDP 53）→ 受保护 socket 转发到 119.29.29.29
 *  4) 其余 tun 流量丢弃（与非代理 App 不兼容，和 iOS 版一致）
 */
class TunnelVpnService : VpnService() {

    private var tun: ParcelFileDescriptor? = null
    @Volatile private var dnsRunning = false
    private var dnsSock: DatagramSocket? = null
    private var hevWatch: Thread? = null
    /** v134：会话代际号 —— 旧会话的看门狗线程不许动新会话的 tun（它会把新 tun 关掉，导致 hev 的 fd 失效退出）。 */
    @Volatile private var sessionGen = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            stopAll()
            return START_NOT_STICKY
        }
        if (action == ACTION_SELFTEST) {
            FreeProxy.selfTest(deep = true)
            return START_NOT_STICKY
        }
        // v109 关键修复：进程被系统回收后 sticky 重启会带 null intent —— 旧代码直接按「pan」重建隧道，
        // 悄悄抢回 VPN 通道；用户之后开别的 VPN 会被顶掉，表现为"这台手机彻底没网"。
        // 现在没有明确指令就不自己活过来，且全程 START_NOT_STICKY，不用时绝不驻留。
        if (intent == null) {
            if (FreeProxy.running) {
                FreeProxy.log("I", "服务被系统重启但没有连接指令，按用户意图停止隧道")
            }
            stopAll()
            stopSelf()
            return START_NOT_STICKY
        }
        val kind = intent.getStringExtra(EXTRA_KIND) ?: "pan"
        val suffix = intent?.getStringExtra(EXTRA_SUFFIX)
        val prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        val lan = prefs.getBoolean("lanShare", false)
        val takeOverAll = prefs.getBoolean("takeOverAll", true)
        val dropQuic = prefs.getBoolean("dropQuic", false)

        val jsonFile = File(filesDir, when (kind) {
            "fraud" -> "fraud-svpn.json"
            "baidu" -> "baidu-svpn.json"
            else -> "svpn.json"
        })
        val jsonText = if (jsonFile.exists()) {
            try { jsonFile.readText() } catch (_: Exception) { FreeConfig.defaultJSON(kind) }
        } else FreeConfig.defaultJSON(kind)
        FreeProxy.config = FreeConfig.fromJSON(kind, jsonText)
        if (kind == "fraud" && suffix != null && suffix != FreeProxy.config.pathHost) {
            FreeProxy.config = FreeConfig.fromJSON(kind, jsonText.replace(FreeProxy.config.pathHost, suffix))
        }
        FreeProxy.takeOverAll = takeOverAll
        FreeProxy.dropQuic = dropQuic
        // v110：方案上下文（直连名单按方案分份）+ 代理范围语义（关=仅规则域名，未命中快速拒绝）
        FreeProxy.appContext = applicationContext
        FreeProxy.activeKind = kind
        FreeProxy.scopeMatchedOnly = !takeOverAll
        // v132：联通云盘段网关优先 —— 运营商 DPI 很可能按「网关 IP 是否在云盘免流 IP 段」
        // 判定计费（153.3.x / 157.0.x = 联通自家段；220.181.x / 110.242.x = 百度机房；
        // 39.156.x = 移动机房）。原厂顺序把百度机房排最前，实测流量在跳，改为自家段优先。
        val uniComCloudIps = setOf("153.3.236.22", "153.3.237.117", "157.0.146.158")
        // v110：把测过延迟的可用网关排到最前
        if (!gatewayLatency.isEmpty()) {
            val sorted = FreeProxy.config.gateways
                .sortedWith(compareBy(
                    { if (it.host in uniComCloudIps) 0 else 1 },
                    { gatewayLatency[it.host]?.takeIf { v -> v > 0 } ?: Int.MAX_VALUE }
                ))
            FreeProxy.config = FreeProxy.config.copy(gateways = sorted)
            FreeProxy.log("I", "网关优先级：联通云盘段优先 → ${sorted.joinToString(" → ") { it.name }}")
        }
        FreeProxy.resetTraffic()
        FreeProxy.clearLog()
        FreeProxy.log("I", "隧道启动：${FreeProxy.config.name} · 后缀 @${FreeProxy.config.pathHost}")

        // protect 注入（出站 socket 绕过 tun）
        FreeProxy.protectSocket = { socket ->
            var ok = try { protect(socket) } catch (_: Exception) { false }
            if (!ok) ok = try { protect(socket) } catch (_: Exception) { false }
            FreeProxy.log("D", "protect socket: $ok")
            ok
        }
        DnsKit.protectDatagram = { dg ->
            var ok = try { protect(dg) } catch (_: Exception) { false }
            if (!ok) ok = try { protect(dg) } catch (_: Exception) { false }
            ok
        }
        FreeProxy.resolveHost = { host -> DnsKit.resolve(host) }

        startTunnel(lan)
        // v109：不用 START_STICKY —— 用户明确停了就是停了，系统回收后也不许自动重建隧道。
        return START_NOT_STICKY
    }

    private fun startTunnel(lan: Boolean) {
        if (tun != null) return
        FreeProxy.start(lan)

        val prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        val fullTunnel = prefs.getBoolean("fullTunnel", false)

        var pfd = buildTunnel(withRoutes = fullTunnel) ?: run {
            FreeProxy.log("E", "establish() 返回 null —— VPN 接口建立失败")
            stopSelf(); return
        }
        tun = pfd
        FreeProxy.log("I", "tun 接口已建立 fd=${pfd.fd} · MTU 1500")

        startForeground()

        if (fullTunnel) {
            val hevOk = HevTunnel.start(this, pfd.fd, 1500)
            if (!hevOk) {
                // v112：整机接管必须有 tun2socks 接住流量。起不来还留着默认路由 = 整机断网，
                // 所以这里直接撤掉路由重建一张「只管系统代理」的 tun，保证手机永远有网。
                FreeProxy.log("E", "hev tun2socks 起不来 —— 自动降级为「不断网」模式（撤掉默认路由）")
                try { pfd.close() } catch (_: Exception) {}
                tun = null
                pfd = buildTunnel(withRoutes = false) ?: run {
                    FreeProxy.log("E", "降级重建 tun 失败，停止隧道")
                    stopSelf(); return
                }
                tun = pfd
                FreeProxy.log("I", "已降级：模式=不断网（tun 无默认路由，仍走系统代理）")
            } else {
                FreeProxy.log("I", "模式：整机接管（tun2socks → SOCKS5 127.0.0.1:${FreeProxy.SOCKS5_PORT}）")
                // v127：hev 存活看门狗 —— 半路死掉也自动降级，绝不留「有路由无人读」的死 tun
                // v134：① 绑定会话代际号，旧会话线程立即退出；② 连续 3 次（6 秒）判死才降级，抗抖动
                sessionGen++
                val myGen = sessionGen
                hevWatch = thread(name = "hev-watch-$myGen") {
                    var miss = 0
                    while (FreeProxy.running && myGen == sessionGen) {
                        try { Thread.sleep(2000) } catch (_: InterruptedException) { return@thread }
                        if (myGen != sessionGen) return@thread          // 会话已换代，本线程作废
                        if (HevTunnel.isRunning()) { miss = 0; continue }
                        miss++
                        FreeProxy.log("E", "hev 存活检查失败（第 $miss/3 次）")
                        if (miss < 3) continue
                        FreeProxy.log("E", "hev 半路退出 —— 整机接管自动降级为「不断网」模式（微信等 App 恢复直连）")
                        HevTunnel.dumpLog(applicationContext)   // v131：退出时把 hev 自己的日志打出来
                        if (myGen == sessionGen) rebuildWithoutRoutes()
                        return@thread
                    }
                }
            }
        } else {
            FreeProxy.log("I", "模式：不断网（只下发系统代理，其余流量照常走物理网络）")
        }

        // 自检（1=DNS 2=直连 3=本地代理 4=逐个网关握手）
        FreeProxy.selfTest(deep = false)
    }

    /** v127：hev 半路退出时的自动降级 —— 拆掉有路由的 tun，重建无路由 tun（不断网）。 */
    private fun rebuildWithoutRoutes() {
        try { tun?.close() } catch (_: Exception) {}
        tun = null
        val pfd = buildTunnel(withRoutes = false)
        if (pfd == null) {
            FreeProxy.log("E", "降级重建 tun 失败 —— 停止隧道")
            stopAll()
            return
        }
        tun = pfd
        FreeProxy.log("I", "已降级：无路由 tun（系统代理照常，微信等 App 恢复直连）")
    }

    /** v112：建 tun。withRoutes=true 才接管全部流量；降级时用 false 保证手机不断网。 */
    private fun buildTunnel(withRoutes: Boolean): ParcelFileDescriptor? {
        val b = Builder()
            .setSession("联通直连 · ${when (FreeProxy.config.kind) {
                "fraud" -> "反诈"; "baidu" -> "百度"; else -> "云盘"
            }}")
            .setMtu(1500)
            .addAddress("198.18.0.1", 32)
        if (withRoutes) {
            b.addRoute("0.0.0.0", 1)
            b.addRoute("128.0.0.0", 1)
            b.addDnsServer("119.29.29.29")
        }
        // v104：用包名排除自身（公开 API）。旧代码反射找 addDisallowedApplication(int)，
        // 该重载不存在 → 静默失败 → 代理出站被吸进 tun 丢弃 → 全部「直连失败」、整机断网。
        try {
            b.addDisallowedApplication(packageName)
            FreeProxy.log("I", "本 App（$packageName）已排除出 VPN 路由（出站走物理网络）")
        } catch (e: Exception) {
            FreeProxy.log("E", "addDisallowedApplication 失败：${e.message}（出站只能依赖 protect()）")
        }
        try {
            b.setHttpProxy(ProxyInfo.buildDirectProxy("127.0.0.1", FreeProxy.HTTP_PORT))
            FreeProxy.log("I", "系统 HTTP 代理已下发 → 127.0.0.1:${FreeProxy.HTTP_PORT}")
        } catch (e: Exception) {
            FreeProxy.log("E", "setHttpProxy 失败：${e.message}")
        }
        return try {
            b.establish()
        } catch (e: Exception) {
            FreeProxy.log("E", "establish() 异常：${e.message}")
            null
        }
    }

    /** tun DNS 转发线程：只处理 UDP dst=53，其余包丢弃。 */
    private fun startDnsRelay(pfd: ParcelFileDescriptor) {
        val sock = DatagramSocket(0)
        dnsSock = sock
        DnsKit.protectDatagram?.invoke(sock)
        sock.soTimeout = 3000
        dnsRunning = true
        thread(name = "dns-relay") {
            val stream = FileInputStream(pfd.fileDescriptor)
            val buf = ByteArray(65535)
            FreeProxy.log("I", "DNS 转发线程已启动（tun → 119.29.29.29）")
            while (dnsRunning) {
                try {
                    val n = stream.read(buf)
                    if (n <= 0) { continue }
                    val resp = DnsKit.forwardQuery(buf, n, sock)
                    if (resp != null) {
                        try {
                            pfd.fileDescriptor.let { fd ->
                                writeAll(fd, resp)
                            }
                        } catch (_: Exception) { }
                    }
                } catch (_: Exception) { }
            }
            sock.close()
            FreeProxy.log("I", "DNS 转发线程退出")
        }
    }

    private fun writeAll(fd: java.io.FileDescriptor, data: ByteArray) {
        var off = 0
        while (off < data.size) {
            off += android.system.Os.write(fd, data, off, data.size - off)
        }
    }

    private fun startForeground() {
        val chId = "cpi"
        val nm = getSystemService(NotificationManager::class.java)
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(chId, "联通直连", NotificationManager.IMPORTANCE_LOW))
        }
        val nb = if (android.os.Build.VERSION.SDK_INT >= 26)
            Notification.Builder(this, chId) else Notification.Builder(this)
        nb.setContentTitle("联通直连").setContentText("免流隧道运行中 · ${FreeProxy.config.name}")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            startForeground(1, nb.build(), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(1, nb.build())
        }
    }

    private fun stopAll() {
        dnsRunning = false
        try { dnsSock?.close() } catch (_: Exception) {}
        hevWatch?.interrupt(); hevWatch = null
        HevTunnel.stop()
        try { tun?.close() } catch (_: Exception) {}
        tun = null
        FreeProxy.stop()
        stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() { stopAll(); super.onDestroy() }
    override fun onRevoke() { stopAll(); super.onRevoke() }

    companion object {
        const val ACTION_STOP = "com.cpi.direct.STOP"
        const val ACTION_SELFTEST = "com.cpi.direct.SELFTEST"
        const val EXTRA_KIND = "kind"
        const val EXTRA_SUFFIX = "suffix"
    }
}

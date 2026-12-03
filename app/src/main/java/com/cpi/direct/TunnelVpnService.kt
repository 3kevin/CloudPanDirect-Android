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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            stopAll()
            return START_NOT_STICKY
        }
        val kind = intent?.getStringExtra(EXTRA_KIND) ?: "pan"
        val suffix = intent?.getStringExtra(EXTRA_SUFFIX)
        val prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        val lan = prefs.getBoolean("lanShare", false)
        val takeOverAll = prefs.getBoolean("takeOverAll", true)
        val dropQuic = prefs.getBoolean("dropQuic", false)

        val jsonFile = File(filesDir, if (kind == "fraud") "fraud-svpn.json" else "svpn.json")
        val jsonText = if (jsonFile.exists()) {
            try { jsonFile.readText() } catch (_: Exception) { FreeConfig.defaultJSON(kind) }
        } else FreeConfig.defaultJSON(kind)
        FreeProxy.config = FreeConfig.fromJSON(kind, jsonText)
        if (kind == "fraud" && suffix != null && suffix != FreeProxy.config.pathHost) {
            FreeProxy.config = FreeConfig.fromJSON(kind, jsonText.replace(FreeProxy.config.pathHost, suffix))
        }
        FreeProxy.takeOverAll = takeOverAll
        FreeProxy.dropQuic = dropQuic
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
        return START_STICKY
    }

    private fun startTunnel(lan: Boolean) {
        if (tun != null) return
        FreeProxy.start(lan)

        val prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        val fullTunnel = prefs.getBoolean("fullTunnel", false)

        val b = Builder()
            .setSession("联通直连 · ${if (FreeProxy.config.kind == "fraud") "反诈" else "云盘"}")
            .setMtu(1500)
            .addAddress("198.18.0.1", 32)
        if (fullTunnel) {
            // 全接管：所有 IPv4 流量进 tun（只处理 DNS，其余丢弃），免流范围最大但非 HTTP App 会断网
            b.addRoute("0.0.0.0", 1)
            b.addRoute("128.0.0.0", 1)
            b.addDnsServer("119.29.29.29")
        }
        // v104 关键修复：用包名排除自身（公开 API，API 21+）。
        // 旧代码用反射找 addDisallowedApplication(int uid) —— 这个重载根本不存在，
        // 一律抛 NoSuchMethodException 后被吞掉；再加上本机 protect() 返回 false，
        // 代理自己的出站连接被吸回 tun 丢弃 → 日志「直连失败」、整机没网。
        try {
            b.addDisallowedApplication(packageName)
            FreeProxy.log("I", "本 App（$packageName）已排除出 VPN 路由（出站走物理网络）")
        } catch (e: Exception) {
            FreeProxy.log("E", "addDisallowedApplication 失败：${e.message}（出站只能依赖 protect()）")
        }
        // 系统级 HTTP 代理（API 29+）：App 的 HTTP/HTTPS 自动走 7078 免流代理
        try {
            b.setHttpProxy(ProxyInfo.buildDirectProxy("127.0.0.1", FreeProxy.HTTP_PORT))
            FreeProxy.log("I", "系统 HTTP 代理已下发 → 127.0.0.1:${FreeProxy.HTTP_PORT}")
        } catch (e: Exception) {
            FreeProxy.log("E", "setHttpProxy 失败：${e.message}")
        }
        val pfd = b.establish() ?: run {
            FreeProxy.log("E", "establish() 返回 null —— VPN 接口建立失败")
            stopSelf(); return
        }
        tun = pfd
        FreeProxy.log("I", "tun 接口已建立 fd=${pfd.fd} · MTU 1500")
        FreeProxy.log("I", if (fullTunnel)
            "模式：全接管（DNS 走 tun；非 HTTP/HTTPS 的流量会被丢弃）"
        else
            "模式：不断网（只下发系统代理，其余流量照常走物理网络）")

        startForeground()
        if (fullTunnel) startDnsRelay(pfd)

        // 自检
        thread {
            try { Thread.sleep(2500) } catch (_: InterruptedException) {}
            try {
                val ip = DnsKit.resolve("www.baidu.com")
                FreeProxy.log("I", "VPN自检：DNS 解析 www.baidu.com → ${ip?.hostAddress ?: "失败"}")
                if (ip != null) {
                    val s = java.net.Socket()
                    FreeProxy.protectSocket?.invoke(s)
                    s.connect(java.net.InetSocketAddress(ip, 443), 5000)
                    FreeProxy.log("I", "VPN自检：直连 baidu:443 OK · 链路就绪")
                    s.close()
                }
                FreeProxy.log("I", "提示：浏览器直接打开任意网页即可免流（系统代理已生效）")
            } catch (e: Exception) {
                FreeProxy.log("E", "VPN自检失败：${e.message}")
            }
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
        const val EXTRA_KIND = "kind"
        const val EXTRA_SUFFIX = "suffix"
    }
}

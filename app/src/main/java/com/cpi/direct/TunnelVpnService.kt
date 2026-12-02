package com.cpi.direct

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import java.io.File
import kotlin.concurrent.thread

class TunnelVpnService : VpnService() {

    private var tun: ParcelFileDescriptor? = null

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

        FreeProxy.protectSocket = { socket ->
            var ok = try { protect(socket) } catch (_: Exception) { false }
            if (!ok) {
                // 个别设备上首次 protect 失败，重试一次
                ok = try { protect(socket) } catch (_: Exception) { false }
            }
            FreeProxy.log("D", "protect socket: $ok")
            ok
        }
        FreeProxy.protectDatagramSocket = { dg ->
            var ok = try { protect(dg) } catch (_: Exception) { false }
            if (!ok) ok = try { protect(dg) } catch (_: Exception) { false }
            FreeProxy.log("D", "protect datagram: $ok")
            ok
        }

        startTunnel(lan)
        return START_STICKY
    }

    private fun startTunnel(lan: Boolean) {
        if (tun != null) return
        FreeProxy.start(lan)

        // 关键修复：0.0.0.0/0 前缀长度 0 在部分设备上无效，用两条 /1 路由覆盖全部 IPv4
        val pfd = Builder()
            .setSession(FreeProxy.config.name)
            .setMtu(8500)
            .addAddress("198.18.0.1", 32)
            .addRoute("0.0.0.0", 1)
            .addRoute("128.0.0.0", 1)
            .addDnsServer("119.29.29.29")
            .establish() ?: run {
            FreeProxy.log("E", "establish() 返回 null —— VPN 接口建立失败")
            stopSelf(); return
        }
        tun = pfd
        FreeProxy.log("I", "tun 接口已建立 fd=${pfd.fd} · 路由 0.0.0.0/1 + 128.0.0.0/1")

        val cfg = File(cacheDir, "hev.yaml")
        cfg.writeText(
            """
            tunnel:
              name: tun0
              mtu: 8500
              ipv4: 198.18.0.1
            socks5:
              address: 127.0.0.1
              port: ${FreeProxy.SOCKS5_PORT}
              udp: 'udp'
            log:
              level: debug
            """.trimIndent()
        )
        try {
            hev.htproxy.TProxyService.TProxyStartService(cfg.absolutePath, pfd.fd)
            FreeProxy.log("I", "hev-socks5-tunnel 已启动")
        } catch (e: Exception) {
            FreeProxy.log("E", "hev-socks5-tunnel 启动失败：${e.message}")
        }
        startForeground()

        // 自检：确认路由生效 + protect 生效
        thread {
            try { Thread.sleep(2500) } catch (_: InterruptedException) {}
            try {
                val s1 = java.net.Socket()
                val p1 = try { protect(s1) } catch (_: Exception) { false }
                s1.connect(java.net.InetSocketAddress("220.181.7.1", 443), 5000)
                FreeProxy.log("I", "VPN自检：protect=$p1 · 直连网关 220.181.7.1:443 OK")
                s1.close()

                // 未 protect 的 socket：应被 tun 捕获并经代理链转发（验证路由生效）
                val s2 = java.net.Socket()
                s2.connect(java.net.InetSocketAddress("220.181.7.1", 443), 8000)
                FreeProxy.log("I", "VPN自检：未 protect 连接也 OK（经隧道链转发）")
                s2.close()
            } catch (e: Exception) {
                FreeProxy.log("E", "VPN自检失败：${e.message}")
            }
        }
    }

    private fun startForeground() {
        val chId = "cpi"
        val nm = getSystemService(NotificationManager::class.java)
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(chId, "联通直连", NotificationManager.IMPORTANCE_LOW))
        }
        val b = if (android.os.Build.VERSION.SDK_INT >= 26)
            Notification.Builder(this, chId) else Notification.Builder(this)
        b.setContentTitle("联通直连").setContentText("免流隧道运行中 · ${FreeProxy.config.name}")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            startForeground(1, b.build(), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(1, b.build())
        }
    }

    private fun stopAll() {
        try { hev.htproxy.TProxyService.TProxyStopService() } catch (_: Exception) {}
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

package com.cpi.direct

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import java.io.File

/**
 * VpnService：tun 接口 → hev-socks5-tunnel → 本机 SOCKS5(7079) → 免流网关。
 * 同时按需开启热点共享：免流 HTTP 代理额外监听 0.0.0.0:7078。
 */
class TunnelVpnService : VpnService() {

    private var tun: ParcelFileDescriptor? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            stopAll()
            return START_NOT_STICKY
        }
        startTunnel()
        return START_STICKY
    }

    private fun startTunnel() {
        if (tun != null) return
        val lan = getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("lanShare", false)

        // 1) 先起代理核心（SOCKS5 + HTTP + 可选 LAN 监听）
        FreeProxy.start(lan)

        // 2) 建 tun 接口
        val pfd = Builder()
            .setSession("CloudPanDirect")
            .setMtu(8500)
            .addAddress("198.18.0.1", 32)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("119.29.29.29")
            .establish() ?: run {
            stopSelf()
            return
        }
        tun = pfd

        // 3) 写 hev-socks5-tunnel 配置并启动（tun → 127.0.0.1:7079 SOCKS5）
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
              level: warn
            """.trimIndent()
        )
        hev.htproxy.TProxyService.TProxyStartService(cfg.absolutePath, pfd.fd)

        startForeground()
    }

    private fun startForeground() {
        val chId = "cpi"
        val nm = getSystemService(NotificationManager::class.java)
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(chId, "联通直连", NotificationManager.IMPORTANCE_LOW))
        }
        val b = if (android.os.Build.VERSION.SDK_INT >= 26)
            Notification.Builder(this, chId) else Notification.Builder(this)
        b.setContentTitle("联通直连").setContentText("免流隧道运行中").setSmallIcon(android.R.drawable.stat_sys_vpn_ic)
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

    override fun onDestroy() {
        stopAll()
        super.onDestroy()
    }

    override fun onRevoke() {
        stopAll()
        super.onRevoke()
    }

    companion object {
        const val ACTION_STOP = "com.cpi.direct.STOP"
    }
}

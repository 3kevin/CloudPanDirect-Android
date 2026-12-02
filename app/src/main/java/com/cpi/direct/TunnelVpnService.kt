package com.cpi.direct

import android.content.Intent
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.net.VpnService
import android.os.ParcelFileDescriptor
import java.io.File
import org.json.JSONObject

/**
 * VpnService：tun → hev-socks5-tunnel → 本机 SOCKS5(7079) → 免流核心。
 * 配置优先级：filesDir 内用户编辑的 json → 内置默认。
 */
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

        // 配置：用户编辑过的 filesDir json 优先，否则内置默认
        val jsonFile = File(filesDir, if (kind == "fraud") "fraud-svpn.json" else "svpn.json")
        val jsonText = if (jsonFile.exists()) {
            try { jsonFile.readText() } catch (_: Exception) { defaultJSON(kind) }
        } else defaultJSON(kind)
        FreeProxy.config = FreeConfig.fromJSON(kind, jsonText)
        if (kind == "fraud" && suffix != null && suffix != FreeProxy.config.pathHost) {
            // UI 传入的后缀覆盖（如切换 A/B 后缀形态）
            FreeProxy.config = FreeConfig.fromJSON(kind, jsonText.replace(FreeProxy.config.pathHost, suffix))
        }
        FreeProxy.takeOverAll = takeOverAll
        FreeProxy.dropQuic = dropQuic
        FreeProxy.resetTraffic()
        FreeProxy.clearLog()
        FreeProxy.log("I", "隧道启动：${FreeProxy.config.name} · 后缀 @${FreeProxy.config.pathHost}")

        startTunnel(lan)
        return START_STICKY
    }

    private fun defaultJSON(kind: String): String =
        if (kind == "fraud") FreeConfig.defaultJSON("fraud") else FreeConfig.defaultJSON("pan")

    private fun startTunnel(lan: Boolean) {
        if (tun != null) return
        FreeProxy.start(lan)

        val pfd = Builder()
            .setSession(FreeProxy.config.name)
            .setMtu(8500)
            .addAddress("198.18.0.1", 32)
            .addRoute("0.0.0.0", 0)
            .addDnsServer(FreeProxy.config.dns)
            .establish() ?: run { stopSelf(); return }
        tun = pfd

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

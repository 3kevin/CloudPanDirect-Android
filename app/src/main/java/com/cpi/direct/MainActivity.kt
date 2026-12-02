package com.cpi.direct

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private lateinit var statusText: TextView
    private lateinit var logText: TextView
    private lateinit var btnPan: Button
    private lateinit var btnFraud: Button

    private var activeKind: String? = null

    private fun prefs() = getSharedPreferences("cfg", MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (14 * resources.displayMetrics.density).toInt()

        val root = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        fun title(t: String) = TextView(this).apply {
            text = t; textSize = 15f; setPadding(0, pad / 2, 0, 6)
        }

        box.addView(TextView(this).apply {
            text = "联通直连（免流）"; textSize = 22f; gravity = Gravity.CENTER
            setPadding(0, 0, 0, pad)
        })

        // 状态
        statusText = TextView(this).apply { text = "隧道未运行"; textSize = 14f }
        box.addView(statusText)

        // 状态区：双隧道
        box.addView(title("状态"))
        btnPan = Button(this).apply { text = "云盘直连（svpn.json）" }
        btnFraud = Button(this).apply { text = "反诈直连（fraud-svpn.json）" }
        box.addView(btnPan)
        box.addView(btnFraud)

        // 规则
        box.addView(title("生效规则（4 条）"))
        box.addView(TextView(this).apply {
            text = "hydownload.pan.wo.cn、h5.pan.wo.cn、pan.wo.cn → 走免流网关\n其余 → 直连（代理范围可切换为全部网页流量）"
            textSize = 12f
        })

        // 配置区
        box.addView(title("配置"))
        box.addView(makeToggle("热点共享（热点设备代理填 手机IP:7078）", "lanShare") { rebuildLan() })
        box.addView(makeToggle("代理范围：全部网页流量（关=仅规则域名）", "takeOverAll") { update() })
        box.addView(makeToggle("隧道内丢弃 QUIC（UDP 443）", "dropQuic") { update() })

        // 本次流量
        box.addView(title("本次流量"))
        val traffic = TextView(this).apply { textSize = 13f }
        box.addView(traffic)

        // 日志
        box.addView(title("代理日志（最近 15 条）"))
        val btnClear = Button(this).apply { text = "清空日志" }
        box.addView(btnClear)
        logText = TextView(this).apply {
            textSize = 11f
            setTextColor(0xFF444444.toInt())
        }
        box.addView(logText)

        val scrollContent = box
        root.addView(scrollContent)
        setContentView(root)

        btnPan.setOnClickListener {
            startTunnelFor("pan", null)
        }
        btnFraud.setOnClickListener {
            startTunnelFor("fraud", null)
        }
        btnClear.setOnClickListener { FreeProxy.clearLog(); update() }

        thread { poll(traffic) }
    }

    private fun makeToggle(text: String, key: String, onChange: (Boolean) -> Unit): View {
        val cb = CheckBox(this).apply {
            this.text = text
            isChecked = prefs().getBoolean(key, key == "takeOverAll")
            setOnCheckedChangeListener { _, checked ->
                prefs().edit().putBoolean(key, checked).apply()
                onChange(checked)
            }
        }
        return cb
    }

    private fun rebuildLan() {
        if (FreeProxy.running) {
            stopTunnel()
            startTunnelFor(activeKind ?: "pan", null)
        }
    }

    private fun startTunnelFor(kind: String, suffix: String?) {
        val intent = VpnService.prepare(this)
        if (intent != null) {
            startActivityForResult(intent, 1)
            pendingKind = kind; pendingSuffix = suffix
            return
        }
        launchTunnel(kind, suffix)
    }

    private var pendingKind: String? = null
    private var pendingSuffix: String? = null

    private fun launchTunnel(kind: String, suffix: String?) {
        activeKind = kind
        val i = Intent(this, TunnelVpnService::class.java)
            .putExtra(TunnelVpnService.EXTRA_KIND, kind)
            .putExtra(TunnelVpnService.EXTRA_SUFFIX, suffix)
        startService(i)
        Toast.makeText(this, "已启动：${if (kind == "pan") "云盘直连" else "反诈直连"}", Toast.LENGTH_SHORT).show()
        update()
    }

    private fun stopTunnel() {
        startService(Intent(this, TunnelVpnService::class.java).setAction(TunnelVpnService.ACTION_STOP))
        activeKind = null
        update()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && resultCode == RESULT_OK) {
            launchTunnel(pendingKind ?: "pan", pendingSuffix)
        }
        pendingKind = null; pendingSuffix = null
    }

    private fun update() {
        val running = FreeProxy.running
        btnPan.isEnabled = !running
        btnFraud.isEnabled = !running
        statusText.text = if (running)
            "● 隧道运行中：${FreeProxy.config.name}\n热点共享：${if (FreeProxy.lanShare) "开（手机IP:7078）" else "关"}"
        else "隧道未运行"
    }

    private fun poll(traffic: TextView) {
        while (true) {
            val gw = FreeProxy.gatewayBytes
            val dir = FreeProxy.directBytes
            val total = gw + dir
            val ratio = if (total > 0) gw * 100 / total else 0
            val logs = FreeProxy.recentLog(15)
            runOnUiThread {
                traffic.text = "免流（走网关）%.2f MB\n计费（没走网关）%.2f KB\n合计 %.2f MB · 免流占比 %d%%"
                    .format(gw / 1048576.0, dir / 1024.0, total / 1048576.0, ratio)
                logText.text = if (logs.isEmpty()) "（暂无日志）" else logs.joinToString("\n")
                update()
            }
            Thread.sleep(1000)
        }
    }
}

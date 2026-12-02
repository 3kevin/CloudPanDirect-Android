package com.cpi.direct

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.VpnService
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private lateinit var page: LinearLayout
    private lateinit var statusLabel: TextView
    private lateinit var panRow: LinearLayout
    private lateinit var fraudRow: LinearLayout
    private lateinit var panSwitch: Switch
    private lateinit var fraudSwitch: Switch
    private lateinit var trafficText: TextView
    private lateinit var logText: TextView
    private lateinit var diagText: TextView

    private var activeKind: String? = null
    private var pendingKind: String? = null
    private var pendingSuffix: String? = null
    private var lastGw = 0L
    private var lastDir = 0L
    private var lastAt = 0L

    private fun prefs() = getSharedPreferences("cfg", MODE_PRIVATE)
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawableResource(android.R.color.transparent)

        val scroll = ScrollView(this)
        page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }
        scroll.addView(page)
        setContentView(scroll)
        scroll.setBackgroundColor(Color.parseColor("#F2F2F7"))

        // 标题
        page.addView(title("联通直连", 20f, Gravity.CENTER, Color.BLACK))

        // 全局代理日志提示（与 iOS 一致的折叠入口占位）
        statusLabel = card("全局代理日志（最近 15 条）")
        addCard(statusLabel)

        // 状态卡
        val statusCard = card("")
        statusCard.addView(sectionLabel("状态"))
        panRow = tunnelRow("云盘直连", "配置 svpn.json · 后缀 hydownload.pan.wo.cn · 云盘官方 + 五个联通网关")
        statusCard.addView(panRow)
        fraudRow = tunnelRow("反诈直连", "配置 fraud-svpn.json · 后缀 dm.wo.com.cn · 五个联通网关")
        statusCard.addView(fraudRow)
        addCard(statusCard)

        // 生效规则卡
        val ruleCard = card("")
        ruleCard.addView(sectionLabel("生效规则（4 条）"))
        ruleCard.addView(body("hydownload.pan.wo.cn、h5.pan.wo.cn、pan.wo.cn → 走免流网关\n其余 → 直连（代理范围可切换为全部网页流量）"))
        addCard(ruleCard)

        // 配置卡
        val cfgCard = card("")
        cfgCard.addView(sectionLabel("配置"))
        cfgCard.addView(makeSwitch("热点共享（局域网设备连代理）",
            "开启后，热点/同一局域网的设备把 HTTP 代理设为「本机IP:7078」即可共享免流（个人热点的本机IP通常是 172.20.10.1）。重新连接隧道后生效。",
            "lanShare", false) { rebuildLan() })
        cfgCard.addView(makeSwitch("代理范围：全部网页流量（关=仅规则域名）",
            "开启：每一台 App 的 HTTP/HTTPS 都先经本地代理，再由代理转给联通网关（全站免流尝试；网关连不上会自动回退直连）。",
            "takeOverAll", true) { applyAndRestart() })
        cfgCard.addView(makeSwitch("隧道内丢弃 QUIC（UDP 443）",
            "丢掉 QUIC 后 App 会退回 TCP、走网关，视频更容易播且照样免流；语音/视频通话这类实时业务可能受影响。",
            "dropQuic", false) { applyAndRestart() })
        addCard(cfgCard)

        // 本次流量卡
        val trafficCard = card("")
        trafficCard.addView(sectionLabel("本次流量"))
        trafficText = TextView(this).apply { textSize = 13f }
        trafficCard.addView(trafficText)
        addCard(trafficCard)

        // 代理日志卡
        val logCard = card("")
        logCard.addView(sectionLabel("代理日志（最近 15 条）"))
        val clear = Button(this).apply { text = "清空日志"; textSize = 12f }
        clear.setOnClickListener { FreeProxy.clearLog(); refreshLog() }
        logCard.addView(clear)
        logText = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#333333"))
            setBackgroundColor(Color.parseColor("#F6F6F6"))
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        logCard.addView(logText)
        addCard(logCard)

        // 诊断卡
        val diagCard = card("")
        diagCard.addView(sectionLabel("诊断"))
        val selfBtn = Button(this).apply { text = "自检：请求是否走了代理"; textSize = 13f }
        selfBtn.setOnClickListener { thread { runSelfTest() } }
        diagCard.addView(selfBtn)
        diagText = TextView(this).apply { textSize = 12f }
        diagCard.addView(diagText)
        addCard(diagCard)

        // 使用说明卡
        val helpCard = card("")
        helpCard.addView(sectionLabel("使用说明"))
        helpCard.addView(body(
            "隧道会接管全部流量并经本地免流代理转发：命中规则的域名走联通网关（免流），没命中的直连。" +
            "UDP 与非 HTTP 的 TCP 不在免流范围内（保持直连，不断网）。热点共享开启后，" +
            "热点设备把 HTTP 代理设为「本机IP:7078」同样走免流。首次使用需在系统弹窗里允许 VPN 配置。"
        ))
        addCard(helpCard)

        thread { poll() }
    }

    // ---- UI 构建工具 ----
    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.card_bg)
        setPadding(dp(14), dp(10), dp(14), dp(10))
    }

    private fun addCard(v: View) {
        page.addView(v)
        page.addView(View(this).apply { setPadding(0, dp(6), 0, 0) })
    }

    private fun sectionLabel(t: String) = TextView(this).apply {
        text = t; textSize = 13f; setTextColor(Color.GRAY); setPadding(0, dp(4), 0, dp(6))
    }

    private fun title(t: String, size: Float, gravity: Int, color: Int) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color); gravity = gravity
        setPadding(0, dp(8), 0, dp(8))
    }

    private fun body(t: String) = TextView(this).apply {
        text = t; textSize = 12f; setTextColor(Color.parseColor("#555555"))
    }

    private fun tunnelRow(name: String, subtitle: String): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val dot = TextView(this).apply {
            text = "●"; textSize = 12f; setTextColor(Color.parseColor("#8E8E93")); setPadding(0, 0, dp(8), 0)
        }
        row.addView(dot)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; weightSum = 1f }
        val nameV = TextView(this).apply { text = name; textSize = 16f; setTextColor(Color.BLACK) }
        val subV = TextView(this).apply { text = subtitle; textSize = 11f; setTextColor(Color.GRAY) }
        col.addView(nameV); col.addView(subV)
        row.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val sw = Switch(this)
        row.addView(sw)
        row.tag = mapOf("dot" to dot, "sw" to sw, "sub" to subV)
        sw.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                if (activeKind != null) { sw.isChecked = false; return@setOnCheckedChangeListener }
                val kind = if (row === panRow) "pan" else "fraud"
                val intent = VpnService.prepare(this@MainActivity)
                if (intent != null) {
                    pendingKind = kind; pendingSuffix = null
                    startActivityForResult(intent, 1)
                    sw.isChecked = false
                } else {
                    launchTunnel(kind, null)
                }
            } else if (activeKind == (if (row === panRow) "pan" else "fraud")) {
                stopTunnel()
            }
        }
        return row
    }

    private fun makeSwitch(text: String, desc: String, key: String, default: Boolean, onChange: (Boolean) -> Unit): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val sw = Switch(this).apply {
            this.text = text; isChecked = prefs().getBoolean(key, default)
            setOnCheckedChangeListener { _, checked ->
                prefs().edit().putBoolean(key, checked).apply()
                onChange(checked)
            }
        }
        val dv = TextView(this).apply { text = desc; textSize = 11f; setTextColor(Color.GRAY) }
        col.addView(sw); col.addView(dv)
        return col
    }

    private fun rebuildLan() {
        if (FreeProxy.running) { stopTunnel(); startTunnelFor(activeKind ?: "pan", null) }
    }

    private fun applyAndRestart() {
        if (FreeProxy.running) { stopTunnel(); startTunnelFor(activeKind ?: "pan", null) }
    }

    // ---- 隧道控制 ----
    private fun launchTunnel(kind: String, suffix: String?) {
        activeKind = kind
        val i = Intent(this, TunnelVpnService::class.java)
            .putExtra(TunnelVpnService.EXTRA_KIND, kind)
            .putExtra(TunnelVpnService.EXTRA_SUFFIX, suffix)
        startService(i)
        Toast.makeText(this, "已启动：${if (kind == "pan") "云盘直连" else "反诈直连"}", Toast.LENGTH_SHORT).show()
    }

    private fun stopTunnel() {
        startService(Intent(this, TunnelVpnService::class.java).setAction(TunnelVpnService.ACTION_STOP))
        activeKind = null
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && resultCode == RESULT_OK) {
            launchTunnel(pendingKind ?: "pan", pendingSuffix)
        } else if (requestCode == 1) {
            Toast.makeText(this, "未授权 VPN 配置", Toast.LENGTH_SHORT).show()
        }
        pendingKind = null; pendingSuffix = null
    }

    // ---- 自检 ----
    private fun runSelfTest() {
        val before = FreeProxy.gatewayBytes
        val beforeDir = FreeProxy.directBytes
        runOnUiThread { diagText.text = "正在通过隧道请求 https://www.baidu.com …" }
        var ok = false
        try {
            val url = java.net.URL("https://www.baidu.com/")
            val conn = url.openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 8000; conn.readTimeout = 8000
            conn.requestMethod = "HEAD"
            ok = (conn.responseCode in 200..399)
        } catch (e: Exception) {
            runOnUiThread { diagText.text = "请求失败：${e.message}" }
            return
        }
        Thread.sleep(600)
        val after = FreeProxy.gatewayBytes
        val afterDir = FreeProxy.directBytes
        val delta = after - before
        val deltaDir = afterDir - beforeDir
        val msg = if (delta > 0)
            "请求成功且已走免流网关：免流流量 +${delta} B（计费 +${deltaDir} B）"
        else if (deltaDir > 0)
            "请求成功但走了直连（计费 +${deltaDir} B）：该目标不在免流规则内，属正常分流。"
        else if (ok)
            "请求成功了，但隧道没看到它：流量绕过了隧道（未接管或目标不在规则内）。"
        else
            "请求失败：网络不可达。"
        runOnUiThread { diagText.text = msg }
    }

    // ---- 轮询刷新 ----
    private fun poll() {
        var lastLog = ""
        while (true) {
            val gw = FreeProxy.gatewayBytes
            val dir = FreeProxy.directBytes
            val now = System.currentTimeMillis()
            val dt = if (lastAt > 0) (now - lastAt) / 1000.0 else 1.0
            val gwRate = if (lastAt > 0) (gw - lastGw) / dt else 0.0
            val dirRate = if (lastAt > 0) (dir - lastDir) / dt else 0.0
            lastGw = gw; lastDir = dir; lastAt = now
            val total = gw + dir
            val ratio = if (total > 0) gw * 100 / total else 0

            val running = FreeProxy.running
            val panDot = panRow.tag as Map<*, *>
            val fraudDot = fraudRow.tag as Map<*, *>

            runOnUiThread {
                // 状态卡
                statusLabel.text = if (running)
                    "● 隧道运行中：${FreeProxy.config.name}　热点共享：${if (FreeProxy.lanShare) "开" else "关"}"
                else "隧道未运行"
                (panDot["dot"] as TextView).setTextColor(
                    if (running && activeKind == "pan") Color.parseColor("#34C759") else Color.parseColor("#8E8E93"))
                (fraudDot["dot"] as TextView).setTextColor(
                    if (running && activeKind == "fraud") Color.parseColor("#34C759") else Color.parseColor("#8E8E93"))
                (panDot["sw"] as Switch).isChecked = running && activeKind == "pan"
                (fraudDot["sw"] as Switch).isChecked = running && activeKind == "fraud"

                // 流量卡
                trafficText.text =
                    "当前免流 ${fmtRate(gwRate)}　当前计费 ${fmtRate(dirRate)}\n\n" +
                    "免流（走网关）　${fmtB(gw)}\n" +
                    "计费（没走网关）　${fmtB(dir)}\n" +
                    "合计 ${fmtB(total)} · 免流占比 ${ratio}%"
                refreshLog()
            }
            Thread.sleep(1000)
        }
    }

    private fun refreshLog() {
        val logs = FreeProxy.recentLog(15)
        val text = if (logs.isEmpty()) "（暂无日志）" else logs.joinToString("\n")
        if (text != lastLog) {
            lastLog = text
            logText.text = text
        }
    }

    private fun fmtB(b: Long): String =
        if (b >= 1048576) "%.1f MB".format(b / 1048576.0)
        else if (b >= 1024) "%.1f KB".format(b / 1024.0)
        else "$b B"

    private fun fmtRate(bps: Double): String =
        if (bps >= 1048576) "%.2f MB/s".format(bps / 1048576.0)
        else if (bps >= 1024) "%.1f KB/s".format(bps / 1024.0)
        else "%.0f B/s".format(bps)
}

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
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.File
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private lateinit var page: LinearLayout
    private lateinit var statusLabel: TextView
    private lateinit var panDot: TextView
    private lateinit var fraudDot: TextView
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
    private var lastLog = ""
    @Volatile private var suppressSwitch = false   // 程序化 setChecked 时抑制监听器（修复开关打不开）

    private fun prefs() = getSharedPreferences("cfg", MODE_PRIVATE)
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun newCard(): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        c.setBackgroundResource(R.drawable.card_bg)
        c.setPadding(dp(14), dp(10), dp(14), dp(10))
        return c
    }

    private fun addCard(c: LinearLayout) {
        page.addView(c)
        val sp = View(this); sp.setPadding(0, dp(6), 0, 0); page.addView(sp)
    }

    private fun sectionLabel(t: String): TextView {
        val v = TextView(this)
        v.text = t; v.textSize = 13f; v.setTextColor(Color.GRAY)
        v.setPadding(0, dp(4), 0, dp(6))
        return v
    }

    private fun bodyText(t: String): TextView {
        val v = TextView(this)
        v.text = t; v.textSize = 12f; v.setTextColor(Color.parseColor("#555555"))
        return v
    }

    private fun setCheckedSafe(sw: Switch, checked: Boolean) {
        suppressSwitch = true
        sw.isChecked = checked
        suppressSwitch = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 首次启动时把内置默认配置落盘，供配置编辑页读写
        for ((kind, def) in listOf("pan" to FreeConfig.defaultJSON("pan"), "fraud" to FreeConfig.defaultJSON("fraud"))) {
            val f = File(filesDir, if (kind == "fraud") "fraud-svpn.json" else "svpn.json")
            if (!f.exists()) f.writeText(def)
        }

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(Color.parseColor("#F2F2F7"))
        page = LinearLayout(this)
        page.orientation = LinearLayout.VERTICAL
        page.setPadding(dp(16), dp(16), dp(16), dp(24))
        scroll.addView(page)
        setContentView(scroll)

        val title = TextView(this)
        title.text = "联通直连"; title.textSize = 20f; title.gravity = Gravity.CENTER
        title.setPadding(0, dp(8), 0, dp(12)); title.setTextColor(Color.BLACK)
        page.addView(title)

        // 状态卡
        val statusCard = newCard()
        statusLabel = TextView(this)
        statusLabel.textSize = 13f; statusLabel.setTextColor(Color.GRAY); statusLabel.text = "隧道未运行"
        statusCard.addView(statusLabel)
        statusCard.addView(sectionLabel("状态"))
        val panRow = LinearLayout(this); panRow.orientation = LinearLayout.HORIZONTAL
        panRow.gravity = Gravity.CENTER_VERTICAL
        panDot = TextView(this); panDot.text = "●"; panDot.textSize = 12f
        panDot.setTextColor(Color.parseColor("#8E8E93")); panDot.setPadding(0, 0, dp(8), 0)
        panRow.addView(panDot)
        val panCol = LinearLayout(this); panCol.orientation = LinearLayout.VERTICAL
        val panName = TextView(this); panName.text = "云盘直连"; panName.textSize = 16f; panName.setTextColor(Color.BLACK)
        val panSub = TextView(this)
        panSub.text = "配置 svpn.json · 后缀 hydownload.pan.wo.cn · 云盘官方 + 五个联通网关"
        panSub.textSize = 11f; panSub.setTextColor(Color.GRAY)
        panCol.addView(panName); panCol.addView(panSub)
        panRow.addView(panCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        panSwitch = Switch(this)
        panRow.addView(panSwitch)
        statusCard.addView(panRow)
        val fraudRow = LinearLayout(this); fraudRow.orientation = LinearLayout.HORIZONTAL
        fraudRow.gravity = Gravity.CENTER_VERTICAL
        fraudDot = TextView(this); fraudDot.text = "●"; fraudDot.textSize = 12f
        fraudDot.setTextColor(Color.parseColor("#8E8E93")); fraudDot.setPadding(0, 0, dp(8), 0)
        fraudRow.addView(fraudDot)
        val fraudCol = LinearLayout(this); fraudCol.orientation = LinearLayout.VERTICAL
        val fraudName = TextView(this); fraudName.text = "反诈直连"; fraudName.textSize = 16f; fraudName.setTextColor(Color.BLACK)
        val fraudSub = TextView(this)
        fraudSub.text = "配置 fraud-svpn.json · 后缀 dm.wo.com.cn · 五个联通网关"
        fraudSub.textSize = 11f; fraudSub.setTextColor(Color.GRAY)
        fraudCol.addView(fraudName); fraudCol.addView(fraudSub)
        fraudRow.addView(fraudCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        fraudSwitch = Switch(this)
        fraudRow.addView(fraudSwitch)
        statusCard.addView(fraudRow)
        addCard(statusCard)

        // 开关监听（带抑制守卫）
        panSwitch.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitch) return@setOnCheckedChangeListener
            if (checked) {
                fraudSwitch.isChecked = false
                startTunnelFor("pan", null)
            } else if (activeKind == "pan") stopTunnel()
        }
        fraudSwitch.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitch) return@setOnCheckedChangeListener
            if (checked) {
                panSwitch.isChecked = false
                startTunnelFor("fraud", null)
            } else if (activeKind == "fraud") stopTunnel()
        }

        // 生效规则卡
        val ruleCard = newCard()
        ruleCard.addView(sectionLabel("生效规则（4 条）"))
        ruleCard.addView(bodyText("hydownload.pan.wo.cn、h5.pan.wo.cn、pan.wo.cn → 走免流网关\n其余 → 直连（代理范围可切换为全部网页流量）"))
        addCard(ruleCard)

        // 配置卡
        val cfgCard = newCard()
        cfgCard.addView(sectionLabel("配置"))
        cfgCard.addView(makeSwitch(
            "热点共享（局域网设备连代理）",
            "开启后，热点/同一局域网的设备把 HTTP 代理设为「本机IP:7078」即可共享免流（个人热点的本机IP通常是 172.20.10.1）。重新连接隧道后生效。",
            "lanShare", false) { applyAndRestart() })
        cfgCard.addView(makeSwitch(
            "代理范围：全部网页流量（关=仅规则域名）",
            "开启：每一台 App 的 HTTP/HTTPS 都先经本地代理，再由代理转给联通网关（全站免流尝试；网关连不上会自动回退直连）。",
            "takeOverAll", true) { applyAndRestart() })
        cfgCard.addView(makeSwitch(
            "隧道内丢弃 QUIC（UDP 443）",
            "丢掉 QUIC 后 App 会退回 TCP、走网关，视频更容易播且照样免流；语音/视频通话这类实时业务可能受影响。",
            "dropQuic", false) { applyAndRestart() })
        val editPan = Button(this); editPan.text = "编辑云盘配置（svpn.json）"; editPan.textSize = 13f
        editPan.setOnClickListener { startActivity(ConfigEditorActivity.intent(this, "pan")) }
        cfgCard.addView(editPan)
        val editFraud = Button(this); editFraud.text = "编辑反诈配置（fraud-svpn.json）"; editFraud.textSize = 13f
        editFraud.setOnClickListener { startActivity(ConfigEditorActivity.intent(this, "fraud")) }
        cfgCard.addView(editFraud)
        addCard(cfgCard)

        // 本次流量卡
        val trafficCard = newCard()
        trafficCard.addView(sectionLabel("本次流量"))
        trafficText = TextView(this); trafficText.textSize = 13f
        trafficCard.addView(trafficText)
        addCard(trafficCard)

        // 日志卡
        val logCard = newCard()
        logCard.addView(sectionLabel("代理日志（最近 15 条）"))
        val clear = Button(this); clear.text = "清空日志"; clear.textSize = 12f
        clear.setOnClickListener { FreeProxy.clearLog(); refreshLog() }
        logCard.addView(clear)
        logText = TextView(this)
        logText.textSize = 11f; logText.setTextColor(Color.parseColor("#333333"))
        logText.setBackgroundColor(Color.parseColor("#F6F6F6"))
        logText.setPadding(dp(8), dp(8), dp(8), dp(8))
        logCard.addView(logText)
        addCard(logCard)

        // 诊断卡
        val diagCard = newCard()
        diagCard.addView(sectionLabel("诊断"))
        val selfBtn = Button(this); selfBtn.text = "自检：请求是否走了代理"; selfBtn.textSize = 13f
        selfBtn.setOnClickListener { thread { runSelfTest() } }
        diagCard.addView(selfBtn)
        diagText = TextView(this); diagText.textSize = 12f
        diagCard.addView(diagText)
        addCard(diagCard)

        // 使用说明卡
        val helpCard = newCard()
        helpCard.addView(sectionLabel("使用说明"))
        helpCard.addView(bodyText(
            "隧道会接管全部流量并经本地免流代理转发：命中规则的域名走联通网关（免流），没命中的直连。" +
            "UDP 与非 HTTP 的 TCP 不在免流范围内（保持直连，不断网）。热点共享开启后，" +
            "热点设备把 HTTP 代理设为「本机IP:7078」同样走免流。首次使用需在系统弹窗里允许 VPN 配置。"))
        addCard(helpCard)

        thread { poll() }
    }

    private fun makeSwitch(text: String, desc: String, key: String, default: Boolean, onChange: (Boolean) -> Unit): View {
        val col = LinearLayout(this); col.orientation = LinearLayout.VERTICAL
        val sw = Switch(this)
        sw.text = text
        sw.isChecked = prefs().getBoolean(key, default)
        sw.setOnCheckedChangeListener { _, checked ->
            prefs().edit().putBoolean(key, checked).apply()
            onChange(checked)
        }
        val dv = TextView(this)
        dv.text = desc; dv.textSize = 11f; dv.setTextColor(Color.GRAY)
        col.addView(sw); col.addView(dv)
        return col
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

    private fun startTunnelFor(kind: String, suffix: String?) {
        val intent = VpnService.prepare(this)
        if (intent != null) {
            pendingKind = kind; pendingSuffix = suffix
            startActivityForResult(intent, 1)
        } else {
            launchTunnel(kind, suffix)
        }
    }

    private fun applyAndRestart() {
        if (FreeProxy.running) { stopTunnel(); startTunnelFor(activeKind ?: "pan", null) }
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
            ok = conn.responseCode in 200..399
        } catch (e: Exception) {
            runOnUiThread { diagText.text = "请求失败：${e.message}" }
            return
        }
        try { Thread.sleep(600) } catch (_: InterruptedException) {}
        val delta = FreeProxy.gatewayBytes - before
        val deltaDir = FreeProxy.directBytes - beforeDir
        val msg = when {
            delta > 0 -> "请求成功且已走免流网关：免流流量 +$delta B（计费 +$deltaDir B）"
            deltaDir > 0 -> "请求成功但走了直连（计费 +$deltaDir B）：该目标不在免流规则内，属正常分流。"
            ok -> "请求成功了，但隧道没看到它：流量绕过了隧道（未接管或目标不在规则内）。"
            else -> "请求失败：网络不可达。"
        }
        runOnUiThread { diagText.text = msg }
    }

    // ---- 轮询刷新 ----
    private fun poll() {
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
            val active = activeKind

            runOnUiThread {
                statusLabel.text = if (running)
                    "● 隧道运行中：${FreeProxy.config.name}　热点共享：${if (FreeProxy.lanShare) "开" else "关"}"
                else "隧道未运行"
                setCheckedSafe(panSwitch, running && active == "pan")
                setCheckedSafe(fraudSwitch, running && active == "fraud")
                panDot.setTextColor(
                    if (running && active == "pan") Color.parseColor("#34C759") else Color.parseColor("#8E8E93"))
                fraudDot.setTextColor(
                    if (running && active == "fraud") Color.parseColor("#34C759") else Color.parseColor("#8E8E93"))
                trafficText.text =
                    "当前免流 ${fmtRate(gwRate)}　当前计费 ${fmtRate(dirRate)}\n\n" +
                    "免流（走网关）　${fmtB(gw)}\n" +
                    "计费（没走网关）　${fmtB(dir)}\n" +
                    "合计 ${fmtB(total)} · 免流占比 $ratio%"
                refreshLog()
            }
            try { Thread.sleep(1000) } catch (_: InterruptedException) { return }
        }
    }

    private fun refreshLog() {
        val logs = FreeProxy.recentLog(15)
        val text = if (logs.isEmpty()) "（暂无日志）" else logs.joinToString("\n")
        if (text != lastLog) { lastLog = text; logText.text = text }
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

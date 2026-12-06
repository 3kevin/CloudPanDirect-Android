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
    private lateinit var segPan: TextView
    private lateinit var segFraud: TextView
    private lateinit var segBaidu: TextView
    private lateinit var schemeDesc: TextView
    private lateinit var barStatus: TextView
    private lateinit var actionBtn: Button
    private lateinit var trafficText: TextView
    private lateinit var logText: TextView
    private lateinit var diagText: TextView
    private lateinit var gwText: TextView
    private lateinit var allowText: TextView
    private lateinit var ruleTitle: TextView
    private lateinit var ruleBody: TextView
    private lateinit var diagStatus: TextView
    private lateinit var statText: TextView
    private lateinit var lanAddrText: TextView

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

    /** v125：iOS 式入口行（图标 + 标题/副标题 + chevron），点击展开/收起紧跟其后的内容卡。 */
    private fun attachCard(icon: String, title: String, sub: String,
                           card: LinearLayout, open: Boolean = false) {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(dp(12), dp(10), dp(12), dp(10))
        val bg = android.graphics.drawable.GradientDrawable()
        bg.setColor(Color.parseColor("#171B22"))
        bg.cornerRadius = dp(14).toFloat()
        bg.setStroke(dp(1), Color.parseColor("#2A2F3A"))
        row.background = bg

        val iv = TextView(this)
        iv.text = icon; iv.textSize = 16f; iv.gravity = Gravity.CENTER
        iv.setTextColor(Color.WHITE)
        val ibg = android.graphics.drawable.GradientDrawable()
        ibg.setColor(Color.parseColor("#233036"))
        ibg.cornerRadius = dp(10).toFloat()
        iv.background = ibg
        iv.layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).also { it.rightMargin = dp(10) }
        row.addView(iv)

        val col = LinearLayout(this); col.orientation = LinearLayout.VERTICAL
        val tv = TextView(this); tv.text = title; tv.textSize = 15f; tv.setTextColor(Color.WHITE)
        val sv = TextView(this); sv.text = sub; sv.textSize = 11f
        sv.setTextColor(Color.parseColor("#8E8E93"))
        col.addView(tv); col.addView(sv)
        row.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val chev = TextView(this); chev.text = "⌄"; chev.textSize = 14f
        chev.setTextColor(Color.parseColor("#8E8E93")); chev.setPadding(dp(8), 0, 0, 0)
        row.addView(chev)

        row.setOnClickListener {
            val visible = card.visibility == View.VISIBLE
            card.visibility = if (visible) View.GONE else View.VISIBLE
            chev.text = if (visible) "›" else "⌄"
        }
        card.visibility = if (open) View.VISIBLE else View.GONE

        page.addView(row)
        val sp1 = View(this); sp1.setPadding(0, dp(5), 0, 0); page.addView(sp1)
        // 内容卡通过左边距挂在入口下面（不动卡片自身 padding，避免破坏内部布局）
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.leftMargin = dp(12)
        card.visibility = if (open) View.VISIBLE else View.GONE
        page.addView(card, lp)
        val sp2 = View(this); sp2.setPadding(0, dp(6), 0, 0); page.addView(sp2)
    }

    private fun sectionLabel(t: String): TextView {
        val v = TextView(this)
        v.text = t; v.textSize = 12f
        v.setTextColor(Color.parseColor("#34C759"))
        v.setTypeface(null, android.graphics.Typeface.BOLD)
        v.setPadding(0, dp(4), 0, dp(6))
        return v
    }

    private fun bodyText(t: String): TextView {
        val v = TextView(this)
        v.text = t; v.textSize = 12f; v.setTextColor(Color.parseColor("#C7C7CC"))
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
        for ((kind, def) in listOf(
            "pan" to FreeConfig.defaultJSON("pan"),
            "fraud" to FreeConfig.defaultJSON("fraud"),
            "baidu" to FreeConfig.defaultJSON("baidu")
        )) {
            val f = File(filesDir, when (kind) {
                "fraud" -> "fraud-svpn.json"; "baidu" -> "baidu-svpn.json"; else -> "svpn.json"
            })
            if (!f.exists()) f.writeText(def)
        }

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(Color.parseColor("#0E1116"))
        page = LinearLayout(this)
        page.orientation = LinearLayout.VERTICAL
        page.setPadding(dp(16), dp(16), dp(16), dp(24))
        scroll.addView(page)
        // v113：iOS 式结构 —— 内容区 + 底部常驻操作条（宽度必须 MATCH_PARENT，竖向 weight 只拉高度）
        val root = LinearLayout(this); root.orientation = LinearLayout.VERTICAL
        root.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(buildBottomBar())
        setContentView(root)

        val title = TextView(this)
        title.text = "联通直连"; title.textSize = 20f; title.gravity = Gravity.CENTER
        title.setPadding(0, dp(8), 0, dp(2)); title.setTextColor(Color.WHITE)
        page.addView(title)

        val ver = TextView(this)
        ver.text = "引擎 v102 · 三方案（云盘/反诈/百度）· 网关测速 · 直连名单"
        ver.textSize = 10f
        ver.gravity = Gravity.CENTER
        ver.setTextColor(Color.parseColor("#8E8E93"))
        ver.setPadding(0, 0, 0, dp(12))
        page.addView(ver)

        // 状态卡
        val statusCard = newCard()
        statusLabel = TextView(this)
        statusLabel.textSize = 13f; statusLabel.setTextColor(Color.parseColor("#8E8E93")); statusLabel.text = "隧道未运行"
        statusCard.addView(statusLabel)
        statusCard.addView(sectionLabel("方案（点选即连）"))
        val segRow = LinearLayout(this); segRow.orientation = LinearLayout.HORIZONTAL
        segPan = segItem("云盘"); segFraud = segItem("反诈"); segBaidu = segItem("百度")
        segRow.addView(segPan, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        segRow.addView(segFraud, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        segRow.addView(segBaidu, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        statusCard.addView(segRow)
        schemeDesc = TextView(this); schemeDesc.textSize = 11f
        schemeDesc.setTextColor(Color.parseColor("#8E8E93")); schemeDesc.setPadding(0, dp(6), 0, 0)
        statusCard.addView(schemeDesc)
        addCard(statusCard)
        styleSegments("pan"); updateSchemeDesc("pan")

        segPan.setOnClickListener { selectScheme("pan") }
        segFraud.setOnClickListener { selectScheme("fraud") }
        segBaidu.setOnClickListener { selectScheme("baidu") }

        // v113：分段选择 = 直接连对应隧道
        segPan.setOnClickListener { selectScheme("pan") }
        segFraud.setOnClickListener { selectScheme("fraud") }
        segBaidu.setOnClickListener { selectScheme("baidu") }

        // 生效规则卡（v111：标题与内容按当前方案动态刷新）
        val ruleCard = newCard()
        ruleTitle = sectionLabel("生效规则")
        ruleBody = bodyText("")
        ruleCard.addView(ruleTitle)
        ruleCard.addView(ruleBody)
        attachCard("📋", "生效规则", "随方案变化 · 命中走网关，未命中借道", ruleCard)

        // 网关卡（v110）：当前方案的网关池 + 逐个 TCP 握手测延迟
        val gwCard = newCard()
        gwCard.addView(sectionLabel("网关（当前方案）"))
        gwText = TextView(this); gwText.textSize = 12f; gwText.setTextColor(Color.parseColor("#C7C7CC"))
        gwCard.addView(gwText)
        val measureBtn = Button(this); measureBtn.text = "测延迟"; measureBtn.textSize = 13f
        measureBtn.setOnClickListener {
            FreeProxy.measureAllGateways()
            Toast.makeText(this, "正在逐个测网关，6 秒后看结果", Toast.LENGTH_SHORT).show()
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ refreshLog() }, 6500)
        }
        gwCard.addView(measureBtn)
        attachCard("🌐", "网关", "6 个网关 · 测延迟选路", gwCard)

        // 直连名单卡（v110）：按方案独立，网关 403 自动收录
        val allowCard = newCard()
        allowCard.addView(sectionLabel("域名直连名单"))
        allowText = TextView(this); allowText.textSize = 12f; allowText.setTextColor(Color.parseColor("#C7C7CC"))
        allowCard.addView(allowText)
        val allowInput = EditText(this)
        allowInput.hint = "例如 bcebos.com（子域名自动包含）"; allowInput.textSize = 13f
        allowCard.addView(allowInput)
        val allowAdd = Button(this); allowAdd.text = "加入名单"; allowAdd.textSize = 13f
        allowAdd.setOnClickListener {
            val d = allowInput.text.toString().trim()
            if (d.isNotEmpty()) {
                FreeProxy.allowlistAdd(d)
                allowInput.setText("")
                refreshLog()
            }
        }
        allowCard.addView(allowAdd)
        val allowClear = Button(this); allowClear.text = "清空名单"; allowClear.textSize = 13f
        allowClear.setOnClickListener {
            FreeProxy.allowlist().toList().forEach { FreeProxy.allowlistRemove(it) }
            refreshLog()
        }
        allowCard.addView(allowClear)
        attachCard("🚫", "域名直连名单", "按方案独立 · 403 自动收录", allowCard)

        // 配置卡
        val cfgCard = newCard()
        cfgCard.addView(sectionLabel("配置"))
        cfgCard.addView(makeSwitch(
            "热点共享（局域网设备连代理）",
            "开启后，热点/同一局域网的设备把 HTTP 代理设为「本机IP:7078」即可共享免流 —— 本机 IP 不再写死 172.20.10.1，实际地址在下方「局域网地址」实时显示（各 ROM 热点网段不同）。重新连接隧道后生效。",
            "lanShare", false) { applyAndRestart() })
        // v129：热点网段自动探测 —— 客户端代理地址不再写死
        lanAddrText = TextView(this); lanAddrText.textSize = 12f
        lanAddrText.setTextColor(Color.parseColor("#34C759"))
        lanAddrText.setPadding(0, dp(4), 0, 0)
        cfgCard.addView(lanAddrText)
        cfgCard.addView(makeSwitch(
            "整机接管（关=不断网模式，推荐先关）",
            "开：所有 IPv4 流量进隧道，只处理 DNS，其余丢弃 —— 免流靠系统代理，非 HTTP 的 App（微信、游戏、语音）会断网。\n" +
            "关：VPN 只用来下发系统代理，其它流量照常走物理网络 —— 手机始终有网，代价是只有走系统代理的 App 能免流。",
            "fullTunnel", false) { applyAndRestart() })
        cfgCard.addView(makeSwitch(
            "代理范围：全部网页流量（关=仅规则域名）",
            "遵循 iOS RuleEngine：命中规则的域名走联通网关免流，未命中的 passthrough 直连（保持系统代理接收全部 HTTP/HTTPS，由代理按规则分流；网关连不上会自动回退直连）。",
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
        val editBaidu = Button(this); editBaidu.text = "编辑百度配置（baidu-svpn.json）"; editBaidu.textSize = 13f
        editBaidu.setOnClickListener { startActivity(ConfigEditorActivity.intent(this, "baidu")) }
        cfgCard.addView(editBaidu)
        attachCard("⚙️", "配置", "热点共享 · 整机接管 · 代理范围", cfgCard)

        // 本次流量卡
        val trafficCard = newCard()
        trafficCard.addView(sectionLabel("本次流量"))
        trafficText = TextView(this); trafficText.textSize = 13f
        trafficCard.addView(trafficText)
        attachCard("📊", "本次流量", "免流 / 计费 实时统计", trafficCard, open = true)

        // 免流域名统计卡（v121）：哪些域名网关真的收，一目了然
        val statCard = newCard()
        statCard.addView(sectionLabel("免流域名统计（按域名 · 本次连接）"))
        statText = TextView(this); statText.textSize = 11f
        statText.setTextColor(Color.parseColor("#C7C7CC"))
        statCard.addView(statText)
        attachCard("📈", "免流域名统计", "按域名 · 哪些网关真的收", statCard)

        // 日志卡
        val logCard = newCard()
        logCard.addView(sectionLabel("代理日志（最近 15 条）"))
        val clear = Button(this); clear.text = "清空日志"; clear.setTextColor(Color.parseColor("#34C759")); clear.textSize = 12f
        clear.setOnClickListener { FreeProxy.clearLog(); refreshLog() }
        logCard.addView(clear)
        val selfTest = Button(this); selfTest.text = "自检（DNS/直连/代理/网关）"; selfTest.setTextColor(Color.parseColor("#34C759")); selfTest.textSize = 12f
        selfTest.setOnClickListener {
            startService(Intent(this, TunnelVpnService::class.java).setAction(TunnelVpnService.ACTION_SELFTEST))
            android.widget.Toast.makeText(this, "自检已触发，3 秒后看日志", android.widget.Toast.LENGTH_SHORT).show()
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ refreshLog() }, 3500)
        }
        logCard.addView(selfTest)
        val exportBtn = Button(this); exportBtn.text = "导出日志到文件"; exportBtn.setTextColor(Color.parseColor("#34C759")); exportBtn.textSize = 12f
        exportBtn.setOnClickListener {
            try {
                val dir = getExternalFilesDir(null) ?: filesDir
                val f = File(dir, "联通直连-日志.txt")
                f.writeText(FreeProxy.fullLog().joinToString("\n"))
                Toast.makeText(this, "已导出：${f.absolutePath}", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(this, "导出失败：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        logCard.addView(exportBtn)
        logText = TextView(this)
        logText.textSize = 11f; logText.setTextColor(Color.parseColor("#D1D1D6"))
        logText.setBackgroundColor(Color.parseColor("#10141A"))
        logText.setPadding(dp(8), dp(8), dp(8), dp(8))
        logCard.addView(logText)
        attachCard("🧾", "代理日志", "最近 15 条 · 自检 · 导出", logCard)

        // 诊断卡
        val diagCard = newCard()
        diagCard.addView(sectionLabel("运行诊断"))
        diagStatus = TextView(this); diagStatus.textSize = 12f
        diagStatus.setTextColor(Color.parseColor("#C7C7CC"))
        diagCard.addView(diagStatus)
        val selfBtn = Button(this); selfBtn.text = "自检：请求是否走了代理"; selfBtn.textSize = 13f
        selfBtn.setOnClickListener { thread { runSelfTest() } }
        diagCard.addView(selfBtn)
        diagText = TextView(this); diagText.textSize = 12f
        diagCard.addView(diagText)
        attachCard("🩺", "运行诊断", "方案 · 模式 · 计数 · 版本", diagCard)

        // 使用说明卡
        val helpCard = newCard()
        helpCard.addView(sectionLabel("使用说明"))
        helpCard.addView(bodyText(
            "隧道会接管全部流量并经本地免流代理转发：命中规则的域名走联通网关（免流），没命中的直连。" +
            "UDP 与非 HTTP 的 TCP 不在免流范围内（保持直连，不断网）。热点共享开启后，" +
            "热点设备把 HTTP 代理设为「本机IP:7078」同样走免流。首次使用需在系统弹窗里允许 VPN 配置。"))
        attachCard("ℹ️", "使用说明", "免流原理与限制", helpCard)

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
        dv.text = desc; dv.textSize = 11f; dv.setTextColor(Color.parseColor("#8E8E93"))
        col.addView(sw); col.addView(dv)
        return col
    }

    // ---- v113：iOS 式分段选择与底部操作条 ----
    private fun segItem(t: String): TextView {
        val v = TextView(this)
        v.text = t; v.textSize = 15f; v.gravity = Gravity.CENTER
        v.setPadding(0, dp(10), 0, dp(10))
        return v
    }

    private fun styleSegments(active: String?) {
        val on = Color.parseColor("#34C759"); val off = Color.parseColor("#1C2129")
        fun style(v: TextView, sel: Boolean) {
            v.setBackgroundColor(if (sel) on else off)
            v.setTextColor(if (sel) Color.BLACK else Color.WHITE)
        }
        style(segPan, active == "pan"); style(segFraud, active == "fraud"); style(segBaidu, active == "baidu")
    }

    private fun updateSchemeDesc(kind: String) {
        schemeDesc.text = when (kind) {
            "fraud" -> "配置 fraud-svpn.json · 后缀 dm.wo.com.cn · 五个联通网关"
            "baidu" -> "配置 baidu-svpn.json · 后缀 cloudnproxy.baidu.com · 百度域名A/B"
            else -> "配置 svpn.json · 后缀 hydownload.pan.wo.cn · 云盘官方 + 五个联通网关"
        }
    }

    private fun selectScheme(kind: String) {
        styleSegments(kind); updateSchemeDesc(kind)
        startTunnelFor(kind, null)
    }

    private fun buildBottomBar(): View {
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setPadding(dp(16), dp(10), dp(16), dp(10))
        bar.setBackgroundColor(Color.parseColor("#171B22"))
        barStatus = TextView(this)
        barStatus.text = "点上方按钮开始免流"; barStatus.textSize = 13f
        barStatus.setTextColor(Color.WHITE)
        bar.addView(barStatus, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        actionBtn = Button(this)
        actionBtn.text = "开始免流"; actionBtn.textSize = 14f
        actionBtn.setTextColor(Color.BLACK)
        actionBtn.setOnClickListener {
            if (FreeProxy.running) stopTunnel() else startTunnelFor(activeKind ?: "pan", null)
        }
        bar.addView(actionBtn)
        return bar
    }

    // ---- 隧道控制 ----
    private fun launchTunnel(kind: String, suffix: String?) {
        activeKind = kind
        val i = Intent(this, TunnelVpnService::class.java)
            .putExtra(TunnelVpnService.EXTRA_KIND, kind)
            .putExtra(TunnelVpnService.EXTRA_SUFFIX, suffix)
        startService(i)
        Toast.makeText(this, "已启动：${when (kind) { "fraud" -> "反诈直连"; "baidu" -> "百度直连"; else -> "云盘直连" }}", Toast.LENGTH_SHORT).show()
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

    // ---- 自检：显式走 7078 代理链（URLConnection 不吃 VPN 系统代理） ----
    private fun runSelfTest() {
        val gwBefore = FreeProxy.gatewayBytes.get()
        runOnUiThread { diagText.text = "正在通过免流代理请求 www.baidu.com:443 …" }
        try {
            val p = java.net.Socket("127.0.0.1", FreeProxy.HTTP_PORT)
            p.soTimeout = 15000
            p.getOutputStream().write(
                "CONNECT www.baidu.com:443 HTTP/1.1\r\nHost: www.baidu.com\r\n\r\n".toByteArray())
            p.getOutputStream().flush()
            val buf = ByteArray(1024)
            val n = p.getInputStream().read(buf)
            val status = String(buf, 0, maxOf(n, 0), Charsets.ISO_8859_1).split("\r\n").firstOrNull() ?: ""
            Thread.sleep(800)
            val gwDelta = FreeProxy.gatewayBytes.get() - gwBefore
            val msg = when {
                status.contains(" 200") && gwDelta > 0 ->
                    "✅ 代理链路通：CONNECT 200 · 免流字节 +$gwDelta B（已走网关）"
                status.contains(" 200") ->
                    "代理返回 200 但网关计数未变（可能走了直连回退），网络可用"
                else -> "代理链路失败（$status）——看上方日志定位网关错误"
            }
            runOnUiThread { diagText.text = msg }
            p.close()
        } catch (e: Exception) {
            runOnUiThread { diagText.text = "自检失败：${e.message}" }
        }
    }

    // ---- 轮询刷新 ----
    private fun poll() {
        while (true) {
            val gw = FreeProxy.gatewayBytes.get()
            val dir = FreeProxy.directBytes.get()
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
                styleSegments(if (running) active else null)
                barStatus.text = if (running) "隧道运行中 · ${FreeProxy.config.name}" else "点上方方案开始免流"
                actionBtn.text = if (running) "停止" else "开始免流"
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
        // v110：网关延迟与直连名单随刷新一起更新
        val lat = gatewayLatency
        gwText.text = FreeProxy.config.gateways.joinToString("\n") { ep ->
            val ms = lat[ep.host]
            val tail = when {
                ms == null -> "未测"
                ms < 0 -> "不可用"
                else -> "${ms}ms"
            }
            "${ep.name}  ${ep.host}  $tail"
        } + "\n（延迟低的会排在选路前面）"
        val allow = FreeProxy.allowlist()
        allowText.text = if (allow.isEmpty()) "（空：网关 403 会自动收录）" else allow.joinToString("\n")
        runOnUiThread {
            // v121：免流域名统计 —— 免流次数多的就是网关白名单真实收的
            statText.text = FreeProxy.hostStats.entries
                .sortedByDescending { it.value.gwBytes.get() + it.value.dirBytes.get() }
                .take(14)
                .joinToString("\n") { (h, st) ->
                    val gw = "${st.gwCount.get()}次/${fmtB(st.gwBytes.get())}"
                    val dir = "${st.dirCount.get()}次/${fmtB(st.dirBytes.get())}"
                    "$h\n　免流 $gw · 直连 $dir"
                }
                .ifEmpty { "（暂无连接。提示：免流次数>0 的域名 = 网关白名单真的收了）" }
        }
        runOnUiThread {
            // v129：热点客户端代理地址实时探测（各 ROM 热点网段不同，不能写死）
            val addrs = FreeProxy.lanAddresses()
            lanAddrText.text = if (addrs.isEmpty()) "本机地址：探测中…"
            else "局域网地址（客户端代理填其中一个的 :7078）：\n" + addrs.joinToString("\n")
            val kind = activeKind ?: FreeProxy.config.kind
            val schemeName = when (kind) {
                "fraud" -> "反诈直连"; "baidu" -> "百度直连"; else -> "云盘直连"
            }
            ruleTitle.text = "生效规则（${FreeProxy.config.matchHosts.size} 条）· $schemeName"
            ruleBody.text = FreeProxy.config.matchHosts.joinToString("、") +
                " → 走免流网关（HTTP 走 ${FreeProxy.config.httpGateway} 改写，HTTPS 走网关池 CONNECT）\n其余 → " +
                if (FreeProxy.scopeMatchedOnly) "直接拒绝（代理范围=仅规则域名）" else "passthrough 直连"
            val prefs = getSharedPreferences("cfg", MODE_PRIVATE)
            val full = prefs.getBoolean("fullTunnel", false)
            val okGw = lat.count { it.value in 1..60000 }
            diagStatus.text = buildString {
                append("方案：$schemeName\n")
                append("隧道：${if (FreeProxy.running) "运行中" else "未运行"}\n")
                append("模式：${if (full) "整机接管（tun2socks）" else "不断网（只下发系统代理）"}\n")
                append("代理范围：${if (FreeProxy.scopeMatchedOnly) "仅规则域名" else "全部网页流量"}\n")
                append("DNS：${FreeProxy.config.dns}\n")
                append("网关：${FreeProxy.config.gateways.size} 个")
                append(if (okGw > 0) "（测过可用 $okGw）" else "（未测延迟）")
                append("\n直连名单：${FreeProxy.allowlist().size} 条\n")
                append("免流 / 计费：${fmtB(FreeProxy.gatewayBytes.get())} / ${fmtB(FreeProxy.directBytes.get())}\n")
                append("版本：${runCatching {
                    packageManager.getPackageInfo(packageName, 0).versionName
                }.getOrNull() ?: "-"}")
            }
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

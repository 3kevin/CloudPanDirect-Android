package com.cpi.direct

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private lateinit var statusText: TextView
    private lateinit var toggleBtn: Button
    private lateinit var lanBox: CheckBox

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val title = TextView(this).apply {
            text = "联通直连（免流）"
            textSize = 22f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, pad)
        }
        statusText = TextView(this).apply {
            text = "隧道未运行"
            textSize = 14f
        }
        toggleBtn = Button(this).apply {
            text = "启动隧道"
            setOnClickListener {
                if (FreeProxy.running) {
                    stopTunnel()
                    return@setOnClickListener
                }
                val intent = VpnService.prepare(this@MainActivity)
                if (intent != null) {
                    startActivityForResult(intent, 1)
                } else {
                    startTunnel()
                }
            }
        }
        lanBox = CheckBox(this).apply {
            text = "热点共享（热点设备代理填 手机IP:7078）"
            isChecked = getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("lanShare", false)
            setOnCheckedChangeListener { _, checked ->
                getSharedPreferences("cfg", MODE_PRIVATE).edit().putBoolean("lanShare", checked).apply()
                FreeProxy.lanShare = checked
                if (FreeProxy.running) {
                    // 重启代理以应用监听变化
                    stopTunnel()
                    startTunnel()
                }
            }
        }
        root.addView(title)
        root.addView(toggleBtn)
        root.addView(lanBox)
        root.addView(statusText)
        setContentView(root)

        thread { poll() }
    }

    private fun startTunnel() {
        val i = Intent(this, TunnelVpnService::class.java)
        startService(i)
    }

    private fun stopTunnel() {
        startService(Intent(this, TunnelVpnService::class.java).setAction(TunnelVpnService.ACTION_STOP))
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && resultCode == RESULT_OK) startTunnel()
    }

    private fun poll() {
        while (true) {
            val running = FreeProxy.running
            val gw = FreeProxy.gatewayBytes
            val dir = FreeProxy.directBytes
            runOnUiThread {
                if (running) {
                    toggleBtn.text = "停止隧道"
                    statusText.text = "免流（走网关）%.2f MB · 计费 %.2f MB\nLAN: %s".format(
                        gw / 1048576.0, dir / 1048576.0,
                        if (FreeProxy.lanShare) "开启（0.0.0.0:7078）" else "关闭"
                    )
                } else {
                    toggleBtn.text = "启动隧道"
                    statusText.text = "隧道未运行"
                }
            }
            Thread.sleep(1000)
        }
    }
}

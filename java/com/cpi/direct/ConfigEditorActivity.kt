package com.cpi.direct

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.widget.TextView
import java.io.File
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast

/** 配置编辑页：读写 filesDir 下的 svpn.json / fraud-svpn.json（重新连接隧道后生效）。 */
class ConfigEditorActivity : Activity() {

    private lateinit var editor: EditText
    private lateinit var kind: String

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        kind = intent?.getStringExtra("kind") ?: "pan"
        val fileName = if (kind == "fraud") "fraud-svpn.json" else "svpn.json"
        val file = File(filesDir, fileName)
        if (!file.exists()) {
            file.writeText(if (kind == "fraud") FreeConfig.FRAUD_DEFAULT_JSON else FreeConfig.PAN_DEFAULT_JSON)
        }

        val pad = (14 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(pad, pad, pad, pad)

        val title = TextView(this)
        title.text = "编辑${if (kind == "fraud") "反诈" else "云盘"}配置（$fileName）"
        title.textSize = 16f; title.setTextColor(Color.BLACK)
        title.setPadding(0, 0, 0, pad / 2)
        root.addView(title)

        editor = EditText(this)
        editor.setText(file.readText())
        editor.minLines = 12
        editor.textSize = 11f
        editor.typeface = android.graphics.Typeface.MONOSPACE
        root.addView(editor)

        val save = Button(this); save.text = "保存（重新连接隧道后生效）"
        save.setOnClickListener {
            try {
                org.json.JSONObject(editor.text.toString())  // 校验 JSON 合法
                file.writeText(editor.text.toString())
                Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
                finish()
            } catch (e: Exception) {
                Toast.makeText(this, "JSON 格式错误：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        root.addView(save)
        setContentView(root)
    }

    companion object {
        fun intent(activity: Activity, kind: String): Intent =
            Intent(activity, ConfigEditorActivity::class.java).putExtra("kind", kind)
    }
}

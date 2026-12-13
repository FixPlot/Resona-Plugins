package com.aidj.plugin.neurallyrics

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class PluginInfoActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        val pad = (24 * dp).toInt()
        val hasCava = runCatching { assets.open("models/cavaalign.onnx").close(); true }.getOrDefault(false)
        val hasCam = runCatching { assets.open("models/campplus.onnx").close(); true }.getOrDefault(false)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0D0F16"))
            setPadding(pad, pad, pad, pad)
        }
        root.addView(TextView(this).apply {
            text = "Resona Neural Lyrics"
            textSize = 22f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = "Companion Plugin · API v1\n\n" +
                "• CavaAlign CTC (16 MB): ${if (hasCava) "Ready" else "Missing"}\n" +
                "• CAM++ Duet Split (30 MB): ${if (hasCam) "Ready" else "Missing"}\n\n" +
                "Открой Resona → Настройки → Плагины и модули."
            textSize = 14f
            setTextColor(Color.parseColor("#B8C0D0"))
            gravity = Gravity.CENTER
            setPadding(0, (14 * dp).toInt(), 0, (24 * dp).toInt())
        })
        root.addView(Button(this).apply {
            text = "Open Resona"
            setOnClickListener {
                packageManager.getLaunchIntentForPackage("com.aidj.app")?.let { startActivity(it) }
            }
        })
        setContentView(root)
    }
}

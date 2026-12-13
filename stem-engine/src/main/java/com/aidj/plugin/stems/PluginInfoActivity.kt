package com.aidj.plugin.stems

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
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
        val info = StemSeparationEngine.statusSummary(applicationContext)
        val cacheView = TextView(this).apply {
            setTextColor(Color.parseColor("#A7B0C0"))
            textSize = 13f
        }
        fun refreshCache() {
            val (cnt, bytes) = StemSeparationEngine.cacheStats(applicationContext)
            cacheView.text = "Кэш стемов: $cnt файл(ов) · ${"%.1f".format(bytes / (1024.0 * 1024.0))} MB"
        }
        refreshCache()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0D1017"))
            setPadding(pad, pad, pad, pad)

            addView(TextView(context).apply {
                text = "Resona Stem Engine"
                setTextColor(Color.WHITE)
                textSize = 24f
                setTypeface(null, Typeface.BOLD)
            })
            addView(TextView(context).apply {
                text = "Плагин для Resona (API v1)\n\n$info\n\nИспользуется автоматически для караоке, чистых DJ-переходов и улучшения Neural Lyrics."
                setTextColor(Color.parseColor("#C8D0DC"))
                textSize = 14f
                setPadding(0, (14 * dp).toInt(), 0, (18 * dp).toInt())
            })
            addView(cacheView)
            addView(Button(context).apply {
                text = "Очистить кэш стемов"
                setOnClickListener {
                    StemSeparationEngine.clearCache(applicationContext)
                    refreshCache()
                }
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (14 * dp).toInt() })
        }
        setContentView(root)
    }
}

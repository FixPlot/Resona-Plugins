package com.aidj.plugin.radio

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class PluginInfoActivity : Activity() {
    private lateinit var statsTv: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RadioPluginStore.ensureLoaded(this)
        val dp = resources.displayMetrics.density
        fun Int.dp() = (this * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#0B0F1A"))
            setPadding(24.dp(), 56.dp(), 24.dp(), 32.dp())
        }

        val badge = TextView(this).apply {
            text = "RESONA PLUGIN · API v1"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(12.dp(), 5.dp(), 12.dp(), 5.dp())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1D38BDF8"))
                cornerRadius = 50f * dp
            }
        }
        val title = TextView(this).apply {
            text = "Resona Discovery Radio"
            setTextColor(Color.WHITE)
            textSize = 23f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 14.dp(), 0, 6.dp())
        }
        val desc = TextView(this).apply {
            text = "Companion module for Resona Player.\nYT Music Automix · Deezer · SoundCloud · Audius · Studio Filter · Saved Likes."
            setTextColor(Color.parseColor("#A8B3CF"))
            textSize = 13.5f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 22.dp())
        }
        statsTv = TextView(this).apply {
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(16.dp(), 14.dp(), 16.dp(), 14.dp())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#141B2D"))
                setStroke(1.dp(), Color.parseColor("#2A3550"))
                cornerRadius = 14f * dp
            }
        }
        val openBtn = Button(this).apply {
            text = "Open Resona"
            setTextColor(Color.parseColor("#081018"))
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#38BDF8"))
                cornerRadius = 12f * dp
            }
            setOnClickListener {
                val launch = packageManager.getLaunchIntentForPackage("com.aidj.app")
                    ?: packageManager.getLaunchIntentForPackage("com.aidj.app.debug")
                if (launch != null) startActivity(launch)
                else Toast.makeText(this@PluginInfoActivity, "Resona is not installed", Toast.LENGTH_SHORT).show()
            }
        }
        val clearBtn = Button(this).apply {
            text = "Clear Radio Cache"
            setTextColor(Color.parseColor("#E2E8F0"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1C2438"))
                cornerRadius = 12f * dp
            }
            setOnClickListener {
                RadioMediaResolver.clearCache(this@PluginInfoActivity)
                refreshStats()
                Toast.makeText(this@PluginInfoActivity, "Cache cleared", Toast.LENGTH_SHORT).show()
            }
        }

        root.addView(badge)
        root.addView(title)
        root.addView(desc)
        root.addView(statsTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = 18.dp() })
        root.addView(openBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 46.dp()).apply { bottomMargin = 10.dp() })
        root.addView(clearBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 44.dp()))
        setContentView(root)
        refreshStats()
    }

    private fun refreshStats() {
        val (likes, dis) = RadioPluginStore.counts()
        val (bytes, files) = RadioMediaResolver.cacheStats(this)
        val mb = bytes / (1024L * 1024L)
        statsTv.text = "Saved Radio Likes: $likes\nDisliked tracks: $dis\nCached audio: $files files ($mb MB)"
    }
}

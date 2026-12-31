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
import kotlinx.coroutines.*

class PluginInfoActivity : Activity() {
    private lateinit var statsTv: TextView
    private lateinit var updateBtn: Button
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RadioPluginStore.ensureLoaded(this)
        val dp = resources.displayMetrics.density
        fun Int.dp() = (this * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#0B0F1A"))
            setPadding(24.dp(), 52.dp(), 24.dp(), 32.dp())
        }

        val badge = TextView(this).apply {
            text = "RESONA PLUGIN · yt-dlp ENGINE"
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
            text = "Seal / yt-dlp audio engine for Resona.\nYT Music Automix · Deezer · SoundCloud · Audius · Saved Likes."
            setTextColor(Color.parseColor("#A8B3CF"))
            textSize = 13.5f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 20.dp())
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
            background = GradientDrawable().apply { setColor(Color.parseColor("#38BDF8")); cornerRadius = 12f * dp }
            setOnClickListener {
                val launch = packageManager.getLaunchIntentForPackage("com.aidj.app")
                    ?: packageManager.getLaunchIntentForPackage("com.aidj.app.debug")
                if (launch != null) startActivity(launch)
                else Toast.makeText(this@PluginInfoActivity, "Resona is not installed", Toast.LENGTH_SHORT).show()
            }
        }
        updateBtn = Button(this).apply {
            text = "Update yt-dlp (Nightly)"
            setTextColor(Color.parseColor("#38BDF8"))
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#142238"))
                setStroke(1.dp(), Color.parseColor("#2D4F7C"))
                cornerRadius = 12f * dp
            }
            setOnClickListener { runYtDlpUpdate() }
        }
        val clearBtn = Button(this).apply {
            text = "Clear Radio Cache"
            setTextColor(Color.parseColor("#E2E8F0"))
            background = GradientDrawable().apply { setColor(Color.parseColor("#1C2438")); cornerRadius = 12f * dp }
            setOnClickListener {
                RadioMediaResolver.clearCache(this@PluginInfoActivity)
                refreshStats()
                Toast.makeText(this@PluginInfoActivity, "Cache cleared", Toast.LENGTH_SHORT).show()
            }
        }

        root.addView(badge)
        root.addView(title)
        root.addView(desc)
        root.addView(statsTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = 16.dp() })
        root.addView(openBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 46.dp()).apply { bottomMargin = 10.dp() })
        root.addView(updateBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 44.dp()).apply { bottomMargin = 10.dp() })
        root.addView(clearBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 44.dp()))
        setContentView(root)
        refreshStats()
    }

    private fun runYtDlpUpdate() {
        updateBtn.isEnabled = false
        updateBtn.text = "Updating yt-dlp..."
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { RadioMediaResolver.updateYtDlp(this@PluginInfoActivity) }
            }
            updateBtn.isEnabled = true
            updateBtn.text = "Update yt-dlp (Nightly)"
            res.onSuccess { st ->
                Toast.makeText(this@PluginInfoActivity, "yt-dlp: $st", Toast.LENGTH_SHORT).show()
                refreshStats()
            }.onFailure { err ->
                Toast.makeText(this@PluginInfoActivity, "Update failed: ${err.message?.take(60)}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun refreshStats() {
        val (likes, dis) = RadioPluginStore.counts()
        val (bytes, files) = RadioMediaResolver.cacheStats(this)
        val mb = bytes / (1024L * 1024L)
        statsTv.text = "yt-dlp: loading...\nSaved Radio Likes: $likes\nDisliked tracks: $dis\nCached audio: $files files ($mb MB)"
        scope.launch {
            val ver = withContext(Dispatchers.IO) { RadioMediaResolver.ytDlpVersion(this@PluginInfoActivity) }
            statsTv.text = "yt-dlp: $ver\nSaved Radio Likes: $likes\nDisliked tracks: $dis\nCached audio: $files files ($mb MB)"
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

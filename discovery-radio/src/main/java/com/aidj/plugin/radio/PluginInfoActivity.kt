package com.aidj.plugin.radio

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.*

class PluginInfoActivity : Activity() {
    private lateinit var statsTv: TextView
    private lateinit var logTv: TextView
    private lateinit var updateBtn: Button
    private lateinit var testBtn: Button
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RadioPluginStore.ensureLoaded(this)
        val dp = resources.displayMetrics.density
        fun Int.dp() = (this * dp).toInt()

        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#0B0F1A")) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(24.dp(), 48.dp(), 24.dp(), 32.dp())
        }

        val badge = TextView(this).apply {
            text = "RESONA PLUGIN · yt-dlp ENGINE"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(12.dp(), 5.dp(), 12.dp(), 5.dp())
            background = GradientDrawable().apply { setColor(Color.parseColor("#1D38BDF8")); cornerRadius = 50f * dp }
        }
        val title = TextView(this).apply {
            text = "Resona Discovery Radio"
            setTextColor(Color.WHITE)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 14.dp(), 0, 6.dp())
        }
        val desc = TextView(this).apply {
            text = "Seal / yt-dlp audio engine for Resona.\nYT Music Automix · Deezer · SoundCloud · Audius · Saved Likes."
            setTextColor(Color.parseColor("#A8B3CF"))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 18.dp())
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
        testBtn = Button(this).apply {
            text = "Test Download (1 track)"
            setTextColor(Color.parseColor("#34D399"))
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#112622"))
                setStroke(1.dp(), Color.parseColor("#24594B"))
                cornerRadius = 12f * dp
            }
            setOnClickListener { runSelfTest() }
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
        logTv = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setPadding(12.dp(), 10.dp(), 12.dp(), 10.dp())
            text = "Tap «Test Download» to verify wave + yt-dlp speed"
            background = GradientDrawable().apply { setColor(Color.parseColor("#0F1524")); cornerRadius = 10f * dp }
        }

        val lp = { mb: Int -> LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = mb.dp() } }
        val blp = { mb: Int -> LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 44.dp()).apply { bottomMargin = mb.dp() } }

        root.addView(badge)
        root.addView(title)
        root.addView(desc)
        root.addView(statsTv, lp(16))
        root.addView(openBtn, blp(10))
        root.addView(testBtn, blp(10))
        root.addView(updateBtn, blp(10))
        root.addView(clearBtn, blp(12))
        val proxyRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val proxyEt = EditText(this).apply {
            hint = "Proxy (e.g. socks5://127.0.0.1:10808)"
            setText(RadioMediaResolver.loadProxy(this@PluginInfoActivity))
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            textSize = 12.5f
            isSingleLine = true
            setPadding(12.dp(), 10.dp(), 12.dp(), 10.dp())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#141B2D"))
                setStroke(1.dp(), Color.parseColor("#2A3550"))
                cornerRadius = 10f * dp
            }
        }
        val saveProxyBtn = Button(this).apply {
            text = "Save"
            setTextColor(Color.parseColor("#081018"))
            typeface = Typeface.DEFAULT_BOLD
            textSize = 12f
            background = GradientDrawable().apply { setColor(Color.parseColor("#38BDF8")); cornerRadius = 10f * dp }
            setOnClickListener {
                RadioMediaResolver.setProxy(this@PluginInfoActivity, proxyEt.text.toString())
                Toast.makeText(this@PluginInfoActivity, "Proxy saved", Toast.LENGTH_SHORT).show()
            }
        }
        proxyRow.addView(proxyEt, LinearLayout.LayoutParams(0, 42.dp(), 1f).apply { marginEnd = 8.dp() })
        proxyRow.addView(saveProxyBtn, LinearLayout.LayoutParams(72.dp(), 42.dp()))
        root.addView(proxyRow, lp(12))
        root.addView(logTv, lp(8))
        scroll.addView(root)
        setContentView(scroll)
        refreshStats()
    }

    private fun runSelfTest() {
        testBtn.isEnabled = false
        val t0 = System.currentTimeMillis()
        val lines = ArrayList<String>()
        fun log(s: String) {
            val sec = "%.1fs".format((System.currentTimeMillis() - t0) / 1000.0)
            lines.add("[$sec] $s")
            runOnUiThread { logTv.text = lines.joinToString("\n") }
        }
        log("Checking network + VPN...")
        scope.launch {
            withContext(Dispatchers.IO) {
                log(RadioMediaResolver.quickNetCheck(this@PluginInfoActivity))
                log("Building wave (Geoxor - Moonlight)...")
                val wave = runCatching {
                    RadioWaveCurator.buildWave(RadioMediaResolver.metaHttp, "Geoxor", "Moonlight", "", "", "[]", "[]", emptySet())
                }.getOrDefault(emptyList())
                log("Wave candidates: ${wave.size}")
                val cand = wave.firstOrNull() ?: RadioCandidate("Geoxor", "Nana")
                log("Trying: ${cand.artist} - ${cand.title} (vid=${cand.ytVideoId.ifBlank { "none" }})")
                val diag = ArrayList<String>()
                val res = RadioMediaResolver.prepareTrack(this@PluginInfoActivity, cand, "balanced", diag) { st -> log("stage: $st") }
                if (res != null) {
                    if (diag.isNotEmpty()) log("notes: ${diag.joinToString(" | ")}")
                    val kb = res.audioFile.length() / 1024
                    log("OK! ${res.sourceLabel} -> ${res.audioExt} ($kb KB), art=${res.artFile != null}, lrc=${res.lrcText.length}ch")
                } else {
                    log("FAIL: ${diag.joinToString(" | ")}")
                }
            }
            testBtn.isEnabled = true
            refreshStats()
        }
    }

    private fun runYtDlpUpdate() {
        updateBtn.isEnabled = false
        updateBtn.text = "Updating yt-dlp..."
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { RadioMediaResolver.updateYtDlp(this@PluginInfoActivity) } }
            updateBtn.isEnabled = true
            updateBtn.text = "Update yt-dlp (Nightly)"
            res.onSuccess { Toast.makeText(this@PluginInfoActivity, "yt-dlp: $it", Toast.LENGTH_SHORT).show(); refreshStats() }
                .onFailure { Toast.makeText(this@PluginInfoActivity, "Update failed: ${it.message?.take(60)}", Toast.LENGTH_LONG).show() }
        }
    }

    private fun refreshStats() {
        val (likes, dis) = RadioPluginStore.counts()
        val (bytes, files) = RadioMediaResolver.cacheStats(this)
        val mb = bytes / (1024L * 1024L)
        scope.launch {
            val (ver, qjs) = withContext(Dispatchers.IO) { RadioMediaResolver.ytDlpVersion(this@PluginInfoActivity) to RadioMediaResolver.qjsVersion(this@PluginInfoActivity) }
            statsTv.text = "yt-dlp: $ver\nqjs: $qjs\nSaved Radio Likes: $likes\nDisliked tracks: $dis\nCached audio: $files files ($mb MB)"
        }
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}

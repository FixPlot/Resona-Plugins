package com.aidj.plugin.radio

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import java.util.Locale

class DiscoveryRadioService : Service() {
    companion object {
        private const val MSG_PING = 1
        private const val MSG_PROGRESS = 11
        private const val MSG_RESULT = 12
        private const val MSG_RESOLVE_RADIO_AUDIO = 30
        private const val MSG_RADIO_NEXT_TRACK = 31
        private const val MSG_RADIO_FEEDBACK = 32
        private const val MSG_RADIO_GET_LIKES = 33
        private const val MSG_RADIO_CLEAR_CACHE = 34
        private const val AUTHORITY = "com.aidj.plugin.radio.files"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val waveMutex = Mutex()
    private val candidateQueue = ArrayDeque<RadioCandidate>()
    @Volatile private var lastWaveSeedKey = ""
    @Volatile private var preloadedSeedKey = ""
    @Volatile private var preloadedNext: PreparedRadioTrack? = null
    private var preloadJob: Job? = null

    private lateinit var messenger: Messenger

    override fun onCreate() {
        super.onCreate()
        RadioPluginStore.ensureLoaded(this)
        messenger = Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                val reply = msg.replyTo ?: return
                val data = Bundle(msg.data)
                when (msg.what) {
                    MSG_PING -> handlePing(reply)
                    MSG_RESOLVE_RADIO_AUDIO -> scope.launch { handleResolveAudio(data, reply) }
                    MSG_RADIO_NEXT_TRACK -> scope.launch { handleNextTrack(data, reply) }
                    MSG_RADIO_FEEDBACK -> scope.launch { handleFeedback(data, reply) }
                    MSG_RADIO_GET_LIKES -> scope.launch { handleGetLikes(reply) }
                    MSG_RADIO_CLEAR_CACHE -> scope.launch { handleClearCache(reply) }
                }
            }
        })
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        preloadJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun safeCaller(b: Bundle): String {
        val raw = b.getString("callerPackage").orEmpty().trim()
        return if (raw == "com.aidj.app" || raw == "com.aidj.app.debug") raw else "com.aidj.app"
    }

    private fun sendMsg(reply: Messenger, what: Int, b: Bundle) {
        runCatching { reply.send(Message.obtain(null, what).apply { data = b }) }
    }

    private fun sendProgress(reply: Messenger, note: String) {
        sendMsg(reply, MSG_PROGRESS, Bundle().apply { putString("note", note) })
    }

    private fun handlePing(reply: Messenger) {
        val (likes, _) = RadioPluginStore.counts()
        val (_, files) = RadioMediaResolver.cacheStats(this)
        sendMsg(reply, MSG_RESULT, Bundle().apply {
            putBoolean("ok", true)
            putString("info", "Discovery Radio v1.0.0 · likes=$likes · cached=$files")
        })
    }

    private suspend fun handleResolveAudio(b: Bundle, reply: Messenger) {
        val hit = runCatching {
            RadioMediaResolver.resolveFirstStream(
                artist = b.getString("artist").orEmpty(),
                title = b.getString("title").orEmpty(),
                album = b.getString("album").orEmpty(),
                durationMs = b.getLong("durationMs", 0L),
                videoId = b.getString("videoId").orEmpty(),
                quality = b.getString("audioQuality").orEmpty().ifBlank { "high" }
            )
        }.getOrNull()
        sendMsg(reply, MSG_RESULT, Bundle().apply {
            putBoolean("ok", hit != null)
            if (hit != null) {
                putString("streamUrl", hit.url)
                putString("mime", hit.mime)
                putString("ua", hit.ua)
                putString("videoId", hit.videoId)
            } else {
                putString("error", "No playable stream found")
            }
        })
    }

    private suspend fun handleNextTrack(b: Bundle, reply: Messenger) {
        val caller = safeCaller(b)
        val seedArtist = b.getString("seedArtist").orEmpty()
        val seedTitle = b.getString("seedTitle").orEmpty()
        val seedGenre = b.getString("seedGenre").orEmpty()
        val moodPrompt = b.getString("moodPrompt").orEmpty()
        val extraSeedsJson = b.getString("extraSeedsJson").orEmpty()
        val aiCandsJson = b.getString("aiCandidatesJson").orEmpty()
        val quality = b.getString("audioQuality").orEmpty().ifBlank { "high" }
        val clearQueue = b.getBoolean("clearQueue", false)

        val excludeKeys = HashSet<String>(512)
        runCatching {
            val raw = b.getString("excludeKeysJson").orEmpty()
            if (raw.length > 2) {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { excludeKeys.add(it) }
            }
        }

        val waveSeedKey = "${seedArtist.trim()}::${seedTitle.trim()}::${moodPrompt.trim()}::$quality".lowercase(Locale.ROOT)
        val prepared = waveMutex.withLock {
            if (clearQueue) {
                preloadJob?.cancel()
                preloadedNext = null
                candidateQueue.clear()
                lastWaveSeedKey = ""
            }

            // Instant hit if background preloader already finished the next track for this wave!
            val ready = preloadedNext
            if (ready != null && preloadedSeedKey == waveSeedKey && ready.audioFile.exists() && ready.audioFile.length() > 96_000L) {
                val rk = RadioPluginStore.normKey(ready.artist, ready.title)
                if (rk !in excludeKeys && !RadioPluginStore.isBlockedKey(rk)) {
                    preloadedNext = null
                    return@withLock ready
                } else {
                    preloadedNext = null
                }
            }

            if (candidateQueue.size < 3 || (waveSeedKey != lastWaveSeedKey && candidateQueue.size < 6)) {
                sendProgress(reply, "Подбираю волну...")
                val fresh = RadioWaveCurator.buildWave(
                    http = RadioMediaResolver.http,
                    seedArtist = seedArtist,
                    seedTitle = seedTitle,
                    seedGenre = seedGenre,
                    moodPrompt = moodPrompt,
                    extraSeedsJson = extraSeedsJson,
                    aiCandidatesJson = aiCandsJson,
                    excludeKeys = excludeKeys
                )
                lastWaveSeedKey = waveSeedKey
                val queuedKeys = candidateQueue.mapTo(HashSet()) { RadioPluginStore.normKey(it.artist, it.title) }
                fresh.forEach { c ->
                    val k = RadioPluginStore.normKey(c.artist, c.title)
                    if (k.isNotEmpty() && queuedKeys.add(k)) candidateQueue.addLast(c)
                }
            }

            var built: PreparedRadioTrack? = null
            var tries = 0
            while (tries < 6 && built == null && candidateQueue.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val cand = candidateQueue.removeFirst()
                val k = RadioPluginStore.normKey(cand.artist, cand.title)
                if (k.isEmpty() || k in excludeKeys || RadioPluginStore.isBlockedKey(k)) continue
                tries++
                sendProgress(reply, "Загружаю: ${cand.artist} — ${cand.title}")
                built = RadioMediaResolver.prepareTrack(this@DiscoveryRadioService, cand, quality)
            }
            built
        }

        if (prepared == null) {
            sendMsg(reply, MSG_RESULT, Bundle().apply {
                putBoolean("ok", false)
                putString("error", "Не удалось подобрать/загрузить трек (проверь интернет/VPN)")
            })
            return
        }

        RadioPluginStore.markServed(this, prepared.artist, prepared.title)

        val audioUri = FileProvider.getUriForFile(this, AUTHORITY, prepared.audioFile)
        grantUriPermission(caller, audioUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val artUri = prepared.artFile?.takeIf { it.exists() && it.length() > 512L }?.let { f ->
            FileProvider.getUriForFile(this, AUTHORITY, f).also { u ->
                grantUriPermission(caller, u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        sendMsg(reply, MSG_RESULT, Bundle().apply {
            putBoolean("ok", true)
            putString("artist", prepared.artist)
            putString("title", prepared.title)
            putString("album", prepared.album)
            putLong("durationMs", prepared.durationMs)
            putString("videoId", prepared.videoId)
            putString("artworkUrl", prepared.artworkUrl)
            putString("sourceLabel", prepared.sourceLabel)
            putString("audioUri", audioUri.toString())
            putString("audioExt", prepared.audioExt)
            if (artUri != null) putString("artUri", artUri.toString())
            putString("lrcText", prepared.lrcText)
        })

        // Quietly warm up 1 next track in background for instant next-track handoff
        scheduleBackgroundPreload(waveSeedKey, quality, excludeKeys)
    }

    private fun scheduleBackgroundPreload(seedKey: String, quality: String, excludeKeys: Set<String>) {
        if (preloadJob?.isActive == true || preloadedNext != null) return
        preloadJob = scope.launch {
            delay(1800L)
            waveMutex.withLock {
                if (preloadedNext != null || candidateQueue.isEmpty()) return@withLock
                val nextCand = candidateQueue.firstOrNull { c ->
                    val k = RadioPluginStore.normKey(c.artist, c.title)
                    k.isNotEmpty() && k !in excludeKeys && !RadioPluginStore.isBlockedKey(k)
                } ?: return@withLock
                candidateQueue.remove(nextCand)
                val ready = runCatching { RadioMediaResolver.prepareTrack(this@DiscoveryRadioService, nextCand, quality) }.getOrNull()
                if (ready != null) {
                    preloadedSeedKey = seedKey
                    preloadedNext = ready
                }
            }
        }
    }

    private suspend fun handleFeedback(b: Bundle, reply: Messenger) {
        val action = b.getString("action").orEmpty()
        val artist = b.getString("artist").orEmpty()
        val title = b.getString("title").orEmpty()
        val counts = when (action) {
            "like" -> RadioPluginStore.addLike(
                this, artist, title,
                b.getString("album").orEmpty(),
                b.getLong("durationMs", 0L),
                b.getString("videoId").orEmpty(),
                b.getString("artworkUrl").orEmpty()
            )
            "unlike" -> RadioPluginStore.removeLike(this, artist, title)
            "dislike" -> {
                val badArt = RadioPluginStore.primaryArtistLow(artist)
                waveMutex.withLock {
                    if (badArt.isNotEmpty()) candidateQueue.removeAll { RadioPluginStore.primaryArtistLow(it.artist) == badArt }
                    preloadedNext?.let { if (RadioPluginStore.primaryArtistLow(it.artist) == badArt) preloadedNext = null }
                }
                RadioPluginStore.addDislike(this, artist, title)
            }
            "early_skip" -> RadioPluginStore.recordEarlySkip(this, artist, title)
            "clear_dislikes" -> RadioPluginStore.clearDislikes(this)
            "clear_queue" -> {
                waveMutex.withLock { preloadJob?.cancel(); preloadedNext = null; candidateQueue.clear(); lastWaveSeedKey = "" }
                RadioPluginStore.counts()
            }
            else -> RadioPluginStore.counts()
        }
        sendMsg(reply, MSG_RESULT, Bundle().apply {
            putBoolean("ok", true)
            putInt("likedCount", counts.first)
            putInt("dislikedCount", counts.second)
        })
    }

    private fun handleGetLikes(reply: Messenger) {
        val json = RadioPluginStore.exportLikesJson(this)
        val (_, disCnt) = RadioPluginStore.counts()
        val (bytes, files) = RadioMediaResolver.cacheStats(this)
        sendMsg(reply, MSG_RESULT, Bundle().apply {
            putBoolean("ok", true)
            putString("likesJson", json)
            putInt("dislikedCount", disCnt)
            putLong("cacheBytes", bytes)
            putInt("cacheFiles", files)
        })
    }

    private suspend fun handleClearCache(reply: Messenger) {
        waveMutex.withLock { preloadJob?.cancel(); preloadedNext = null }
        RadioMediaResolver.clearCache(this)
        sendMsg(reply, MSG_RESULT, Bundle().apply { putBoolean("ok", true) })
    }
}

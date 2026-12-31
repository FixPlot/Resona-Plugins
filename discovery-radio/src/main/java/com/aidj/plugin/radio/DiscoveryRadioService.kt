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
import org.json.JSONArray
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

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
    private val queueLock = Any()
    private val candidateQueue = ArrayDeque<RadioCandidate>()
    @Volatile private var lastWaveSeedKey = ""
    @Volatile private var preloadedSeedKey = ""
    @Volatile private var preloadedNext: PreparedRadioTrack? = null
    private var activeNextJob: Job? = null
    private var preloadJob: Job? = null

    private lateinit var messenger: Messenger

    override fun onCreate() {
        super.onCreate()
        RadioPluginStore.ensureLoaded(this)
        RadioMediaResolver.loadProxy(this)
        scope.launch { runCatching { RadioMediaResolver.ensureInit(this@DiscoveryRadioService) } }
        messenger = Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                val reply = msg.replyTo ?: return
                val data = Bundle(msg.data)
                when (msg.what) {
                    MSG_PING -> handlePing(reply)
                    MSG_RESOLVE_RADIO_AUDIO -> launchGuarded(reply) { handleResolveAudio(data, reply) }
                    MSG_RADIO_NEXT_TRACK -> {
                        preloadJob?.cancel()
                        activeNextJob?.cancel()
                        RadioMediaResolver.cancelActiveDownload()
                        activeNextJob = launchGuarded(reply) { handleNextTrack(data, reply) }
                    }
                    MSG_RADIO_FEEDBACK -> launchGuarded(reply) { handleFeedback(data, reply) }
                    MSG_RADIO_GET_LIKES -> launchGuarded(reply) { handleGetLikes(reply) }
                    MSG_RADIO_CLEAR_CACHE -> launchGuarded(reply) { handleClearCache(reply) }
                }
            }
        })
    }

    private fun launchGuarded(reply: Messenger, block: suspend () -> Unit): Job = scope.launch {
        try {
            block()
        } catch (e: CancellationException) {
            sendErr(reply, "Request replaced")
            throw e
        } catch (t: Throwable) {
            sendErr(reply, "${t.javaClass.simpleName}: ${t.message?.take(90) ?: "internal error"}")
        }
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        activeNextJob?.cancel()
        preloadJob?.cancel()
        RadioMediaResolver.cancelActiveDownload()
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

    private fun sendErr(reply: Messenger, error: String) {
        sendMsg(reply, MSG_RESULT, Bundle().apply { putBoolean("ok", false); putString("error", error) })
    }

    private fun sendProgress(reply: Messenger, note: String) {
        sendMsg(reply, MSG_PROGRESS, Bundle().apply { putString("note", note) })
    }

    private fun handlePing(reply: Messenger) {
        val (likes, _) = RadioPluginStore.counts()
        val (_, files) = RadioMediaResolver.cacheStats(this)
        val ver = RadioMediaResolver.ytDlpVersion(this)
        sendMsg(reply, MSG_RESULT, Bundle().apply {
            putBoolean("ok", true)
            putString("info", "Discovery Radio v1.1.10 (yt-dlp $ver) · likes=$likes · cached=$files")
        })
    }

    private suspend fun handleResolveAudio(b: Bundle, reply: Messenger) {
        val hit = withTimeoutOrNull(25_000L) {
            RadioMediaResolver.resolveFirstStream(
                ctx = this@DiscoveryRadioService,
                artist = b.getString("artist").orEmpty(),
                title = b.getString("title").orEmpty(),
                videoId = b.getString("videoId").orEmpty(),
                quality = b.getString("audioQuality").orEmpty().ifBlank { "high" }
            )
        }
        sendMsg(reply, MSG_RESULT, Bundle().apply {
            putBoolean("ok", hit != null)
            if (hit != null) {
                putString("streamUrl", hit.url); putString("mime", hit.mime)
                putString("ua", hit.ua); putString("videoId", hit.videoId)
            } else putString("error", "No playable stream found")
        })
    }

    private suspend fun handleNextTrack(b: Bundle, reply: Messenger) {
        val caller = safeCaller(b)
        val isEn = b.getBoolean("isEn", true)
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

        val diag = Collections.synchronizedList(ArrayList<String>(8))
        val stage = AtomicReference("start")
        val waveSeedKey = "${seedArtist.trim()}::${seedTitle.trim()}::${moodPrompt.trim()}::$quality".lowercase(Locale.ROOT)
        val resultDeferred = CompletableDeferred<PreparedRadioTrack?>()

        val workerJob = scope.launch {
            val res = runCatching {
                val hitPreloaded = synchronized(queueLock) {
                    if (clearQueue) {
                        preloadedNext = null; candidateQueue.clear(); lastWaveSeedKey = ""
                    }
                    val ready = preloadedNext
                    if (ready != null && preloadedSeedKey == waveSeedKey && ready.audioFile.exists() && ready.audioFile.length() > 64_000L) {
                        val rk = RadioPluginStore.normKey(ready.artist, ready.title)
                        preloadedNext = null
                        if (rk !in excludeKeys && !RadioPluginStore.isBlockedKey(rk)) ready else null
                    } else {
                        preloadedNext = null; null
                    }
                }
                if (hitPreloaded != null) return@runCatching hitPreloaded

                val needWave = synchronized(queueLock) {
                    candidateQueue.size < 3 || (waveSeedKey != lastWaveSeedKey && candidateQueue.size < 6)
                }
                if (needWave) {
                    stage.set("wave")
                    sendProgress(reply, if (isEn) "Tuning wave..." else "Подбираю волну...")
                    val fresh = RadioWaveCurator.buildWave(
                        http = RadioMediaResolver.metaHttp,
                        seedArtist = seedArtist, seedTitle = seedTitle, seedGenre = seedGenre,
                        moodPrompt = moodPrompt, extraSeedsJson = extraSeedsJson,
                        aiCandidatesJson = aiCandsJson, excludeKeys = excludeKeys
                    )
                    if (fresh.isEmpty()) diag.add("wave=0")
                    synchronized(queueLock) {
                        lastWaveSeedKey = waveSeedKey
                        val queuedKeys = candidateQueue.mapTo(HashSet()) { RadioPluginStore.normKey(it.artist, it.title) }
                        fresh.forEach { c ->
                            val k = RadioPluginStore.normKey(c.artist, c.title)
                            if (k.isNotEmpty() && queuedKeys.add(k)) candidateQueue.addLast(c)
                        }
                    }
                }

                var built: PreparedRadioTrack? = null
                var tries = 0
                while (tries < 3 && built == null) {
                    currentCoroutineContext().ensureActive()
                    val cand = synchronized(queueLock) {
                        if (candidateQueue.isEmpty()) null else candidateQueue.removeFirst()
                    } ?: break
                    val k = RadioPluginStore.normKey(cand.artist, cand.title)
                    if (k.isEmpty() || k in excludeKeys || RadioPluginStore.isBlockedKey(k)) continue
                    tries++
                    stage.set("prep:${cand.artist.take(12)}")
                    sendProgress(reply, (if (isEn) "Loading: " else "Загружаю: ") + "${cand.artist} — ${cand.title}")
                    built = RadioMediaResolver.prepareTrack(this@DiscoveryRadioService, cand, quality, diag) { st ->
                        stage.set(st)
                    }
                }
                built
            }.onFailure {
                if (it !is CancellationException) diag.add("err:${it.javaClass.simpleName.take(16)}")
            }.getOrNull()
            resultDeferred.complete(res)
        }

        val prepared = try {
            withTimeoutOrNull(80_000L) { resultDeferred.await() }
        } finally {
            if (workerJob.isActive) {
                workerJob.cancel()
                RadioMediaResolver.cancelActiveDownload()
            }
        }

        if (prepared == null) {
            val stNow = stage.get()
            val detail = diag.distinct().takeLast(3).joinToString(", ").ifBlank { "watchdog-80s@$stNow" }
            val msg = if (isEn) "Couldn't load track ($detail)" else "Не удалось загрузить трек ($detail)"
            sendErr(reply, msg)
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
            putString("artist", prepared.artist); putString("title", prepared.title)
            putString("album", prepared.album); putLong("durationMs", prepared.durationMs)
            putString("videoId", prepared.videoId); putString("artworkUrl", prepared.artworkUrl)
            putString("sourceLabel", prepared.sourceLabel); putString("audioUri", audioUri.toString())
            putString("audioExt", prepared.audioExt)
            if (artUri != null) putString("artUri", artUri.toString())
            putString("lrcText", prepared.lrcText)
        })

        scheduleBackgroundPreload(waveSeedKey, quality, excludeKeys)
    }

    private fun scheduleBackgroundPreload(seedKey: String, quality: String, excludeKeys: Set<String>) {
        if (preloadJob?.isActive == true || preloadedNext != null) return
        preloadJob = scope.launch {
            delay(2_500L)
            val nextCand = synchronized(queueLock) {
                if (preloadedNext != null || candidateQueue.isEmpty()) return@synchronized null
                val found = candidateQueue.firstOrNull { c ->
                    val k = RadioPluginStore.normKey(c.artist, c.title)
                    k.isNotEmpty() && k !in excludeKeys && !RadioPluginStore.isBlockedKey(k)
                }
                if (found != null) candidateQueue.remove(found)
                found
            } ?: return@launch
            val ready = withTimeoutOrNull(80_000L) {
                runCatching { RadioMediaResolver.prepareTrack(this@DiscoveryRadioService, nextCand, quality, ArrayList()) }.getOrNull()
            }
            if (ready != null) {
                synchronized(queueLock) { preloadedSeedKey = seedKey; preloadedNext = ready }
            }
        }
    }

    private fun handleFeedback(b: Bundle, reply: Messenger) {
        val action = b.getString("action").orEmpty()
        val artist = b.getString("artist").orEmpty()
        val title = b.getString("title").orEmpty()
        val counts = when (action) {
            "like" -> RadioPluginStore.addLike(this, artist, title, b.getString("album").orEmpty(), b.getLong("durationMs", 0L), b.getString("videoId").orEmpty(), b.getString("artworkUrl").orEmpty())
            "unlike" -> RadioPluginStore.removeLike(this, artist, title)
            "dislike" -> {
                val badArt = RadioPluginStore.primaryArtistLow(artist)
                synchronized(queueLock) {
                    if (badArt.isNotEmpty()) candidateQueue.removeAll { RadioPluginStore.primaryArtistLow(it.artist) == badArt }
                    preloadedNext?.let { if (RadioPluginStore.primaryArtistLow(it.artist) == badArt) preloadedNext = null }
                }
                RadioPluginStore.addDislike(this, artist, title)
            }
            "early_skip" -> RadioPluginStore.recordEarlySkip(this, artist, title)
            "clear_dislikes" -> RadioPluginStore.clearDislikes(this)
            "clear_queue" -> {
                preloadJob?.cancel()
                synchronized(queueLock) { preloadedNext = null; candidateQueue.clear(); lastWaveSeedKey = "" }
                RadioPluginStore.counts()
            }
            else -> RadioPluginStore.counts()
        }
        sendMsg(reply, MSG_RESULT, Bundle().apply {
            putBoolean("ok", true); putInt("likedCount", counts.first); putInt("dislikedCount", counts.second)
        })
    }

    private fun handleGetLikes(reply: Messenger) {
        val json = RadioPluginStore.exportLikesJson(this)
        val (_, disCnt) = RadioPluginStore.counts()
        val (bytes, files) = RadioMediaResolver.cacheStats(this)
        sendMsg(reply, MSG_RESULT, Bundle().apply {
            putBoolean("ok", true); putString("likesJson", json)
            putInt("dislikedCount", disCnt); putLong("cacheBytes", bytes); putInt("cacheFiles", files)
        })
    }

    private fun handleClearCache(reply: Messenger) {
        preloadJob?.cancel()
        synchronized(queueLock) { preloadedNext = null }
        RadioMediaResolver.clearCache(this)
        sendMsg(reply, MSG_RESULT, Bundle().apply { putBoolean("ok", true) })
    }
}

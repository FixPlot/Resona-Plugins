package com.aidj.plugin.radio

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request as NpRequest
import org.schabi.newpipe.extractor.downloader.Response as NpResponse
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

data class StreamCandidate(
    val url: String,
    val mime: String,
    val ua: String,
    val videoId: String,
    val sourceLabel: String
)

object RadioMediaResolver {
    const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"

    private const val MAX_CACHE_BYTES = 120L * 1024L * 1024L

    private val BAD_WORDS = listOf(
        "live", "concert", "karaoke", "cover", "sped up", "slowed",
        "nightcore", "1 hour", "10 hours", "full album", "reaction",
        "tutorial", "piano cover", "guitar cover", "8d audio", "bass boosted"
    )

    val metaHttp: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(16, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val npInited = AtomicBoolean(false)
    private val npLock = Any()

    fun ensureNewPipeInit() {
        if (npInited.get()) return
        synchronized(npLock) {
            if (npInited.get()) return
            NewPipe.init(OkHttpNewPipeDownloader(metaHttp))
            npInited.set(true)
        }
    }

    fun cacheRoot(ctx: Context): File = File(ctx.applicationContext.cacheDir, "radio_cache").apply { mkdirs() }
    fun audioDir(ctx: Context): File = File(cacheRoot(ctx), "audio").apply { mkdirs() }
    fun artDir(ctx: Context): File = File(cacheRoot(ctx), "art").apply { mkdirs() }

    fun cacheStats(ctx: Context): Pair<Long, Int> {
        val aFiles = audioDir(ctx).listFiles { f -> f.isFile && !f.name.endsWith(".tmp") } ?: emptyArray()
        val cFiles = artDir(ctx).listFiles { f -> f.isFile && !f.name.endsWith(".tmp") } ?: emptyArray()
        val bytes = aFiles.sumOf { it.length() } + cFiles.sumOf { it.length() }
        return bytes to aFiles.size
    }

    fun clearCache(ctx: Context) {
        audioDir(ctx).listFiles()?.forEach { runCatching { it.delete() } }
        artDir(ctx).listFiles()?.forEach { runCatching { it.delete() } }
    }

    fun trimCache(ctx: Context, protectPrefix: String = "") {
        val files = (audioDir(ctx).listFiles()?.toList().orEmpty() + artDir(ctx).listFiles()?.toList().orEmpty())
            .filter { it.isFile && !it.name.endsWith(".tmp") }
            .sortedByDescending { it.lastModified() }
        var acc = 0L
        for (f in files) {
            val sz = f.length()
            if ((protectPrefix.isNotEmpty() && f.name.startsWith(protectPrefix)) || acc + sz <= MAX_CACHE_BYTES) {
                acc += sz
            } else {
                runCatching { f.delete() }
            }
        }
    }

    private fun stableToken(artist: String, title: String): String {
        val k = RadioPluginStore.normKey(artist, title)
        var h = -3750763034362895579L
        for (c in k) { h = h xor c.code.toLong(); h *= 1099511628211L }
        return abs(h % 900_000_000L + 100_000L).toString()
    }

    suspend fun resolveFirstStream(artist: String, title: String, album: String, durationMs: Long, videoId: String, quality: String): StreamCandidate? {
        val cand = RadioCandidate(artist, title, album, "", durationMs, videoId)
        return resolveStreamCandidates(cand, quality, ArrayList()).firstOrNull()
    }

    suspend fun prepareTrack(ctx: Context, rawCand: RadioCandidate, quality: String, diag: MutableList<String>): PreparedRadioTrack? {
        val app = ctx.applicationContext
        val cand = withTimeoutOrNull(4_500L) { RadioWaveCurator.enrichWithItunes(metaHttp, rawCand) } ?: rawCand
        val token = stableToken(cand.artist, cand.title)
        val aDir = audioDir(app)

        var chosenFile = listOf("m4a", "webm", "ogg", "mp3").map { File(aDir, "trk_${token}.$it") }
            .firstOrNull { it.exists() && it.length() > 96_000L }
        var chosenExt = chosenFile?.extension ?: "m4a"
        var chosenVid = cand.ytVideoId
        var chosenSrc = "cache"

        if (chosenFile == null) {
            val streams = resolveStreamCandidates(cand, quality, diag)
            if (streams.isEmpty()) diag.add("no-streams")
            for (sc in streams) {
                currentCoroutineContext().ensureActive()
                val ext = extForMime(sc.mime)
                val outF = File(aDir, "trk_${token}.$ext")
                val ok = withTimeoutOrNull(18_000L) { downloadStream(sc.url, sc.ua, outF) } == true
                if (ok) {
                    chosenFile = outF
                    chosenExt = ext
                    if (sc.videoId.length == 11) chosenVid = sc.videoId
                    chosenSrc = sc.sourceLabel
                    break
                } else {
                    diag.add("dl-fail:${sc.sourceLabel}")
                }
            }
        }
        val audioFile = chosenFile ?: return null

        val artUrl = cand.artworkUrl.ifBlank {
            if (chosenVid.length == 11) "https://i.ytimg.com/vi/$chosenVid/hqdefault.jpg" else ""
        }
        val (artFile, lrc) = coroutineScope {
            val artDef = async {
                withTimeoutOrNull(4_500L) {
                    File(artDir(app), "art_${token}.jpg").let { f ->
                        if (f.exists() && f.length() > 512L) f
                        else if (artUrl.startsWith("http") && downloadBytes(artUrl, f, 4_000_000)) f
                        else null
                    }
                }
            }
            val lrcDef = async { withTimeoutOrNull(4_500L) { fetchLyrics(cand.artist, cand.title) }.orEmpty() }
            artDef.await() to lrcDef.await()
        }

        trimCache(app, protectPrefix = "trk_${token}")
        return PreparedRadioTrack(
            artist = cand.artist,
            title = cand.title,
            album = cand.album,
            durationMs = cand.durationMs,
            videoId = chosenVid,
            artworkUrl = artUrl,
            sourceLabel = chosenSrc,
            audioFile = audioFile,
            audioExt = chosenExt,
            artFile = artFile,
            lrcText = lrc
        )
    }

    private suspend fun resolveStreamCandidates(cand: RadioCandidate, quality: String, diag: MutableList<String>): List<StreamCandidate> {
        ensureNewPipeInit()
        val out = ArrayList<StreamCandidate>(6)
        val yt = ServiceList.YouTube

        // 1. Direct videoId (fastest, exact Art Track from YT Music Automix)
        if (cand.ytVideoId.length == 11) {
            runCatching {
                val ext = yt.getStreamExtractor("https://www.youtube.com/watch?v=${cand.ytVideoId}")
                ext.fetchPage()
                if (isAcceptable(ext.name.orEmpty(), ext.length, cand)) {
                    out.addAll(pickOrderedStreams(ext.audioStreams, quality, "yt-direct", cand.ytVideoId))
                }
            }.onFailure { diag.add("yt-id:${it.javaClass.simpleName.take(18)}") }
            if (out.isNotEmpty()) return out
        }

        // 2. YouTube Music Songs search + YouTube fallback (Topic uploaders prioritized)
        val qText = "${cand.artist.substringBefore(',').trim()} - ${cand.title}"
        val items = LinkedHashMap<String, StreamInfoItem>()
        runCatching {
            val se = yt.getSearchExtractor(qText, listOf("music_songs"), "")
            se.fetchPage()
            for (it in se.initialPage.items) if (it is StreamInfoItem && it.url.isNotBlank()) { items.putIfAbsent(it.url, it); if (items.size >= 5) break }
        }
        if (items.size < 2) {
            runCatching {
                val se = yt.getSearchExtractor("$qText audio")
                se.fetchPage()
                for (it in se.initialPage.items) if (it is StreamInfoItem && it.url.isNotBlank()) { items.putIfAbsent(it.url, it); if (items.size >= 7) break }
            }
        }
        val rankedYt = items.values
            .filter { isAcceptable(it.name.orEmpty(), it.duration, cand) && titleMatches(it.name.orEmpty(), it.uploaderName.orEmpty(), cand) }
            .sortedByDescending { if (it.uploaderName.orEmpty().endsWith("- Topic", true)) 2 else 0 }

        for (item in rankedYt.take(2)) {
            currentCoroutineContext().ensureActive()
            runCatching {
                val ext = yt.getStreamExtractor(item.url)
                ext.fetchPage()
                if (isAcceptable(ext.name.orEmpty(), ext.length, cand)) {
                    out.addAll(pickOrderedStreams(ext.audioStreams, quality, "yt-music", ext.id.orEmpty()))
                }
            }
            if (out.isNotEmpty()) return out
        }

        // 3. SoundCloud fallback via NewPipe
        runCatching {
            val sc = ServiceList.SoundCloud
            val se = sc.getSearchExtractor("${cand.artist.substringBefore(',').trim()} ${cand.title}")
            se.fetchPage()
            for (item in se.initialPage.items) {
                currentCoroutineContext().ensureActive()
                if (item !is StreamInfoItem || item.url.isBlank()) continue
                if (!isAcceptable(item.name.orEmpty(), item.duration, cand) || !titleMatches(item.name.orEmpty(), item.uploaderName.orEmpty(), cand)) continue
                val ext = sc.getStreamExtractor(item.url)
                ext.fetchPage()
                out.addAll(pickOrderedStreams(ext.audioStreams, quality, "soundcloud", ""))
                if (out.isNotEmpty()) return out
            }
        }

        // 4. Audius fallback
        runCatching {
            val q = URLEncoder.encode("${cand.artist.substringBefore(',').trim()} ${cand.title}", "UTF-8")
            val req = Request.Builder().url("https://api.audius.co/v1/tracks/search?query=$q&app_name=Resona").header("User-Agent", "ResonaRadio/1.0").build()
            val body = metaHttp.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.string() else null } ?: return@runCatching
            val arr = JSONObject(body).optJSONArray("data") ?: return@runCatching
            val wantT = RadioPluginStore.normKey("", cand.title)
            for (i in 0 until minOf(5, arr.length())) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id"); val dur = o.optLong("duration", 0L)
                if (id.isBlank() || dur !in 60..540) continue
                val nt = RadioPluginStore.normKey("", o.optString("title"))
                if (nt.contains(wantT) || wantT.contains(nt)) {
                    out.add(StreamCandidate("https://api.audius.co/v1/tracks/$id/stream?app_name=Resona", "audio/mpeg", "ResonaRadio/1.0", "", "audius"))
                    break
                }
            }
        }
        return out
    }

    private fun pickOrderedStreams(streams: List<AudioStream>, quality: String, src: String, vid: String): List<StreamCandidate> {
        val targetBr = when (quality.lowercase(Locale.US)) {
            "saver" -> 68
            "balanced" -> 128
            else -> 192
        }
        return streams.mapNotNull { st ->
            if (!st.isUrl) return@mapNotNull null
            val url = st.content?.trim().orEmpty()
            if (url.isEmpty() || ".m3u8" in url.lowercase(Locale.US)) return@mapNotNull null
            val mime = st.format?.mimeType?.lowercase(Locale.US).orEmpty().ifBlank { "audio/mp4" }
            val br = st.averageBitrate.coerceAtLeast(32)
            val formatBonus = when {
                quality == "saver" && "webm" in mime -> 22
                "mp4" in mime || st.format?.suffix == "m4a" -> 18
                "webm" in mime || st.format?.suffix == "webm" -> 15
                else -> 4
            }
            val score = formatBonus - abs(br - targetBr) * 0.25f
            score to StreamCandidate(url, mime, BROWSER_UA, vid, src)
        }.sortedByDescending { it.first }.take(3).map { it.second }
    }

    private fun isAcceptable(itemTitle: String, lenSec: Long, c: RadioCandidate): Boolean {
        if (lenSec in 1..55 || lenSec > 600) return false
        val wantSec = c.durationMs / 1000L
        if (wantSec > 60 && lenSec > 0 && abs(lenSec - wantSec) > 65) return false
        val low = itemTitle.lowercase(Locale.ROOT)
        val allow = "${c.title} ${c.album}".lowercase(Locale.ROOT)
        return BAD_WORDS.none { bw -> bw in low && bw !in allow }
    }

    private fun titleMatches(itemTitle: String, uploader: String, c: RadioCandidate): Boolean {
        val found = RadioPluginStore.normKey(uploader, itemTitle)
        val wantT = RadioPluginStore.normKey("", c.title)
        val wantA = RadioPluginStore.normKey(c.artist.substringBefore(',').trim(), "")
        if (wantT.length >= 4 && wantT in found) return true
        val words = c.title.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 3 }
        val hits = words.count { it in itemTitle.lowercase(Locale.ROOT) }
        return words.isNotEmpty() && hits * 2 >= words.size && (hits >= 2 || (wantA.length >= 3 && wantA in found))
    }

    private fun extForMime(mime: String): String = when {
        "mp4" in mime || "m4a" in mime -> "m4a"
        "webm" in mime -> "webm"
        "ogg" in mime || "opus" in mime -> "ogg"
        else -> "mp3"
    }

    private suspend fun downloadStream(url: String, ua: String, outFile: File): Boolean {
        val tmp = File(outFile.parentFile, "${outFile.name}.tmp")
        return try {
            val req = Request.Builder().url(url).header("User-Agent", ua).header("Accept", "*/*").build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return false
                val body = resp.body ?: return false
                val exp = body.contentLength()
                if (exp > 28_000_000L) return false
                var tot = 0L; val buf = ByteArray(32768)
                body.byteStream().use { ins ->
                    FileOutputStream(tmp).use { fos ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = ins.read(buf); if (n <= 0) break
                            tot += n; if (tot > 28_000_000L) { tmp.delete(); return false }
                            fos.write(buf, 0, n)
                        }
                    }
                }
                if (tot < 96_000L || (exp > 0L && tot < exp)) { tmp.delete(); return false }
            }
            if (!tmp.renameTo(outFile)) { tmp.copyTo(outFile, overwrite = true); tmp.delete() }
            outFile.setLastModified(System.currentTimeMillis())
            true
        } catch (e: CancellationException) { runCatching { tmp.delete() }; throw e }
        catch (_: Exception) { runCatching { tmp.delete() }; false }
    }

    private fun downloadBytes(url: String, outFile: File, maxBytes: Int): Boolean = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", BROWSER_UA).build()
        metaHttp.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return false
            val b = r.body?.bytes() ?: return false
            if (b.size in 512..maxBytes) { outFile.writeBytes(b); true } else false
        }
    }.getOrDefault(false)

    private fun fetchLyrics(artist: String, title: String): String = runCatching {
        val primary = artist.substringBefore(',').trim()
        fun get(u: String): String? = metaHttp.newCall(Request.Builder().url(u).header("User-Agent", "ResonaRadio/1.0").build())
            .execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
        val body = get("https://lrclib.net/api/get?artist_name=${URLEncoder.encode(primary, "UTF-8")}&track_name=${URLEncoder.encode(title, "UTF-8")}")
            ?: get("https://lrclib.net/api/search?q=${URLEncoder.encode("$title $primary", "UTF-8")}") ?: return ""
        if (body.trimStart().startsWith("[")) {
            val arr = JSONArray(body); var plain = ""
            val wantA = RadioPluginStore.normKey(primary, ""); val wantT = RadioPluginStore.normKey("", title)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optBoolean("instrumental", false)) continue
                val gA = RadioPluginStore.normKey(o.optString("artistName"), "")
                val gT = RadioPluginStore.normKey("", o.optString("trackName"))
                if (wantA.length >= 3 && gA.isNotEmpty() && !gA.contains(wantA) && !wantA.contains(gA)) continue
                if (wantT.length >= 4 && gT.isNotEmpty() && !gT.contains(wantT) && !wantT.contains(gT)) continue
                val sy = o.optString("syncedLyrics").trim()
                if (sy.contains("[")) return sy
                if (plain.isEmpty()) plain = o.optString("plainLyrics").trim()
            }
            plain
        } else {
            val o = JSONObject(body)
            o.optString("syncedLyrics").trim().ifEmpty { o.optString("plainLyrics").trim() }
        }
    }.getOrDefault("")

    private class OkHttpNewPipeDownloader(private val client: OkHttpClient) : Downloader() {
        override fun execute(request: NpRequest): NpResponse {
            val method = request.httpMethod()
            val url = request.url()
            val headers = request.headers()
            val data = request.dataToSend()
            val ct = headers.entries.firstOrNull { it.key.equals("Content-Type", true) }?.value?.firstOrNull()
            val body = when {
                data != null -> data.toRequestBody(ct?.toMediaTypeOrNull())
                method.equals("POST", true) || method.equals("PUT", true) || method.equals("PATCH", true) -> ByteArray(0).toRequestBody(ct?.toMediaTypeOrNull())
                else -> null
            }
            val rb = Request.Builder().url(url).method(method, body)
            var hasUa = false
            for ((k, vals) in headers) {
                if (k.equals("User-Agent", true)) hasUa = true
                rb.removeHeader(k)
                for (v in vals) rb.addHeader(k, v)
            }
            if (!hasUa) rb.header("User-Agent", BROWSER_UA)
            client.newCall(rb.build()).execute().use { resp ->
                if (resp.code == 429) throw ReCaptchaException("reCaptcha requested", url)
                return NpResponse(resp.code, resp.message, resp.headers.toMultimap(), resp.body?.string().orEmpty(), resp.request.url.toString())
            }
        }
    }
}

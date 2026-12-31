package com.aidj.plugin.radio

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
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

    private const val MAX_CACHE_BYTES = 140L * 1024L * 1024L
    private val procCounter = AtomicLong(1L)
    private val activeProcId = AtomicReference<String?>(null)
    @Volatile private var cachedProxy: String = ""

    fun loadProxy(ctx: Context): String {
        val v = ctx.applicationContext.getSharedPreferences("resona_radio_prefs", Context.MODE_PRIVATE)
            .getString("proxy_url", "").orEmpty().trim()
        cachedProxy = v
        return v
    }

    fun setProxy(ctx: Context, raw: String) {
        val v = raw.trim()
        cachedProxy = v
        ctx.applicationContext.getSharedPreferences("resona_radio_prefs", Context.MODE_PRIVATE)
            .edit().putString("proxy_url", v).apply()
    }

    private fun parseProxy(raw: String): java.net.Proxy? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        val uri = runCatching { java.net.URI(if ("://" in s) s else "http://$s") }.getOrNull() ?: return null
        val host = uri.host ?: return null
        val port = if (uri.port > 0) uri.port else return null
        val type = if (uri.scheme.orEmpty().startsWith("socks", ignoreCase = true))
            java.net.Proxy.Type.SOCKS else java.net.Proxy.Type.HTTP
        return java.net.Proxy(type, java.net.InetSocketAddress.createUnresolved(host, port))
    }

    private val dynamicProxySelector = object : java.net.ProxySelector() {
        override fun select(uri: java.net.URI?): List<java.net.Proxy> {
            val p = parseProxy(cachedProxy)
            if (p != null) return listOf(p)
            return runCatching { java.net.ProxySelector.getDefault()?.select(uri) }.getOrNull()
                ?.takeIf { it.isNotEmpty() } ?: listOf(java.net.Proxy.NO_PROXY)
        }
        override fun connectFailed(uri: java.net.URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) {}
    }

    fun quickNetCheck(ctx: Context): String {
        loadProxy(ctx)
        val geo = runCatching {
            metaHttp.newCall(Request.Builder().url("https://api.country.is/").header("User-Agent", BROWSER_UA).build())
                .execute().use { r -> if (r.isSuccessful) r.body?.string().orEmpty().take(60) else "HTTP ${r.code}" }
        }.getOrElse { "${it.javaClass.simpleName}: ${it.message?.take(36)}" }
        val yt = runCatching {
            metaHttp.newCall(Request.Builder().url("https://www.youtube.com/generate_204").header("User-Agent", BROWSER_UA).build())
                .execute().use { r -> "HTTP ${r.code}" }
        }.getOrElse { "${it.javaClass.simpleName}: ${it.message?.take(180)}" }
        return "net: $geo | yt=$yt"
    }

    val metaHttp: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .proxySelector(dynamicProxySelector)
            .followRedirects(true)
            .build()
    }

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(16, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .proxySelector(dynamicProxySelector)
            .followRedirects(true)
            .build()
    }

    private val ytdlInited = AtomicBoolean(false)
    private val ytdlLock = Any()

    fun ensureInit(ctx: Context) {
        loadProxy(ctx)
        if (ytdlInited.get()) return
        synchronized(ytdlLock) {
            if (ytdlInited.get()) return
            YoutubeDL.getInstance().init(ctx.applicationContext)
            ytdlInited.set(true)
        }
    }

    fun cancelActiveDownload() {
        activeProcId.getAndSet(null)?.let { id ->
            runCatching { YoutubeDL.getInstance().destroyProcessById(id) }
        }
    }

    fun ytDlpVersion(ctx: Context): String = runCatching {
        ensureInit(ctx)
        YoutubeDL.getInstance().version(ctx.applicationContext).orEmpty().ifBlank { "bundled" }
    }.getOrDefault("not initialized")

    fun updateYtDlp(ctx: Context): String {
        ensureInit(ctx)
        val status = YoutubeDL.getInstance().updateYoutubeDL(ctx.applicationContext, YoutubeDL.UpdateChannel.NIGHTLY)
        return status?.name ?: "OK"
    }

    fun cacheRoot(ctx: Context): File = File(ctx.applicationContext.cacheDir, "radio_cache").apply { mkdirs() }
    fun audioDir(ctx: Context): File = File(cacheRoot(ctx), "audio").apply { mkdirs() }
    fun artDir(ctx: Context): File = File(cacheRoot(ctx), "art").apply { mkdirs() }

    fun cacheStats(ctx: Context): Pair<Long, Int> {
        val aFiles = audioDir(ctx).listFiles { f -> f.isFile && !f.name.endsWith(".tmp") && !f.name.endsWith(".part") } ?: emptyArray()
        val cFiles = artDir(ctx).listFiles { f -> f.isFile && !f.name.endsWith(".tmp") } ?: emptyArray()
        return (aFiles.sumOf { it.length() } + cFiles.sumOf { it.length() }) to aFiles.size
    }

    fun clearCache(ctx: Context) {
        audioDir(ctx).listFiles()?.forEach { runCatching { it.delete() } }
        artDir(ctx).listFiles()?.forEach { runCatching { it.delete() } }
    }

    fun trimCache(ctx: Context, protectPrefix: String = "") {
        val files = (audioDir(ctx).listFiles()?.toList().orEmpty() + artDir(ctx).listFiles()?.toList().orEmpty())
            .filter { it.isFile && !it.name.endsWith(".tmp") && !it.name.endsWith(".part") }
            .sortedByDescending { it.lastModified() }
        var acc = 0L
        for (f in files) {
            val sz = f.length()
            if ((protectPrefix.isNotEmpty() && f.name.startsWith(protectPrefix)) || acc + sz <= MAX_CACHE_BYTES) acc += sz
            else runCatching { f.delete() }
        }
    }

    private fun stableToken(artist: String, title: String): String {
        val k = RadioPluginStore.normKey(artist, title)
        var h = -3750763034362895579L
        for (c in k) { h = h xor c.code.toLong(); h *= 1099511628211L }
        return abs(h % 900_000_000L + 100_000L).toString()
    }

    private fun formatSelector(quality: String): String = when (quality.lowercase(Locale.US)) {
        "saver" -> "bestaudio[abr<=80]/worstaudio/bestaudio"
        "balanced" -> "bestaudio[abr<=140][ext=m4a]/bestaudio[abr<=140]/bestaudio"
        else -> "bestaudio[ext=m4a]/bestaudio[ext=webm]/bestaudio"
    }

    private fun findCachedAudio(dir: File, token: String): File? {
        val prefix = "trk_${token}."
        return dir.listFiles { f ->
            f.isFile && f.name.startsWith(prefix) &&
                !f.name.endsWith(".tmp") && !f.name.endsWith(".part") && f.length() > 64_000L
        }?.maxByOrNull { it.lastModified() }
    }

    suspend fun resolveFirstStream(ctx: Context, artist: String, title: String, videoId: String, quality: String): StreamCandidate? {
        ensureInit(ctx)
        val target = if (videoId.length == 11) "https://www.youtube.com/watch?v=$videoId"
        else "ytsearch1:${artist.substringBefore(',').trim()} - $title official audio"
        val procId = "radio_url_${procCounter.incrementAndGet()}"
        val req = YoutubeDLRequest(target).apply {
            addOption("-f", formatSelector(quality))
            addOption("-g")
            addOption("--no-playlist")
            addOption("--force-ipv4")
            addOption("--no-check-certificates")
            addOption("--no-warnings")
            addOption("--newline")
            addOption("--socket-timeout", "8")
            if (cachedProxy.isNotBlank()) addOption("--proxy", cachedProxy)
        }
        val cancelHook = currentCoroutineContext()[Job]?.invokeOnCompletion {
            if (it is CancellationException) runCatching { YoutubeDL.getInstance().destroyProcessById(procId) }
        }
        return try {
            val resp = YoutubeDL.getInstance().execute(request = req, processId = procId)
            val url = resp.out.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("http") } ?: return null
            val mime = if ("mime=audio%2Fwebm" in url || "mime=audio/webm" in url) "audio/webm" else "audio/mp4"
            StreamCandidate(url, mime, BROWSER_UA, videoId, "yt-dlp")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } finally {
            cancelHook?.dispose()
        }
    }

    suspend fun prepareTrack(
        ctx: Context,
        rawCand: RadioCandidate,
        quality: String,
        diag: MutableList<String>,
        onStage: (String) -> Unit = {}
    ): PreparedRadioTrack? {
        val app = ctx.applicationContext
        loadProxy(app)
        val token = stableToken(rawCand.artist, rawCand.title)
        val aDir = audioDir(app)

        var chosenFile = findCachedAudio(aDir, token)
        var chosenSrc = "cache"

        if (chosenFile == null && rawCand.ytVideoId.length == 11) {
            val fastHit = downloadViaInnerTube(aDir, token, rawCand.ytVideoId, quality, diag, onStage)
            if (fastHit != null) {
                chosenFile = fastHit
                chosenSrc = "innertube"
            }
        }

        if (chosenFile == null) {
            onStage("yt-init")
            ensureInit(app)
            val ytCache = ytdlpCacheDir(app)
            val primaryArt = rawCand.artist.substringBefore(',').trim()
            val strategies = ArrayList<Pair<String, String>>(3)
            if (rawCand.ytVideoId.length == 11) {
                strategies.add("yt-id" to "https://www.youtube.com/watch?v=${rawCand.ytVideoId}")
            } else {
                strategies.add("yt-search" to "ytsearch1:$primaryArt - ${rawCand.title} audio")
            }
            strategies.add("sc-search" to "scsearch1:$primaryArt ${rawCand.title}")

            for ((label, target) in strategies) {
                currentCoroutineContext().ensureActive()
                onStage("yt-dlp:$label")
                val hit = downloadViaYtDlp(aDir, ytCache, token, target, quality, label, isDirectId = (label == "yt-id"), diag = diag, onStage = onStage)
                if (hit != null) {
                    chosenFile = hit
                    chosenSrc = "yt-dlp:$label"
                    break
                }
            }

            if (chosenFile == null) {
                onStage("audius")
                val audiusFile = downloadFromAudius(aDir, token, primaryArt, rawCand.title)
                if (audiusFile != null) {
                    chosenFile = audiusFile
                    chosenSrc = "audius"
                } else {
                    diag.add("audius:miss")
                }
            }
        }

        val audioFile = chosenFile ?: return null
        audioFile.setLastModified(System.currentTimeMillis())
        val ext = audioFile.extension.lowercase(Locale.US).ifBlank { "m4a" }

        onStage("meta+art+lrc")
        val (cand, artFile, lrc) = coroutineScope {
            val artAndMetaDef = async {
                val enriched = if (rawCand.artworkUrl.isNotBlank() && rawCand.durationMs > 0L) rawCand
                else withTimeoutOrNull(2_500L) { RadioWaveCurator.enrichWithItunes(metaHttp, rawCand) } ?: rawCand
                val u = enriched.artworkUrl.ifBlank {
                    if (enriched.ytVideoId.length == 11) "https://i.ytimg.com/vi/${enriched.ytVideoId}/hqdefault.jpg" else ""
                }
                val f = withTimeoutOrNull(3_000L) {
                    File(artDir(app), "art_${token}.jpg").let { file ->
                        if (file.exists() && file.length() > 512L) file
                        else if (u.startsWith("http") && downloadBytes(u, file, 4_000_000)) file
                        else null
                    }
                }
                enriched to f
            }
            val lrcDef = async { withTimeoutOrNull(2_800L) { fetchLyrics(rawCand.artist, rawCand.title) }.orEmpty() }
            val (c, f) = artAndMetaDef.await()
            Triple(c, f, lrcDef.await())
        }
        val artUrl = cand.artworkUrl.ifBlank {
            if (cand.ytVideoId.length == 11) "https://i.ytimg.com/vi/${cand.ytVideoId}/hqdefault.jpg" else ""
        }

        trimCache(app, protectPrefix = "trk_${token}")
        return PreparedRadioTrack(
            artist = cand.artist,
            title = cand.title,
            album = cand.album,
            durationMs = cand.durationMs,
            videoId = cand.ytVideoId,
            artworkUrl = artUrl,
            sourceLabel = chosenSrc,
            audioFile = audioFile,
            audioExt = ext,
            artFile = artFile,
            lrcText = lrc
        )
    }

    private fun ytdlpCacheDir(ctx: Context): File =
        File(ctx.applicationContext.filesDir, "ytdlp_cache").apply { mkdirs() }

    private suspend fun downloadViaInnerTube(
        aDir: File,
        token: String,
        videoId: String,
        quality: String,
        diag: MutableList<String>,
        onStage: (String) -> Unit
    ): File? {
        data class ClientSpec(
            val tag: String,
            val clientName: String,
            val clientVersion: String,
            val clientId: String,
            val ua: String,
            val extra: Map<String, Any>
        )
        val clients = listOf(
            ClientSpec(
                tag = "vr",
                clientName = "ANDROID_VR",
                clientVersion = "1.65.10",
                clientId = "28",
                ua = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                extra = mapOf("deviceMake" to "Oculus", "deviceModel" to "Quest 3", "osName" to "Android", "osVersion" to "12L", "androidSdkVersion" to 32)
            ),
            ClientSpec(
                tag = "ios",
                clientName = "IOS",
                clientVersion = "20.10.4",
                clientId = "5",
                ua = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
                extra = mapOf("deviceMake" to "Apple", "deviceModel" to "iPhone16,2", "osName" to "iPhone", "osVersion" to "18.3.2.22D82")
            )
        )

        val jsonMt = "application/json; charset=utf-8".toMediaType()
        for (cl in clients) {
            currentCoroutineContext().ensureActive()
            onStage("fast:${cl.tag}")
            val clientObj = JSONObject().apply {
                put("clientName", cl.clientName)
                put("clientVersion", cl.clientVersion)
                put("hl", "en")
                put("gl", "US")
                cl.extra.forEach { (k, v) -> put(k, v) }
            }
            val payload = JSONObject().apply {
                put("videoId", videoId)
                put("contentCheckOk", true)
                put("racyCheckOk", true)
                put("context", JSONObject().put("client", clientObj))
            }
            val req = Request.Builder()
                .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
                .header("User-Agent", cl.ua)
                .header("X-YouTube-Client-Name", cl.clientId)
                .header("X-YouTube-Client-Version", cl.clientVersion)
                .header("Origin", "https://www.youtube.com")
                .post(payload.toString().toRequestBody(jsonMt))
                .build()

            val bodyStr = runCatching {
                metaHttp.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) { diag.add("fast-${cl.tag}:HTTP${r.code}"); null }
                    else r.body?.string()
                }
            }.onFailure {
                if (it is CancellationException) throw it
                diag.add("fast-${cl.tag}:${it.javaClass.simpleName.take(16)}")
            }.getOrNull() ?: continue

            val root = runCatching { JSONObject(bodyStr) }.getOrNull() ?: continue
            val pStatus = root.optJSONObject("playabilityStatus")
            val st = pStatus?.optString("status").orEmpty()
            if (st != "OK") {
                val rsn = pStatus?.optString("reason").orEmpty().take(28)
                diag.add("fast-${cl.tag}:$st${if (rsn.isNotEmpty()) ":$rsn" else ""}")
                continue
            }
            val formats = root.optJSONObject("streamingData")?.optJSONArray("adaptiveFormats")
            if (formats == null || formats.length() == 0) {
                diag.add("fast-${cl.tag}:no-fmts")
                continue
            }

            data class Fmt(val url: String, val ext: String, val bitrate: Int, val isM4a: Boolean)
            val cands = ArrayList<Fmt>()
            for (i in 0 until formats.length()) {
                val f = formats.optJSONObject(i) ?: continue
                val mime = f.optString("mimeType").lowercase(Locale.US)
                if (!mime.startsWith("audio/")) continue
                val u = f.optString("url")
                if (!u.startsWith("http")) continue
                val br = f.optInt("bitrate", 0)
                val isM4a = "mp4" in mime || "m4a" in mime
                val ext = if (isM4a) "m4a" else if ("webm" in mime) "webm" else "m4a"
                cands.add(Fmt(u, ext, br, isM4a))
            }
            if (cands.isEmpty()) {
                diag.add("fast-${cl.tag}:cipher-only")
                continue
            }

            val picked = when (quality.lowercase(Locale.US)) {
                "saver" -> cands.filter { it.bitrate in 40_000..90_000 }.minByOrNull { it.bitrate } ?: cands.minByOrNull { it.bitrate }
                "balanced" -> cands.filter { it.isM4a && it.bitrate <= 160_000 }.maxByOrNull { it.bitrate }
                    ?: cands.filter { it.bitrate <= 160_000 }.maxByOrNull { it.bitrate }
                    ?: cands.maxByOrNull { it.bitrate }
                else -> cands.filter { it.isM4a }.maxByOrNull { it.bitrate } ?: cands.maxByOrNull { it.bitrate }
            } ?: continue

            onStage("fast:dl ${picked.ext}")
            val outFile = File(aDir, "trk_${token}.${picked.ext}")
            val tmp = File(aDir, "trk_${token}.${picked.ext}.tmp")
            val ok = runCatching {
                val dlReq = Request.Builder()
                    .url(picked.url)
                    .header("User-Agent", cl.ua)
                    .header("Range", "bytes=0-")
                    .build()
                http.newCall(dlReq).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        diag.add("fast-${cl.tag}-dl:HTTP${resp.code}")
                        return@use false
                    }
                    val b = resp.body ?: return@use false
                    var tot = 0L
                    val buf = ByteArray(65536)
                    b.byteStream().use { ins ->
                        FileOutputStream(tmp).use { fos ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = ins.read(buf)
                                if (n <= 0) break
                                tot += n
                                if (tot > 28_000_000L) { tmp.delete(); return@use false }
                                fos.write(buf, 0, n)
                            }
                        }
                    }
                    tot >= 64_000L
                }
            }.onFailure {
                runCatching { tmp.delete() }
                if (it is CancellationException) throw it
                diag.add("fast-${cl.tag}-dl:${it.javaClass.simpleName.take(16)}")
            }.getOrDefault(false)

            if (ok && tmp.exists()) {
                if (!tmp.renameTo(outFile)) { tmp.copyTo(outFile, overwrite = true); tmp.delete() }
                return outFile
            } else {
                runCatching { tmp.delete() }
            }
        }
        return null
    }

    private suspend fun downloadViaYtDlp(
        aDir: File,
        ytCacheDir: File,
        token: String,
        target: String,
        quality: String,
        label: String,
        isDirectId: Boolean,
        diag: MutableList<String>,
        onStage: (String) -> Unit = {}
    ): File? {
        val procId = "radio_dl_${procCounter.incrementAndGet()}"
        activeProcId.set(procId)
        val outTemplate = File(aDir, "trk_${token}.%(ext)s").absolutePath
        val req = YoutubeDLRequest(target).apply {
            addOption("-f", formatSelector(quality))
            addOption("--no-playlist")
            addOption("--no-mtime")
            addOption("--no-part")
            addOption("--cache-dir", ytCacheDir.absolutePath)
            addOption("--extractor-args", "youtube:skip=hls,dash,translated_subs")
            addOption("--force-ipv4")
            addOption("--no-check-certificates")
            addOption("--no-warnings")
            addOption("--newline")
            addOption("--max-filesize", "28M")
            addOption("--http-chunk-size", "1M")
            addOption("--concurrent-fragments", "4")
            addOption("--socket-timeout", "8")
            addOption("--retries", "1")
            addOption("--extractor-retries", "0")
            addOption("--fragment-retries", "1")
            if (cachedProxy.isNotBlank()) addOption("--proxy", cachedProxy)
            if (!isDirectId) addOption("--match-filter", "duration >= 55 & duration <= 600 & !is_live")
            addOption("-o", outTemplate)
        }
        val cancelHook = currentCoroutineContext()[Job]?.invokeOnCompletion {
            if (it is CancellationException) runCatching { YoutubeDL.getInstance().destroyProcessById(procId) }
        }
        return try {
            var lastPct = -25
            YoutubeDL.getInstance().execute(request = req, processId = procId, callback = { prog, _, _ ->
                val pct = prog.toInt()
                if (pct in 0..100 && pct >= lastPct + 25) {
                    lastPct = pct
                    onStage("dl:$label $pct%")
                }
            })
            findCachedAudio(aDir, token) ?: run {
                diag.add("$label:no-file")
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            findCachedAudio(aDir, token) ?: run {
                val raw = (t.message ?: t.javaClass.simpleName).replace('\n', ' ').trim()
                val errLine = raw.substringAfter("ERROR:", raw).trim().take(180)
                diag.add("$label:$errLine")
                null
            }
        } finally {
            activeProcId.compareAndSet(procId, null)
            cancelHook?.dispose()
        }
    }

    private fun downloadFromAudius(aDir: File, token: String, primaryArtist: String, title: String): File? = runCatching {
        val q = URLEncoder.encode("$primaryArtist $title", "UTF-8")
        val req = Request.Builder().url("https://api.audius.co/v1/tracks/search?query=$q&app_name=Resona").header("User-Agent", "ResonaRadio/1.1").build()
        val body = metaHttp.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.string() else null } ?: return null
        val arr = JSONObject(body).optJSONArray("data") ?: return null
        val wantT = RadioPluginStore.normKey("", title)
        var streamUrl = ""
        for (i in 0 until minOf(5, arr.length())) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id"); val dur = o.optLong("duration", 0L)
            if (id.isBlank() || dur !in 60..540) continue
            val nt = RadioPluginStore.normKey("", o.optString("title"))
            if (nt.contains(wantT) || wantT.contains(nt)) {
                streamUrl = "https://api.audius.co/v1/tracks/$id/stream?app_name=Resona"
                break
            }
        }
        if (streamUrl.isEmpty()) return null
        val outFile = File(aDir, "trk_${token}.mp3")
        val tmp = File(aDir, "trk_${token}.mp3.tmp")
        http.newCall(Request.Builder().url(streamUrl).header("User-Agent", "ResonaRadio/1.1").build()).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val b = resp.body ?: return null
            var tot = 0L; val buf = ByteArray(32768)
            b.byteStream().use { ins ->
                FileOutputStream(tmp).use { fos ->
                    while (true) {
                        val n = ins.read(buf); if (n <= 0) break
                        tot += n; if (tot > 28_000_000L) { tmp.delete(); return null }
                        fos.write(buf, 0, n)
                    }
                }
            }
            if (tot < 64_000L) { tmp.delete(); return null }
        }
        if (!tmp.renameTo(outFile)) { tmp.copyTo(outFile, overwrite = true); tmp.delete() }
        outFile
    }.getOrNull()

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
        fun cleanStr(o: JSONObject, k: String) = if (o.isNull(k)) "" else o.optString(k, "").trim()
        fun get(u: String): String? = metaHttp.newCall(Request.Builder().url(u).header("User-Agent", "ResonaRadio/1.1").build())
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
                val sy = cleanStr(o, "syncedLyrics")
                if (sy.contains("[")) return sy
                if (plain.isEmpty()) plain = cleanStr(o, "plainLyrics")
            }
            plain
        } else {
            val o = JSONObject(body)
            cleanStr(o, "syncedLyrics").ifEmpty { cleanStr(o, "plainLyrics") }
        }
    }.getOrDefault("")
}

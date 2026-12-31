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
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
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

    private const val PREFS = "resona_radio_prefs"
    private const val MAX_CACHE_BYTES = 140L * 1024L * 1024L
    private const val SC_ID_TTL_MS = 24L * 60L * 60L * 1000L

    private val procCounter = AtomicLong(1L)
    private val activeProcId = AtomicReference<String?>(null)
    @Volatile private var cachedProxy: String = ""
    @Volatile private var cachedScClientId: String = ""
    @Volatile private var cachedScClientIdTs: Long = 0L

    private val JUNK_WORDS = listOf(
        "slowed", "sped up", "speed up", "nightcore", "8d", "karaoke",
        "instrumental", "cover", "live", "concert", "remix", "bootleg",
        "mashup", "reverb", "bass boosted", "acapella", "tribute"
    )

    fun loadProxy(ctx: Context): String {
        val v = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("proxy_url", "").orEmpty().trim()
        cachedProxy = v
        return v
    }

    fun setProxy(ctx: Context, raw: String) {
        val v = raw.trim()
        cachedProxy = v
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("proxy_url", v).apply()
    }

    private fun parseProxy(raw: String): Proxy? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        val uri = runCatching { URI(if ("://" in s) s else "http://$s") }.getOrNull() ?: return null
        val host = uri.host ?: return null
        val port = if (uri.port > 0) uri.port else return null
        val type = if (uri.scheme.orEmpty().startsWith("socks", ignoreCase = true)) Proxy.Type.SOCKS else Proxy.Type.HTTP
        return Proxy(type, InetSocketAddress.createUnresolved(host, port))
    }

    private val dynamicProxySelector = object : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> {
            val p = parseProxy(cachedProxy)
            if (p != null) return listOf(p)
            return runCatching { ProxySelector.getDefault()?.select(uri) }.getOrNull()
                ?.takeIf { it.isNotEmpty() } ?: listOf(Proxy.NO_PROXY)
        }
        override fun connectFailed(uri: URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) {}
    }

    val metaHttp: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .callTimeout(7, TimeUnit.SECONDS)
            .proxySelector(dynamicProxySelector)
            .followRedirects(true)
            .build()
    }

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(16, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .callTimeout(22, TimeUnit.SECONDS)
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

    fun qjsVersion(ctx: Context): String = runCatching {
        val bin = File(ctx.applicationContext.applicationInfo.nativeLibraryDir, "libqjs.so")
        if (!bin.exists()) return "missing"
        val kb = bin.length() / 1024L
        val proc = ProcessBuilder(bin.absolutePath, "--version").redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText().trim().lineSequence().firstOrNull().orEmpty()
        proc.waitFor(2, TimeUnit.SECONDS)
        if (out.isNotBlank() && !out.startsWith("qjs:") && !out.contains("usage", ignoreCase = true)) {
            "${out.take(28)} (${kb}KB)"
        } else {
            "installed (${kb}KB)"
        }
    }.getOrDefault("unknown")

    fun updateYtDlp(ctx: Context): String {
        ensureInit(ctx)
        val status = YoutubeDL.getInstance().updateYoutubeDL(ctx.applicationContext, YoutubeDL.UpdateChannel.NIGHTLY)
        return status?.name ?: "OK"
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
        }.getOrElse { "${it.javaClass.simpleName}: ${it.message?.take(48)}" }
        return "net: $geo | yt=$yt"
    }

    fun cacheRoot(ctx: Context): File = File(ctx.applicationContext.cacheDir, "radio_cache").apply { mkdirs() }
    fun audioDir(ctx: Context): File = File(cacheRoot(ctx), "audio").apply { mkdirs() }
    fun artDir(ctx: Context): File = File(cacheRoot(ctx), "art").apply { mkdirs() }
    private fun ytdlpCacheDir(ctx: Context): File = File(ctx.applicationContext.filesDir, "ytdlp_cache").apply { mkdirs() }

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
            addOption("--socket-timeout", "8")
            addOption("--cache-dir", ytdlpCacheDir(ctx).absolutePath)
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

        // 1. Fast native SoundCloud API v2 (~2-4s, no Python/JS)
        if (chosenFile == null) {
            val scHit = downloadViaSoundCloudNative(app, aDir, token, rawCand, diag, onStage)
            if (scHit != null) {
                chosenFile = scHit
                chosenSrc = "sc-native"
            }
        }

        // 2. Fast native YouTube InnerTube ANDROID_VR (instant on residential IPs, ~0.3s skip on datacenter VPN)
        if (chosenFile == null && rawCand.ytVideoId.length == 11) {
            val vrHit = downloadViaInnerTubeVr(aDir, token, rawCand.ytVideoId, quality, diag, onStage)
            if (vrHit != null) {
                chosenFile = vrHit
                chosenSrc = "innertube-vr"
            }
        }

        // 3. yt-dlp fallback (accelerated with fresh quickjs-ng + persistent cache)
        if (chosenFile == null) {
            onStage("yt-init")
            ensureInit(app)
            val ytCache = ytdlpCacheDir(app)
            val primaryArt = rawCand.artist.substringBefore(',').trim()
            val strategies = ArrayList<Pair<String, String>>(2)
            if (rawCand.ytVideoId.length == 11) {
                strategies.add("yt-id" to "https://www.youtube.com/watch?v=${rawCand.ytVideoId}")
            } else {
                strategies.add("yt-search" to "ytsearch1:$primaryArt - ${rawCand.title} audio")
            }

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

    // ==================== Fast Native SoundCloud API v2 ====================

    private fun getSoundCloudClientId(ctx: Context, forceRefresh: Boolean = false): String? {
        val now = System.currentTimeMillis()
        if (!forceRefresh && cachedScClientId.length >= 20 && now - cachedScClientIdTs < SC_ID_TTL_MS) {
            return cachedScClientId
        }
        val prefs = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!forceRefresh) {
            val saved = prefs.getString("sc_client_id", "").orEmpty()
            val ts = prefs.getLong("sc_client_id_ts", 0L)
            if (saved.length >= 20 && now - ts < SC_ID_TTL_MS) {
                cachedScClientId = saved
                cachedScClientIdTs = ts
                return saved
            }
        }
        val html = runCatching {
            metaHttp.newCall(Request.Builder().url("https://soundcloud.com/").header("User-Agent", BROWSER_UA).build())
                .execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
        }.getOrNull() ?: return null

        val scriptRx = Regex("""src="(https://a-v2\.sndcdn\.com/assets/[^"]+\.js)"""")
        val idRx = Regex("""client_id\s*[:=]\s*["']([a-zA-Z0-9]{32})["']""")
        val urls = scriptRx.findAll(html).map { it.groupValues[1] }.toList().reversed().take(6)
        for (u in urls) {
            val js = runCatching {
                metaHttp.newCall(Request.Builder().url(u).header("User-Agent", BROWSER_UA).build())
                    .execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
            }.getOrNull() ?: continue
            val m = idRx.find(js)
            if (m != null) {
                val id = m.groupValues[1]
                cachedScClientId = id
                cachedScClientIdTs = now
                prefs.edit().putString("sc_client_id", id).putLong("sc_client_id_ts", now).apply()
                return id
            }
        }
        return null
    }

    private suspend fun downloadViaSoundCloudNative(
        ctx: Context,
        aDir: File,
        token: String,
        cand: RadioCandidate,
        diag: MutableList<String>,
        onStage: (String) -> Unit
    ): File? {
        onStage("sc-native")
        var cid = getSoundCloudClientId(ctx, forceRefresh = false)
        if (cid == null) {
            diag.add("sc:no-cid")
            return null
        }

        val primaryArt = cand.artist.substringBefore(',').trim()
        val q = URLEncoder.encode("$primaryArt ${cand.title}", "UTF-8")

        var searchJson: String? = null
        for (attempt in 0..1) {
            currentCoroutineContext().ensureActive()
            val url = "https://api-v2.soundcloud.com/search/tracks?q=$q&client_id=$cid&limit=8"
            val (code, body) = runCatching {
                metaHttp.newCall(Request.Builder().url(url).header("User-Agent", BROWSER_UA).build()).execute().use { r ->
                    r.code to (if (r.isSuccessful) r.body?.string() else null)
                }
            }.onFailure {
                if (it is CancellationException) throw it
                diag.add("sc-api:${it.javaClass.simpleName.take(16)}")
            }.getOrDefault(0 to null)

            if ((code == 401 || code == 403) && attempt == 0) {
                cid = getSoundCloudClientId(ctx, forceRefresh = true) ?: return null
                continue
            }
            if (body != null) { searchJson = body; break }
            if (code != 0) diag.add("sc-api:HTTP$code")
            return null
        }

        val coll = runCatching { JSONObject(searchJson!!).optJSONArray("collection") }.getOrNull() ?: return null
        val wantTitleLow = cand.title.lowercase(Locale.ROOT)
        val wantT = RadioPluginStore.normKey("", cand.title)
        val wantA = RadioPluginStore.normKey(primaryArt, "")
        val wantTokens = wantT.split(' ').filter { it.length >= 2 }

        data class ScPick(val score: Int, val transcodingUrl: String, val isHls: Boolean)
        var best: ScPick? = null

        for (i in 0 until coll.length()) {
            val item = coll.optJSONObject(i) ?: continue
            val policy = item.optString("policy").uppercase(Locale.US)
            if (policy == "SNIP" || policy == "BLOCK") continue
            val durMs = item.optLong("duration", 0L)
            if (durMs !in 55_000L..600_000L) continue
            if (cand.durationMs > 20_000L && abs(durMs - cand.durationMs) > 25_000L) continue

            val scTitle = item.optString("title").trim()
            val scTitleLow = scTitle.lowercase(Locale.ROOT)
            if (JUNK_WORDS.any { w -> w in scTitleLow && w !in wantTitleLow }) continue

            val scUser = item.optJSONObject("user")?.optString("username").orEmpty().trim()
            val scT = RadioPluginStore.normKey("", scTitle)
            val scU = RadioPluginStore.normKey(scUser, "")

            val titleMatch = (wantT.length >= 3 && (scT.contains(wantT) || wantT.contains(scT))) ||
                (wantTokens.isNotEmpty() && wantTokens.count { it in scT } * 100 / wantTokens.size >= 75)
            if (!titleMatch) continue

            val artistMatch = wantA.length < 2 || scU.contains(wantA) || wantA.contains(scU) || scT.contains(wantA)
            if (!artistMatch) continue

            val trans = item.optJSONObject("media")?.optJSONArray("transcodings") ?: continue
            var progUrl = ""
            var hlsMp3Url = ""
            for (j in 0 until trans.length()) {
                val tr = trans.optJSONObject(j) ?: continue
                if (tr.optBoolean("snipped", false)) continue
                val fmt = tr.optJSONObject("format") ?: continue
                val proto = fmt.optString("protocol")
                val mime = fmt.optString("mime_type").lowercase(Locale.US)
                val u = tr.optString("url")
                if (!u.startsWith("http")) continue
                if (proto == "progressive" && "mpeg" in mime) {
                    progUrl = u; break
                } else if (proto == "hls" && "mpeg" in mime && hlsMp3Url.isEmpty()) {
                    hlsMp3Url = u
                }
            }
            val chosenUrl = progUrl.ifEmpty { hlsMp3Url }
            if (chosenUrl.isEmpty()) continue

            var score = if (progUrl.isNotEmpty()) 20 else 10
            if (scU == wantA) score += 15
            if (scT == wantT) score += 15
            if (cand.durationMs > 20_000L && abs(durMs - cand.durationMs) <= 6_000L) score += 10
            if (best == null || score > best.score) {
                best = ScPick(score, chosenUrl, isHls = progUrl.isEmpty())
            }
        }

        if (best == null) {
            diag.add("sc:no-match")
            return null
        }

        val resolveUrl = "${best.transcodingUrl}${if ('?' in best.transcodingUrl) '&' else '?'}client_id=$cid"
        val mediaUrl = runCatching {
            metaHttp.newCall(Request.Builder().url(resolveUrl).header("User-Agent", BROWSER_UA).build()).execute().use { r ->
                if (!r.isSuccessful) { diag.add("sc-res:HTTP${r.code}"); null }
                else JSONObject(r.body?.string().orEmpty()).optString("url").takeIf { it.startsWith("http") }
            }
        }.getOrNull() ?: return null

        val outFile = File(aDir, "trk_${token}.mp3")
        val tmp = File(aDir, "trk_${token}.mp3.tmp")
        val ok = if (!best.isHls) {
            onStage("sc:dl mp3")
            downloadStreamToFile(mediaUrl, BROWSER_UA, tmp, diag, "sc-dl")
        } else {
            onStage("sc:dl hls")
            downloadHlsToFile(mediaUrl, tmp, diag)
        }
        if (ok && tmp.exists() && tmp.length() >= 64_000L) {
            if (!tmp.renameTo(outFile)) { tmp.copyTo(outFile, overwrite = true); tmp.delete() }
            return outFile
        }
        runCatching { tmp.delete() }
        return null
    }

    private suspend fun downloadStreamToFile(
        url: String,
        ua: String,
        tmp: File,
        diag: MutableList<String>,
        tag: String
    ): Boolean = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", ua).build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) { diag.add("$tag:HTTP${resp.code}"); return@use false }
            val b = resp.body ?: return@use false
            var tot = 0L; val buf = ByteArray(65536)
            b.byteStream().use { ins ->
                FileOutputStream(tmp).use { fos ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = ins.read(buf); if (n <= 0) break
                        tot += n
                        if (tot > 28_000_000L) return@use false
                        fos.write(buf, 0, n)
                    }
                }
            }
            tot >= 64_000L
        }
    }.onFailure {
        if (it is CancellationException) throw it
        diag.add("$tag:${it.javaClass.simpleName.take(16)}")
    }.getOrDefault(false)

    private suspend fun downloadHlsToFile(m3u8Url: String, tmp: File, diag: MutableList<String>): Boolean = runCatching {
        val playlist = metaHttp.newCall(Request.Builder().url(m3u8Url).header("User-Agent", BROWSER_UA).build())
            .execute().use { r -> if (r.isSuccessful) r.body?.string() else null } ?: return false
        val segUrls = playlist.lineSequence().map { it.trim() }.filter { it.startsWith("http") }.toList()
        if (segUrls.isEmpty() || segUrls.size > 160) return false
        var tot = 0L; val buf = ByteArray(32768)
        FileOutputStream(tmp).use { fos ->
            for (seg in segUrls) {
                currentCoroutineContext().ensureActive()
                val ok = http.newCall(Request.Builder().url(seg).header("User-Agent", BROWSER_UA).build()).execute().use { r ->
                    if (!r.isSuccessful) return@use false
                    val b = r.body ?: return@use false
                    b.byteStream().use { ins ->
                        while (true) {
                            val n = ins.read(buf); if (n <= 0) break
                            tot += n
                            if (tot > 28_000_000L) return@use false
                            fos.write(buf, 0, n)
                        }
                    }
                    true
                }
                if (!ok) { diag.add("sc-hls:seg-fail"); return false }
            }
        }
        tot >= 64_000L
    }.onFailure {
        if (it is CancellationException) throw it
        diag.add("sc-hls:${it.javaClass.simpleName.take(16)}")
    }.getOrDefault(false)

    // ==================== Fast Native InnerTube ANDROID_VR ====================

    private suspend fun downloadViaInnerTubeVr(
        aDir: File,
        token: String,
        videoId: String,
        quality: String,
        diag: MutableList<String>,
        onStage: (String) -> Unit
    ): File? {
        onStage("fast:vr")
        val ua = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
        val clientObj = JSONObject().apply {
            put("clientName", "ANDROID_VR"); put("clientVersion", "1.65.10")
            put("hl", "en"); put("gl", "US")
            put("deviceMake", "Oculus"); put("deviceModel", "Quest 3")
            put("osName", "Android"); put("osVersion", "12L"); put("androidSdkVersion", 32)
        }
        val payload = JSONObject().apply {
            put("videoId", videoId); put("contentCheckOk", true); put("racyCheckOk", true)
            put("context", JSONObject().put("client", clientObj))
        }
        val req = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
            .header("User-Agent", ua)
            .header("X-YouTube-Client-Name", "28")
            .header("X-YouTube-Client-Version", "1.65.10")
            .header("Origin", "https://www.youtube.com")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val bodyStr = runCatching {
            metaHttp.newCall(req).execute().use { r ->
                if (!r.isSuccessful) { diag.add("vr:HTTP${r.code}"); null } else r.body?.string()
            }
        }.onFailure {
            if (it is CancellationException) throw it
            diag.add("vr:${it.javaClass.simpleName.take(16)}")
        }.getOrNull() ?: return null

        val root = runCatching { JSONObject(bodyStr) }.getOrNull() ?: return null
        val pStatus = root.optJSONObject("playabilityStatus")
        val st = pStatus?.optString("status").orEmpty()
        if (st != "OK") {
            diag.add("vr:$st")
            return null
        }
        val formats = root.optJSONObject("streamingData")?.optJSONArray("adaptiveFormats") ?: return null
        data class Fmt(val url: String, val ext: String, val bitrate: Int, val isM4a: Boolean)
        val cands = ArrayList<Fmt>()
        for (i in 0 until formats.length()) {
            val f = formats.optJSONObject(i) ?: continue
            val mime = f.optString("mimeType").lowercase(Locale.US)
            if (!mime.startsWith("audio/")) continue
            val u = f.optString("url")
            if (!u.startsWith("http")) continue
            val isM4a = "mp4" in mime || "m4a" in mime
            cands.add(Fmt(u, if (isM4a) "m4a" else "webm", f.optInt("bitrate", 0), isM4a))
        }
        val picked = when (quality.lowercase(Locale.US)) {
            "saver" -> cands.filter { it.bitrate in 40_000..90_000 }.minByOrNull { it.bitrate } ?: cands.minByOrNull { it.bitrate }
            "balanced" -> cands.filter { it.isM4a && it.bitrate <= 160_000 }.maxByOrNull { it.bitrate }
                ?: cands.filter { it.bitrate <= 160_000 }.maxByOrNull { it.bitrate } ?: cands.maxByOrNull { it.bitrate }
            else -> cands.filter { it.isM4a }.maxByOrNull { it.bitrate } ?: cands.maxByOrNull { it.bitrate }
        } ?: return null

        onStage("fast:dl ${picked.ext}")
        val outFile = File(aDir, "trk_${token}.${picked.ext}")
        val tmp = File(aDir, "trk_${token}.${picked.ext}.tmp")
        val ok = downloadStreamToFile(picked.url, ua, tmp, diag, "vr-dl")
        if (ok && tmp.exists()) {
            if (!tmp.renameTo(outFile)) { tmp.copyTo(outFile, overwrite = true); tmp.delete() }
            return outFile
        }
        runCatching { tmp.delete() }
        return null
    }

    // ==================== yt-dlp (fresh quickjs-ng) & Audius ====================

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
            var jsLogged = false
            YoutubeDL.getInstance().execute(request = req, processId = procId, callback = { prog, _, line ->
                val l = line.orEmpty()
                if (!jsLogged && ("Solving JS" in l || "quickjs" in l.lowercase(Locale.US))) {
                    jsLogged = true
                    onStage("yt:js-solve")
                }
                val pct = prog.toInt()
                if (pct in 0..100 && pct >= lastPct + 25) {
                    lastPct = pct
                    onStage("dl:$label $pct%")
                }
            })
            findCachedAudio(aDir, token) ?: run { diag.add("$label:no-file"); null }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            findCachedAudio(aDir, token) ?: run {
                val raw = (t.message ?: t.javaClass.simpleName).replace('\n', ' ').trim()
                val errLine = raw.substringAfter("ERROR:", raw).trim().take(160)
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

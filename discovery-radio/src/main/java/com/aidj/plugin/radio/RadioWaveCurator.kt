package com.aidj.plugin.radio

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale

object RadioWaveCurator {
    private val JUNK_WORDS = listOf(
        "slowed", "sped up", "nightcore", "8d audio", "bass boosted",
        "live at", "live from", "concert", "karaoke", "cover", "piano cover",
        "guitar cover", "1 hour", "10 hours", "full album", "reaction",
        "tutorial", "podcast", "interview", "megamix", "mashup", "reverb"
    )

    private fun isCleanStudioCandidate(artist: String, title: String, moodPrompt: String, seedTitle: String): Boolean {
        val a = artist.trim(); val t = title.trim()
        if (a.length < 2 || t.length < 2) return false
        val low = "$a $t".lowercase(Locale.ROOT)
        val allowCtx = "$moodPrompt $seedTitle".lowercase(Locale.ROOT)
        return JUNK_WORDS.none { w -> w in low && w !in allowCtx }
    }

    fun buildWave(
        http: OkHttpClient,
        seedArtist: String,
        seedTitle: String,
        seedGenre: String,
        moodPrompt: String,
        extraSeedsJson: String,
        aiCandidatesJson: String,
        excludeKeys: Set<String>
    ): List<RadioCandidate> {
        val raw = ArrayList<RadioCandidate>(64)

        // 1. Optional AI candidates passed from Resona host
        parseAiCandidates(aiCandidatesJson).forEach { raw.add(it.copy(scoreBoost = 2.4f)) }

        // 2. Direct YT Music mood / vibe search when user requested a specific vibe
        if (moodPrompt.isNotBlank()) {
            raw.addAll(fetchYtMusicMoodWave(http, moodPrompt, seedGenre))
        }

        // 3. Collect diverse seeds (active track + recent liked radio + host seeds)
        val seeds = LinkedHashMap<String, Pair<String, String>>()
        fun addSeed(a: String, t: String) {
            val ca = a.substringBefore(',').substringBefore(" feat").trim()
            val ct = t.trim()
            if (ca.length >= 2 && !ca.equals("unknown", true) && ct.length >= 2) {
                seeds.putIfAbsent(ca.lowercase(Locale.ROOT), ca to ct)
            }
        }
        addSeed(seedArtist, seedTitle)
        RadioPluginStore.recentLikedSeeds(2).forEach { (a, t) -> addSeed(a, t) }
        runCatching {
            val arr = JSONArray(extraSeedsJson)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                addSeed(o.optString("a", o.optString("artist")), o.optString("t", o.optString("title")))
            }
        }

        val seedList = seeds.values.toList()
        // 4. YouTube Music Automix Wave (RDAMVM) -> returns studio Art Tracks with exact videoIds
        for ((sArt, sTit) in seedList.take(2)) {
            raw.addAll(fetchYtMusicAutomix(http, sArt, sTit))
            if (raw.size >= 30) break
        }

        // 5. Deezer Artist Radio + shuffled related artists
        if (raw.size < 20) {
            for ((sArt, _) in seedList.take(2)) {
                raw.addAll(fetchDeezerWave(http, sArt))
                if (raw.size >= 36) break
            }
        }

        val recentArtists = RadioPluginStore.recentlyServedArtists(18)
        val likedKeys = RadioPluginStore.likedTrackKeys()

        fun filterAndRank(skipRecentArtists: Boolean): List<RadioCandidate> {
            val dedup = LinkedHashMap<String, RadioCandidate>()
            for (c in raw) {
                val a = cleanArtist(c.artist); val t = cleanTitle(c.title)
                if (!isCleanStudioCandidate(a, t, moodPrompt, seedTitle)) continue
                val k = RadioPluginStore.normKey(a, t)
                if (k.isEmpty() || k in excludeKeys || k in likedKeys || RadioPluginStore.isBlockedKey(k)) continue
                val artLow = RadioPluginStore.primaryArtistLow(a)
                if (RadioPluginStore.isArtistBlocked(artLow)) continue
                if (skipRecentArtists && artLow in recentArtists) continue
                val existing = dedup[k]
                val cand = c.copy(artist = a, title = t)
                if (existing == null || (existing.ytVideoId.isEmpty() && cand.ytVideoId.isNotEmpty())) {
                    dedup[k] = cand
                }
            }

            val ranked = dedup.values.map { c ->
                val artLow = RadioPluginStore.primaryArtistLow(c.artist)
                val vidBonus = if (c.ytVideoId.length == 11) 1.4f else 0f
                val pen = RadioPluginStore.artistPenalty(artLow)
                val score = c.scoreBoost + vidBonus - pen + (Math.random().toFloat() * 2.2f)
                score to c
            }.sortedByDescending { it.first }.map { it.second }

            val out = ArrayList<RadioCandidate>(24)
            val artCounts = HashMap<String, Int>()
            for (c in ranked) {
                val artLow = RadioPluginStore.primaryArtistLow(c.artist)
                val cnt = artCounts[artLow] ?: 0
                if (artLow.isNotEmpty() && cnt >= 2) continue
                artCounts[artLow] = cnt + 1
                out.add(c)
                if (out.size >= 24) break
            }
            return out
        }

        val strict = filterAndRank(skipRecentArtists = true)
        return if (strict.size >= 5) strict else filterAndRank(skipRecentArtists = false)
    }

    private fun parseAiCandidates(raw: String): List<RadioCandidate> = runCatching {
        if (raw.length < 4) return emptyList()
        val arr = JSONArray(raw)
        val out = ArrayList<RadioCandidate>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val a = o.optString("a", o.optString("artist")).trim()
            val t = o.optString("t", o.optString("title")).trim()
            if (a.isNotEmpty() && t.isNotEmpty()) out.add(RadioCandidate(a, t))
        }
        out
    }.getOrDefault(emptyList())

    private fun ytContext(): JSONObject = JSONObject().put(
        "client",
        JSONObject()
            .put("clientName", "WEB_REMIX")
            .put("clientVersion", "1.20260601.01.00")
            .put("hl", "en")
            .put("gl", "US")
    )

    private fun postYtMusic(http: OkHttpClient, endpoint: String, payload: JSONObject): String? = runCatching {
        val req = Request.Builder()
            .url("https://music.youtube.com/youtubei/v1/$endpoint?prettyPrint=false")
            .header("User-Agent", RadioMediaResolver.BROWSER_UA)
            .header("Origin", "https://music.youtube.com")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        http.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
    }.getOrNull()

    private fun fetchYtMusicMoodWave(http: OkHttpClient, moodPrompt: String, seedGenre: String): List<RadioCandidate> {
        val q = buildString {
            append(moodPrompt.trim())
            if (seedGenre.isNotBlank() && !moodPrompt.contains(seedGenre, true)) append(" ").append(seedGenre)
        }
        val sTxt = postYtMusic(
            http, "search",
            JSONObject().put("context", ytContext()).put("query", q).put("params", "EgWKAQIIAWoKEAkQBRAKEAMQBA==")
        ) ?: return emptyList()
        val vid = Regex("\"videoId\"\\s*:\\s*\"([a-zA-Z0-9_-]{11})\"").find(sTxt)?.groupValues?.get(1) ?: return emptyList()
        return fetchAutomixFromVideoId(http, vid, boost = 1.6f)
    }

    private fun fetchYtMusicAutomix(http: OkHttpClient, seedArtist: String, seedTitle: String): List<RadioCandidate> {
        val sTxt = postYtMusic(
            http, "search",
            JSONObject().put("context", ytContext()).put("query", "$seedArtist - $seedTitle").put("params", "EgWKAQIIAWoKEAkQBRAKEAMQBA==")
        ) ?: return emptyList()
        val seedVid = Regex("\"videoId\"\\s*:\\s*\"([a-zA-Z0-9_-]{11})\"").find(sTxt)?.groupValues?.get(1) ?: return emptyList()
        return fetchAutomixFromVideoId(http, seedVid, boost = 0.8f)
    }

    private fun fetchAutomixFromVideoId(http: OkHttpClient, seedVid: String, boost: Float): List<RadioCandidate> = runCatching {
        val nTxt = postYtMusic(
            http, "next",
            JSONObject().put("context", ytContext()).put("videoId", seedVid).put("playlistId", "RDAMVM$seedVid").put("isAudioOnly", true)
        ) ?: return emptyList()
        val out = ArrayList<RadioCandidate>(24)
        collectYtPanelRenderers(JSONObject(nTxt), seedVid, boost, out)
        out
    }.getOrDefault(emptyList())

    private fun collectYtPanelRenderers(node: Any?, skipVid: String, boost: Float, out: MutableList<RadioCandidate>) {
        if (out.size >= 26 || node == null) return
        when (node) {
            is JSONObject -> {
                val r = node.optJSONObject("playlistPanelVideoRenderer")
                if (r != null) {
                    val vid = r.optString("videoId", "").trim()
                    if (vid.length == 11 && vid != skipVid) {
                        val title = extractRuns(r.optJSONObject("title")).trim()
                        val artist = extractYtArtist(r.optJSONObject("longBylineText") ?: r.optJSONObject("shortBylineText"))
                        val durMs = parseDurationMs(extractRuns(r.optJSONObject("lengthText")))
                        val thumb = r.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                            ?.let { arr -> if (arr.length() > 0) arr.optJSONObject(arr.length() - 1)?.optString("url").orEmpty() else "" }
                            .orEmpty()
                        if (artist.isNotEmpty() && title.isNotEmpty() && (durMs == 0L || durMs in 60_000L..540_000L)) {
                            out.add(RadioCandidate(artist, title, artworkUrl = thumb, durationMs = durMs, ytVideoId = vid, scoreBoost = boost))
                        }
                    }
                }
                val keys = node.keys()
                while (keys.hasNext()) { collectYtPanelRenderers(node.opt(keys.next()), skipVid, boost, out); if (out.size >= 26) return }
            }
            is JSONArray -> for (i in 0 until node.length()) { collectYtPanelRenderers(node.opt(i), skipVid, boost, out); if (out.size >= 26) return }
        }
    }

    private fun fetchDeezerWave(http: OkHttpClient, seedArtist: String): List<RadioCandidate> = runCatching {
        val sBody = httpGet(http, "https://api.deezer.com/search/artist?q=${enc(seedArtist)}&limit=1") ?: return emptyList()
        val artId = JSONObject(sBody).optJSONArray("data")?.optJSONObject(0)?.optLong("id", 0L) ?: 0L
        if (artId <= 0L) return emptyList()
        val out = ArrayList<RadioCandidate>(32)

        fun collectTracks(jsonStr: String?) {
            val arr = jsonStr?.let { runCatching { JSONObject(it).optJSONArray("data") }.getOrNull() } ?: return
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val t = o.optString("title").trim()
                val a = o.optJSONObject("artist")?.optString("name")?.trim().orEmpty()
                val alb = o.optJSONObject("album")?.optString("title")?.trim().orEmpty()
                val cov = o.optJSONObject("album")?.optString("cover_big")?.trim().orEmpty()
                val dur = o.optLong("duration", 0L) * 1000L
                if (a.isNotEmpty() && t.isNotEmpty() && (dur == 0L || dur in 60_000L..540_000L)) {
                    out.add(RadioCandidate(a, t, alb, cov, dur, scoreBoost = 0.4f))
                }
            }
        }
        collectTracks(httpGet(http, "https://api.deezer.com/artist/$artId/radio?limit=40"))
        if (out.size < 14) {
            val relArr = httpGet(http, "https://api.deezer.com/artist/$artId/related?limit=18")
                ?.let { runCatching { JSONObject(it).optJSONArray("data") }.getOrNull() }
            if (relArr != null) {
                val ids = (0 until relArr.length()).mapNotNull { relArr.optJSONObject(it)?.optLong("id", 0L)?.takeIf { id -> id > 0L } }.shuffled()
                for (rid in ids.take(3)) collectTracks(httpGet(http, "https://api.deezer.com/artist/$rid/top?limit=8"))
            }
        }
        out
    }.getOrDefault(emptyList())

    fun enrichWithItunes(http: OkHttpClient, cand: RadioCandidate): RadioCandidate = runCatching {
        val body = httpGet(http, "https://itunes.apple.com/search?term=${enc(cand.artist + " " + cand.title)}&media=music&entity=song&limit=4")
            ?: return cand
        val arr = JSONObject(body).optJSONArray("results") ?: return cand
        val wantT = RadioPluginStore.normKey("", cand.title)
        var best: JSONObject? = null
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val nt = RadioPluginStore.normKey("", o.optString("trackName"))
            if (nt.contains(wantT) || wantT.contains(nt)) { best = o; break }
        }
        val o = best ?: arr.optJSONObject(0) ?: return cand
        val artUrl = o.optString("artworkUrl100").replace("100x100bb", "600x600bb")
        cand.copy(
            artist = o.optString("artistName").ifBlank { cand.artist },
            title = o.optString("trackName").ifBlank { cand.title },
            album = o.optString("collectionName").ifBlank { cand.album },
            artworkUrl = artUrl.ifBlank { cand.artworkUrl },
            durationMs = o.optLong("trackTimeMillis", cand.durationMs).takeIf { it > 30_000L } ?: cand.durationMs
        )
    }.getOrDefault(cand)

    private fun extractRuns(obj: JSONObject?): String {
        if (obj == null) return ""
        val s = obj.optString("simpleText", ""); if (s.isNotEmpty()) return s
        val runs = obj.optJSONArray("runs") ?: return ""
        return buildString { for (i in 0 until runs.length()) runs.optJSONObject(i)?.optString("text")?.let { append(it) } }
    }

    private fun extractYtArtist(byline: JSONObject?): String {
        val runs = byline?.optJSONArray("runs") ?: return ""
        val parts = ArrayList<String>(2)
        for (i in 0 until runs.length()) {
            val txt = runs.optJSONObject(i)?.optString("text").orEmpty().trim()
            if (txt.isEmpty()) continue
            if (txt == "•" || txt == "·") break
            if (txt == "&" || txt == "," || txt.equals("feat.", true)) continue
            parts.add(txt)
            if (parts.size >= 2) break
        }
        return parts.joinToString(", ").removeSuffix(" - Topic").trim()
    }

    private fun cleanArtist(s: String): String = s.removeSuffix(" - Topic").trim()
    private fun cleanTitle(s: String): String = s.replace(Regex("""\s*\(Official\s+(Music\s+)?Video\)|\s*\[Official\s+Audio\]""", RegexOption.IGNORE_CASE), "").trim()

    private fun parseDurationMs(txt: String): Long {
        val p = txt.trim().split(':').mapNotNull { it.toLongOrNull() }
        return when (p.size) { 2 -> (p[0] * 60L + p[1]) * 1000L; 3 -> (p[0] * 3600L + p[1] * 60L + p[2]) * 1000L; else -> 0L }
    }

    private fun httpGet(http: OkHttpClient, url: String): String? = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", RadioMediaResolver.BROWSER_UA).build()
        http.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
    }.getOrNull()

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}

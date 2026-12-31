package com.aidj.plugin.radio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class RadioCandidate(
    val artist: String,
    val title: String,
    val album: String = "",
    val artworkUrl: String = "",
    val durationMs: Long = 0L,
    val ytVideoId: String = "",
    val scoreBoost: Float = 0f
)

data class SavedRadioLike(
    val id: String,
    val artist: String,
    val title: String,
    val album: String,
    val durationMs: Long,
    val videoId: String,
    val artworkUrl: String,
    val tsMs: Long
)

data class PreparedRadioTrack(
    val artist: String,
    val title: String,
    val album: String,
    val durationMs: Long,
    val videoId: String,
    val artworkUrl: String,
    val sourceLabel: String,
    val audioFile: File,
    val audioExt: String,
    val artFile: File?,
    val lrcText: String
)

private data class ServedItem(val key: String, val artistLow: String, val tsMs: Long)

object RadioPluginStore {
    private const val LIKES_FILE = "radio_saved_likes.json"
    private const val DISLIKES_FILE = "radio_dislikes.json"
    private const val SERVED_FILE = "radio_served_history.json"

    private val lock = Any()
    @Volatile private var loaded = false

    private val savedLikes = ArrayList<SavedRadioLike>()
    private val dislikedKeys = LinkedHashSet<String>()
    private val artistDislikeCount = HashMap<String, Int>()
    private val sessionArtistPenalty = HashMap<String, Float>()
    private val served = ArrayList<ServedItem>()

    fun normKey(artist: String, title: String): String {
        val raw = (artist.trim() + " " + title.trim()).lowercase(Locale.ROOT)
        return buildString(raw.length) { for (c in raw) if (c.isLetterOrDigit()) append(c) }
    }

    fun primaryArtistLow(artist: String): String =
        artist.substringBefore(',').substringBefore(" feat").substringBefore(" ft.")
            .substringBefore(" &").substringBefore(" x ").trim().lowercase(Locale.ROOT)
            .takeUnless { it == "unknown" }.orEmpty()

    fun ensureLoaded(ctx: Context) {
        if (loaded) return
        val app = ctx.applicationContext
        synchronized(lock) {
            if (loaded) return
            loadLikesLocked(app)
            loadDislikesLocked(app)
            loadServedLocked(app)
            loaded = true
        }
    }

    fun addLike(ctx: Context, artist: String, title: String, album: String, durationMs: Long, videoId: String, artworkUrl: String): Pair<Int, Int> {
        val app = ctx.applicationContext
        ensureLoaded(app)
        val k = normKey(artist, title)
        if (k.isEmpty()) return counts()
        synchronized(lock) {
            dislikedKeys.remove(k)
            val prev = savedLikes.firstOrNull { it.id == k }
            savedLikes.removeAll { it.id == k }
            savedLikes.add(
                0,
                SavedRadioLike(
                    id = k,
                    artist = artist.trim(),
                    title = title.trim(),
                    album = album.trim().ifEmpty { prev?.album.orEmpty() },
                    durationMs = if (durationMs > 0L) durationMs else (prev?.durationMs ?: 0L),
                    videoId = videoId.trim().ifEmpty { prev?.videoId.orEmpty() },
                    artworkUrl = artworkUrl.trim().ifEmpty { prev?.artworkUrl.orEmpty() },
                    tsMs = System.currentTimeMillis()
                )
            )
            while (savedLikes.size > 500) savedLikes.removeAt(savedLikes.lastIndex)
            val art = primaryArtistLow(artist)
            if (art.isNotEmpty()) sessionArtistPenalty[art] = ((sessionArtistPenalty[art] ?: 0f) - 1.5f).coerceAtLeast(-4f)
            saveLikesLocked(app)
            saveDislikesLocked(app)
            return savedLikes.size to dislikedKeys.size
        }
    }

    fun removeLike(ctx: Context, artist: String, title: String): Pair<Int, Int> {
        val app = ctx.applicationContext
        ensureLoaded(app)
        val k = normKey(artist, title)
        synchronized(lock) {
            savedLikes.removeAll { it.id == k }
            saveLikesLocked(app)
            return savedLikes.size to dislikedKeys.size
        }
    }

    fun addDislike(ctx: Context, artist: String, title: String): Pair<Int, Int> {
        val app = ctx.applicationContext
        ensureLoaded(app)
        val k = normKey(artist, title)
        if (k.isEmpty()) return counts()
        synchronized(lock) {
            dislikedKeys.add(k)
            val art = primaryArtistLow(artist)
            if (art.isNotEmpty()) {
                artistDislikeCount[art] = (artistDislikeCount[art] ?: 0) + 1
                sessionArtistPenalty[art] = ((sessionArtistPenalty[art] ?: 0f) + 3.5f).coerceAtMost(12f)
            }
            saveDislikesLocked(app)
            return savedLikes.size to dislikedKeys.size
        }
    }

    fun recordEarlySkip(ctx: Context, artist: String, title: String): Pair<Int, Int> {
        val app = ctx.applicationContext
        ensureLoaded(app)
        synchronized(lock) {
            val art = primaryArtistLow(artist)
            if (art.isNotEmpty()) {
                sessionArtistPenalty[art] = ((sessionArtistPenalty[art] ?: 0f) + 1.4f).coerceAtMost(10f)
            }
            markServedLocked(app, artist, title)
            return savedLikes.size to dislikedKeys.size
        }
    }

    fun clearDislikes(ctx: Context): Pair<Int, Int> {
        val app = ctx.applicationContext
        ensureLoaded(app)
        synchronized(lock) {
            dislikedKeys.clear()
            artistDislikeCount.clear()
            sessionArtistPenalty.clear()
            saveDislikesLocked(app)
            return savedLikes.size to 0
        }
    }

    fun markServed(ctx: Context, artist: String, title: String) {
        val app = ctx.applicationContext
        ensureLoaded(app)
        synchronized(lock) { markServedLocked(app, artist, title) }
    }

    private fun markServedLocked(app: Context, artist: String, title: String) {
        val k = normKey(artist, title)
        if (k.isEmpty()) return
        val now = System.currentTimeMillis()
        val cutoff = now - 21L * 86_400_000L
        served.removeAll { it.tsMs < cutoff || it.key == k }
        served.add(ServedItem(k, primaryArtistLow(artist), now))
        while (served.size > 600) served.removeAt(0)
        saveServedLocked(app)
    }

    fun isBlockedKey(key: String): Boolean = synchronized(lock) {
        key in dislikedKeys || served.any { it.key == key }
    }

    fun isArtistBlocked(artLow: String): Boolean = synchronized(lock) {
        artLow.isNotEmpty() && (artistDislikeCount[artLow] ?: 0) >= 2
    }

    fun artistPenalty(artLow: String): Float = synchronized(lock) {
        if (artLow.isEmpty()) 0f else (sessionArtistPenalty[artLow] ?: 0f)
    }

    fun recentlyServedArtists(hours: Int = 18): Set<String> = synchronized(lock) {
        val cut = System.currentTimeMillis() - hours.toLong() * 3_600_000L
        served.filter { it.tsMs >= cut && it.artistLow.isNotEmpty() }.mapTo(HashSet()) { it.artistLow }
    }

    fun likedTrackKeys(): Set<String> = synchronized(lock) { savedLikes.mapTo(HashSet()) { it.id } }

    fun recentLikedSeeds(limit: Int = 3): List<Pair<String, String>> = synchronized(lock) {
        savedLikes.take(12).shuffled().take(limit).map { it.artist to it.title }
    }

    fun counts(): Pair<Int, Int> = synchronized(lock) { savedLikes.size to dislikedKeys.size }

    fun exportLikesJson(ctx: Context): String {
        ensureLoaded(ctx)
        return synchronized(lock) {
            JSONArray().apply {
                savedLikes.forEach { l ->
                    put(
                        JSONObject()
                            .put("id", l.id)
                            .put("artist", l.artist)
                            .put("title", l.title)
                            .put("album", l.album)
                            .put("durationMs", l.durationMs)
                            .put("videoId", l.videoId)
                            .put("artworkUrl", l.artworkUrl)
                            .put("ts", l.tsMs)
                    )
                }
            }.toString()
        }
    }

    private fun writeAtomic(app: Context, name: String, content: String) {
        runCatching {
            val f = File(app.filesDir, name)
            val tmp = File(app.filesDir, "$name.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(f)) { tmp.copyTo(f, overwrite = true); tmp.delete() }
        }
    }

    private fun loadLikesLocked(app: Context) {
        runCatching {
            val f = File(app.filesDir, LIKES_FILE)
            if (!f.exists() || f.length() < 2L) return
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            savedLikes.clear()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val a = o.optString("artist").trim(); val t = o.optString("title").trim()
                if (a.isEmpty() || t.isEmpty()) continue
                savedLikes.add(
                    SavedRadioLike(
                        id = o.optString("id").ifBlank { normKey(a, t) },
                        artist = a, title = t,
                        album = o.optString("album"),
                        durationMs = o.optLong("durationMs", 0L),
                        videoId = o.optString("videoId"),
                        artworkUrl = o.optString("artworkUrl"),
                        tsMs = o.optLong("ts", 0L)
                    )
                )
            }
        }
    }

    private fun saveLikesLocked(app: Context) {
        val arr = JSONArray()
        savedLikes.forEach { l ->
            arr.put(
                JSONObject().put("id", l.id).put("artist", l.artist).put("title", l.title)
                    .put("album", l.album).put("durationMs", l.durationMs)
                    .put("videoId", l.videoId).put("artworkUrl", l.artworkUrl).put("ts", l.tsMs)
            )
        }
        writeAtomic(app, LIKES_FILE, arr.toString())
    }

    private fun loadDislikesLocked(app: Context) {
        runCatching {
            val f = File(app.filesDir, DISLIKES_FILE)
            if (!f.exists() || f.length() < 2L) return
            val o = JSONObject(f.readText(Charsets.UTF_8))
            o.optJSONArray("keys")?.let { a -> for (i in 0 until a.length()) a.optString(i).takeIf { it.isNotBlank() }?.let { dislikedKeys.add(it) } }
            o.optJSONObject("artists")?.let { a -> val it = a.keys(); while (it.hasNext()) { val k = it.next(); artistDislikeCount[k] = a.optInt(k, 0) } }
        }
    }

    private fun saveDislikesLocked(app: Context) {
        val aObj = JSONObject().apply { artistDislikeCount.forEach { (k, v) -> put(k, v) } }
        val root = JSONObject()
            .put("keys", JSONArray().apply { dislikedKeys.forEach { put(it) } })
            .put("artists", aObj)
        writeAtomic(app, DISLIKES_FILE, root.toString())
    }

    private fun loadServedLocked(app: Context) {
        runCatching {
            val f = File(app.filesDir, SERVED_FILE)
            if (!f.exists() || f.length() < 2L) return
            val cut = System.currentTimeMillis() - 21L * 86_400_000L
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val ts = o.optLong("ts", 0L); val k = o.optString("k")
                if (ts >= cut && k.isNotBlank()) served.add(ServedItem(k, o.optString("a"), ts))
            }
        }
    }

    private fun saveServedLocked(app: Context) {
        val arr = JSONArray()
        served.forEach { arr.put(JSONObject().put("k", it.key).put("a", it.artistLow).put("ts", it.tsMs)) }
        writeAtomic(app, SERVED_FILE, arr.toString())
    }
}

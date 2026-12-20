/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.axdynamicbar.data.source.lyrics

import android.util.Log
import com.android.systemui.axdynamicbar.model.LyricLine
import kotlin.math.abs
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/**
 * LRCLIB: an exact lookup by length first, then searches scored by title, artist and length.
 * Counts its requests, so it is made anew for each lookup.
 */
internal class LrcLibLyricsSource : LyricsSource {

    private companion object {
        const val TAG = "LrcLibLyricsSource"
        const val API = "https://lrclib.net/api/"
        const val MAX_RESULTS = 10
        const val MAX_REQUESTS = 5
        const val MAX_ATTEMPTS = 2
        const val RETRY_DELAY_MS = 1_500L
        const val MAX_RETRY_AFTER_S = 15
        const val SYNCED_TOLERANCE_MS = 5_000L
        const val YT_SYNCED_TOLERANCE_MS = 15_000L

        val YOUTUBE_PACKAGES =
            setOf(
                "com.google.android.youtube",
                "app.revanced.android.youtube",
                "app.rvx.android.youtube",
            )

        val SEPARATOR = Regex("\\s+[-–—|•]\\s+")
        val PARENTHETICAL =
            Regex(
                "(?i)\\s*[(\\[]([^)\\]]*(?:feat|featuring|ft\\.?|with|remaster|live|video|version|" +
                    "edit|acoustic|single|studio|mono|stereo|re-recorded|lyric|lyrical|mv|hd|hq|" +
                    "4k|8k|1080p|full|audio|visualizer|official|slowed|reverb|lofi|lo-fi|8d|" +
                    "bass\\s*boosted)[^)\\]]*)[)\\]]"
            )
        val META_TERMS =
            Regex(
                "(?i)\\s*\\b(official\\s+music\\s+video|official\\s+video|official\\s+audio|" +
                    "lyrical\\s+video|lyric\\s+video|music\\s+video|full\\s+video\\s+song|" +
                    "full\\s+video|full\\s+song|full\\s+audio|video\\s+song|audio\\s+song|" +
                    "lyric\\s+card|lyrics|lyric|visualizer|4k\\s+video|4k|8k|1080p|hd\\s+video|" +
                    "slowed\\s*\\+?\\s*reverb|uncensored|clean\\s+version|extended\\s+mix)\\b"
            )
        val TRAILING_FEAT = Regex("(?i)\\s+\\b(feat\\.?|featuring|ft\\.?|with)\\b.*")
        val TOPIC_SUFFIX = Regex("(?i)\\s*-\\s*topic$")
        val VEVO_SUFFIX = Regex("(?i)\\s*vevo$")
        val ARTIST_SPLIT =
            Regex("(?i)\\s*[,/;]\\s*|\\s+\\b(feat\\.?|featuring|ft\\.?|and|&)\\b\\s+")
        val NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")
        val QUOTES = Regex("[\"']")
        val SPACES = Regex("\\s+")
    }

    private var requests = 0

    override suspend fun fetch(track: LyricsTrack): LyricsResult {
        requests = 0
        var conclusive = true
        val artist = cleanArtist(track.artist)
        val title = cleanTitle(track.title, splitSeparators = false)
        val seconds = track.durationMs / 1000L
        if (seconds > 0L && artist.isNotEmpty()) {
            val reply =
                request(
                    "get?artist_name=" + LyricsHttp.encode(artist) +
                        "&track_name=" + LyricsHttp.encode(title) + "&duration=$seconds"
                )
            val body = reply?.body?.takeIf { reply.code == 200 }
            if (body != null) {
                lines(JSONObject(body))?.let { return LyricsResult(it, true) }
            } else if (reply?.code != 404) {
                conclusive = false
            }
        }
        val isYouTube = track.packageName in YOUTUBE_PACKAGES
        for ((a, t) in candidates(track.artist, track.title, isYouTube)) {
            if (requests >= MAX_REQUESTS) {
                conclusive = false
                break
            }
            val reply = request("search?q=" + LyricsHttp.encode("$a $t"))
            val body = reply?.body?.takeIf { reply.code == 200 }
            if (body == null) {
                if (reply?.code != 404) conclusive = false
                continue
            }
            best(JSONArray(body), a, t, track.durationMs, isYouTube = isYouTube)
                ?.let { return LyricsResult(it, true) }
        }
        // YouTube label channels (e.g. T-Series, Sony Music) rarely match LRCLIB's artist field.
        if ((isYouTube || artist.isEmpty()) && requests < MAX_REQUESTS) {
            val cleanT = cleanTitle(track.title, splitSeparators = true)
            if (cleanT.isNotEmpty()) {
                val reply = request("search?q=" + LyricsHttp.encode(cleanT))
                val body = reply?.body?.takeIf { reply.code == 200 }
                if (body == null) {
                    if (reply?.code != 404) conclusive = false
                } else {
                    best(JSONArray(body), "", cleanT, track.durationMs, allowTitleOnly = true)
                        ?.let { return LyricsResult(it, true) }
                }
            }
        }
        return if (conclusive) LyricsResult.NONE else LyricsResult.FAILED
    }

    // Retries rate limits it is told to wait out, and server errors after a short pause.
    private suspend fun request(path: String): HttpReply? {
        var wait = RETRY_DELAY_MS
        repeat(MAX_ATTEMPTS) {
            if (requests >= MAX_REQUESTS) return null
            requests++
            val reply =
                try {
                    LyricsHttp.get(API + path)
                } catch (e: Exception) {
                    Log.w(TAG, "LRCLIB request failed", e)
                    null
                }
            val code = reply?.code ?: -1
            when (code) {
                429 -> {
                    val after = reply?.retryAfterSec ?: -1
                    if (after > MAX_RETRY_AFTER_S) return null
                    delay((after.takeIf { it > 0 } ?: 5) * 1000L)
                }
                -1, 408, 500, 502, 503, 504 -> {
                    delay(wait)
                    wait *= 2
                }
                else -> return reply
            }
        }
        return null
    }

    private fun candidates(
        artist: String,
        title: String,
        isYouTube: Boolean,
    ): List<Pair<String, String>> {
        val list =
            mutableListOf(
                cleanArtist(artist) to cleanTitle(title, splitSeparators = false),
                artist.trim() to title.trim(),
                cleanArtist(artist) to cleanTitle(title, splitSeparators = true),
            )
        if (isYouTube) {
            val parts = title.split(SEPARATOR, 2)
            if (parts.size == 2) {
                val left = cleanArtist(parts[0])
                val right = cleanTitle(parts[1], splitSeparators = true)
                if (left.isNotEmpty() && right.isNotEmpty()) {
                    list.add(left to right)
                }
            }
        }
        return list.filter { it.first.isNotEmpty() && it.second.isNotEmpty() }.distinct()
    }

    // The entry whose title, artist and length match best, with synced lyrics close in length.
    private fun best(
        items: JSONArray,
        artist: String,
        title: String,
        durationMs: Long,
        isYouTube: Boolean = false,
        allowTitleOnly: Boolean = false,
    ): List<LyricLine>? {
        var bestScore = Int.MIN_VALUE
        var best: List<LyricLine>? = null
        val qt = normalize(title)
        for (i in 0 until minOf(items.length(), MAX_RESULTS)) {
            val item = items.optJSONObject(i) ?: continue
            val rArtist = item.text("artistName")
            val rTitle = item.text("trackName")
            val meta =
                if (allowTitleOnly) {
                    if (qt.isEmpty() || normalize(rTitle) != qt) 0 else 90
                } else {
                    matchScore(artist, title, rArtist, rTitle)
                }
            if (meta < 80) continue
            val resultMs = item.optDouble("duration", 0.0).times(1000).toLong()
            val comparable = durationMs > 0L && resultMs > 0L
            val diff = if (comparable) abs(durationMs - resultMs) else Long.MAX_VALUE
            val tolerance =
                if (isYouTube && !allowTitleOnly && meta >= 90) YT_SYNCED_TOLERANCE_MS
                else SYNCED_TOLERANCE_MS
            val usable =
                if (comparable) diff <= tolerance
                else (!allowTitleOnly && meta >= 90)
            if (!usable) continue
            val lines = lines(item) ?: continue
            val score =
                meta +
                    when {
                        !comparable -> 0
                        diff <= 2_000L -> 30
                        diff <= SYNCED_TOLERANCE_MS -> 20
                        else -> 5
                    } +
                    if (lines.any { it.words.isNotEmpty() }) 10 else 0
            if (score > bestScore) {
                bestScore = score
                best = lines
            }
        }
        return best
    }

    private fun lines(item: JSONObject): List<LyricLine>? {
        if (item.optBoolean("instrumental")) return null
        return LyricsParser.parseLyricsFile(item.text("lyricsfile"))
            ?: LyricsParser.parse(item.text("syncedLyrics"))
    }

    private fun matchScore(qArtist: String, qTitle: String, rArtist: String, rTitle: String): Int {
        val qa = normalize(qArtist)
        val qt = normalize(qTitle)
        val ra = normalize(rArtist)
        val rt = normalize(rTitle)
        if (qa.isEmpty() || qt.isEmpty()) return 0
        return when {
            ra == qa && rt == qt -> 100
            rt == qt && qa in ra -> 90
            ra == qa && qt in rt -> 80
            qa in ra && qt in rt -> 60
            else -> 0
        }
    }

    private fun normalize(value: String): String =
        value.lowercase().replace(NON_ALNUM, " ").replace(SPACES, " ").trim()

    private fun cleanTitle(title: String, splitSeparators: Boolean): String {
        var cleaned = if (splitSeparators) title.split(SEPARATOR, 2)[0] else title
        cleaned = cleaned.replace(PARENTHETICAL, "").replace(META_TERMS, "")
        cleaned = cleaned.replace(TRAILING_FEAT, "").replace(QUOTES, "").replace(SPACES, " ")
        return cleaned.trim()
    }

    private fun cleanArtist(artist: String): String =
        artist
            .replace(TOPIC_SUFFIX, "")
            .replace(VEVO_SUFFIX, "")
            .split(ARTIST_SPLIT, 2)[0]
            .trim()

    private fun JSONObject.text(key: String): String = if (isNull(key)) "" else optString(key, "")
}

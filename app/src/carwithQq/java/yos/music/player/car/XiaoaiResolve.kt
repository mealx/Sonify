package yos.music.player.car

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object XiaoaiResolve {
    private const val FCG_ENDPOINT = "https://c.y.qq.com/v8/fcg-bin/fcg_play_single_song.fcg"
    private const val MUSICU_ENDPOINT = "https://u.y.qq.com/cgi-bin/musicu.fcg"
    private const val TIMEOUT_MS = 10_000

    fun keywordForRef(ref: String): String? {
        val clean = ref.trim()
        if (clean.isEmpty()) return null
        val isNumeric = clean.all { it.isDigit() }
        return if (isNumeric) {
            val id = clean.toLongOrNull() ?: return null
            queryMusicu(songId = id, songMid = "")
        } else {
            queryFcg(clean) ?: queryMusicu(songId = 0L, songMid = clean)
        }
    }

    private fun queryFcg(mid: String): String? = runCatching {
        val url = URL(
            "$FCG_ENDPOINT?songmid=${URLEncoder.encode(mid, "UTF-8")}&format=json&inCharset=utf8&outCharset=utf-8"
        )
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("User-Agent", "Mozilla/5.0")
            setRequestProperty("Referer", "https://y.qq.com/")
        }
        val body = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        val song = JSONObject(body).optJSONArray("data")?.optJSONObject(0) ?: return null
        formatKeyword(
            song.optString("name"),
            song.optJSONArray("singer")?.optJSONObject(0)?.optString("name").orEmpty()
        )
    }.getOrNull()

    private fun queryMusicu(songId: Long, songMid: String): String? = runCatching {
        val payload = JSONObject().apply {
            put("comm", JSONObject().put("ct", 24).put("cv", 0))
            put("detail", JSONObject().apply {
                put("module", "music.pf_song_detail_svr")
                put("method", "get_song_detail_yqq")
                put("param", JSONObject().apply {
                    put("song_type", 0)
                    put("song_mid", songMid)
                    put("song_id", songId)
                })
            })
        }
        val conn = (URL(MUSICU_ENDPOINT).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("User-Agent", "Mozilla/5.0")
            setRequestProperty("Referer", "https://y.qq.com/")
        }
        conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
        val body = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        val track = JSONObject(body)
            .optJSONObject("detail")?.optJSONObject("data")?.optJSONObject("track_info")
            ?: return null
        formatKeyword(
            track.optString("name"),
            track.optJSONArray("singer")?.optJSONObject(0)?.optString("name").orEmpty()
        )
    }.getOrNull()

    private fun formatKeyword(title: String, artist: String): String? {
        val t = title.trim()
        if (t.isEmpty()) return null
        val a = artist.trim()
        return if (a.isEmpty()) t else "$t $a"
    }
}

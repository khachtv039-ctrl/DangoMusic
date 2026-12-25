package me.sorihiko.dango.music

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import me.sorihiko.dango.DangoLogger
import me.sorihiko.dango.lyrics.Lyrics
import me.sorihiko.dango.lyrics.LyricsProvider
import java.io.ByteArrayOutputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

object YtMusicSource : MusicSourceApi {
    override val source = MusicSource.YTMUSIC

    private const val WEB_REMIX_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
    private const val BRIDGE_BASE = "http://127.0.0.1:8787"

    private val quickLists = listOf(
        Triple(-8001L, "V-Pop Thịnh Hành", "nhac tre viet nam hay nhat"),
        Triple(-8002L, "V-Pop Remix", "nhac tre remix hot tiktok"),
        Triple(-8003L, "Chill & Indie Việt", "nhac indie viet chill"),
        Triple(-8004L, "US-UK Top Hits", "top hits english pop songs"),
    )

    override fun recommend(): List<NeteasePlaylist> =
        quickLists.map { (id, name, _) -> NeteasePlaylist(id, name, 20, "", false) }

    override fun charts(): List<NeteasePlaylist> = recommend()

    override fun playlistTracks(id: Long): List<NeteaseTrack> {
        val q = quickLists.firstOrNull { it.first == id }?.third ?: return emptyList()
        return search(q)
    }

    override fun search(query: String): List<NeteaseTrack> {
        val body = JsonObject().apply {
            add("context", JsonObject().apply {
                add("client", JsonObject().apply {
                    addProperty("clientName", "WEB_REMIX")
                    addProperty("clientVersion", "1.20250310.01.00")
                    addProperty("hl", "vi")
                    addProperty("gl", "VN")
                })
            })
            addProperty("query", query)
            addProperty("params", "EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D")
        }
        val headers = mapOf(
            "Origin" to "https://music.youtube.com",
            "Referer" to "https://music.youtube.com/",
            "X-YouTube-Client-Name" to "67",
            "X-YouTube-Client-Version" to "1.20250310.01.00",
        )
        val root = postJson("https://music.youtube.com/youtubei/v1/search?prettyPrint=false", body.toString(), WEB_REMIX_UA, headers)
            ?: return emptyList()
        val items = ArrayList<JsonObject>()
        collectRenderers(root, items)
        return items.mapNotNull(::parseRenderer).distinctBy { it.key }.take(30)
    }

    private fun collectRenderers(el: JsonElement?, out: MutableList<JsonObject>) {
        if (el == null || el.isJsonNull) return
        if (el.isJsonArray) {
            val arr = el.asJsonArray
            for (i in 0 until arr.size()) collectRenderers(arr.get(i), out)
        } else if (el.isJsonObject) {
            val obj = el.asJsonObject
            if (obj.has("musicResponsiveListItemRenderer") && obj.get("musicResponsiveListItemRenderer").isJsonObject) {
                out.add(obj.getAsJsonObject("musicResponsiveListItemRenderer"))
                return
            }
            for (entry in obj.entrySet()) collectRenderers(entry.value, out)
        }
    }

    private fun parseRenderer(r: JsonObject): NeteaseTrack? {
        val videoId = findVideoId(r) ?: return null
        val cols = r.get("flexColumns")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        if (cols.size() == 0) return null
        val title = columnRuns(cols.get(0)).firstOrNull().orEmpty()
        if (title.isBlank()) return null

        val metaRuns = if (cols.size() > 1) columnRuns(cols.get(1)) else emptyList()
        var durationMs = 0L
        val artists = ArrayList<String>()
        for (run in metaRuns) {
            val t = run.trim()
            if (t.isEmpty() || t == "•" || t == "&" || t == "," || t == "và" || t.equals("Bài hát", true) || t.equals("Song", true) || t.equals("Video", true)) continue
            val parsedDur = parseDurationMs(t)
            if (parsedDur > 0L) {
                durationMs = parsedDur
            } else if (!t.contains("lượt phát", true) && !t.contains("plays", true) && !t.contains("views", true)) {
                artists.add(t)
            }
        }
        val cover = r.get("thumbnail")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("musicThumbnailRenderer")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("thumbnail")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("thumbnails")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.let { arr -> if (arr.size() > 0) arr.get(arr.size() - 1).asJsonObject.text("url") else "" }
            .orEmpty()

        return NeteaseTrack(
            id = MusicSources.stableId(source, videoId),
            name = cleanSourceText(title),
            artists = if (artists.isNotEmpty()) artists.take(2) else listOf("YouTube Music"),
            durationMs = durationMs,
            coverUrl = cover,
            source = source,
            nativeId = videoId,
            mediaId = videoId,
        )
    }

    private fun findVideoId(el: JsonElement?): String? {
        if (el == null || el.isJsonNull) return null
        if (el.isJsonObject) {
            val obj = el.asJsonObject
            val vid = obj.text("videoId")
            if (vid.matches(Regex("[A-Za-z0-9_-]{11}"))) return vid
            for (entry in obj.entrySet()) {
                val found = findVideoId(entry.value)
                if (found != null) return found
            }
        } else if (el.isJsonArray) {
            val arr = el.asJsonArray
            for (i in 0 until arr.size()) {
                val found = findVideoId(arr.get(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun columnRuns(colEl: JsonElement): List<String> {
        val runs = colEl.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("musicResponsiveListItemFlexColumnRenderer")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("text")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("runs")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until runs.size()) {
            val r = runs.get(i)
            if (r.isJsonObject) {
                val t = r.asJsonObject.text("text")
                if (t.isNotEmpty()) out.add(t)
            }
        }
        return out
    }

    private fun parseDurationMs(s: String): Long {
        val parts = s.split(":")
        if (parts.size !in 2..3) return 0L
        val nums = parts.map { it.toLongOrNull() ?: return 0L }
        val sec = if (nums.size == 2) nums[0] * 60 + nums[1] else nums[0] * 3600 + nums[1] * 60 + nums[2]
        return sec * 1000L
    }

    override fun songUrl(track: NeteaseTrack): NeteaseApi.SongUrl? {
        return NeteaseApi.SongUrl("$BRIDGE_BASE/audio?id=${SourceHttp.enc(track.nativeId)}", false)
    }

    internal fun loadAudio(track: NeteaseTrack, active: () -> Boolean): KugouMusicSource.LoadedAudio? {
        val bridgeUrl = "$BRIDGE_BASE/audio?id=${SourceHttp.enc(track.nativeId)}"
        val conn = URL(bridgeUrl).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 2000
            conn.readTimeout = 60000
            conn.setRequestProperty("User-Agent", "DangoMusic/1.8")
            conn.setRequestProperty("Accept-Encoding", "identity")
            val code = conn.responseCode
            if (!active()) throw java.util.concurrent.CancellationException()
            if (code !in 200..299) {
                val errBody = try { conn.errorStream?.use { String(it.readBytes(), Charsets.UTF_8) }.orEmpty() } catch (_: Exception) { "" }
                DangoLogger.warn("YT Music bridge HTTP {}: {}", code, errBody)
                throw SourceAccessException("Termux bridge error (HTTP $code). Check Termux window.")
            }
            val bytes = conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(32768)
                while (true) {
                    if (!active()) throw java.util.concurrent.CancellationException()
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > 64 * 1024 * 1024) throw SourceAccessException("Audio file too large.")
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            if (bytes.size < 10_000 || !Mp3Probe.decodable(bytes)) {
                val kind = Mp3Probe.kind(bytes)
                DangoLogger.warn("YT Music bridge invalid audio: kind={} size={}", kind, bytes.size)
                throw SourceAccessException("Bridge returned unreadable audio ($kind).")
            }
            DangoLogger.info("YT Music loaded via Termux bridge: {} bytes ({})", bytes.size, Mp3Probe.kind(bytes))
            return KugouMusicSource.LoadedAudio(NeteaseApi.SongUrl(bridgeUrl, false), bytes)
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (e: SourceAccessException) {
            throw e
        } catch (e: ConnectException) {
            DangoLogger.warn("YT Music bridge not running at {}", BRIDGE_BASE)
            throw SourceAccessException("Please run yt_bridge.py in Termux first.")
        } catch (e: Exception) {
            DangoLogger.warn("YT Music bridge request failed: {}", e.toString())
            throw SourceAccessException("Cannot connect to Termux bridge: ${e.javaClass.simpleName}")
        } finally {
            conn.disconnect()
        }
    }

    override fun lyrics(track: NeteaseTrack): Lyrics? {
        val cleanTitle = track.name
            .substringBefore(" (").substringBefore(" [")
            .trim()
            .ifEmpty { track.name }
        val artist = track.artists.firstOrNull()?.takeIf { !it.equals("YouTube Music", true) }.orEmpty()
        val durSec = (track.durationMs / 1000L).takeIf { it > 0 }

        if (artist.isNotBlank() && durSec != null) {
            val getUrl = "https://lrclib.net/api/get?track_name=${SourceHttp.enc(cleanTitle)}&artist_name=${SourceHttp.enc(artist)}&duration=$durSec"
            fetchLrcLib(getUrl)?.let { return it }
        }
        val q = (cleanTitle + " " + artist).trim()
        val searchBytes = downloadSimple("https://lrclib.net/api/search?q=${SourceHttp.enc(q)}", "DangoMusic/1.8 (https://github.com/Sorihiko/DangoMusic)")
            ?: return null
        val parsed = try { JsonParser().parse(String(searchBytes, Charsets.UTF_8)) } catch (_: Exception) { return null }
        if (!parsed.isJsonArray) return null
        val arr = parsed.asJsonArray
        for (i in 0 until arr.size()) {
            val obj = arr.get(i).takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val synced = obj.text("syncedLyrics")
            if (synced.isNotBlank()) {
                val lines = LyricsProvider.parseLrc(synced)
                if (lines.isNotEmpty()) return Lyrics(lines, "LRCLIB")
            }
        }
        return null
    }

    private fun fetchLrcLib(url: String): Lyrics? {
        val bytes = downloadSimple(url, "DangoMusic/1.8 (https://github.com/Sorihiko/DangoMusic)") ?: return null
        val parsed = try { JsonParser().parse(String(bytes, Charsets.UTF_8)) } catch (_: Exception) { return null }
        if (!parsed.isJsonObject) return null
        val synced = parsed.asJsonObject.text("syncedLyrics")
        if (synced.isBlank()) return null
        val lines = LyricsProvider.parseLrc(synced)
        return if (lines.isEmpty()) null else Lyrics(lines, "LRCLIB")
    }

    private fun postJson(url: String, body: String, ua: String, extraHeaders: Map<String, String>): JsonObject? {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 8000
            conn.readTimeout = 15000
            conn.setRequestProperty("User-Agent", ua)
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            conn.setRequestProperty("Accept-Encoding", "gzip")
            for ((k, v) in extraHeaders) conn.setRequestProperty(k, v)
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) return null
            val rawStream = conn.inputStream
            val stream = if ("gzip".equals(conn.contentEncoding, true)) GZIPInputStream(rawStream) else rawStream
            val text = stream.use { String(it.readBytes(), Charsets.UTF_8) }
            JsonParser().parse(text).takeIf { it.isJsonObject }?.asJsonObject
        } catch (e: Exception) {
            DangoLogger.warn("YT Music POST failed: {}", e.toString())
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadSimple(url: String, ua: String, maxBytes: Int = 4 * 1024 * 1024): ByteArray? {
        var current = URL(url)
        for (hop in 0 until 5) {
            val conn = current.openConnection() as HttpURLConnection
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 7000
                conn.readTimeout = 12000
                conn.setRequestProperty("User-Agent", ua)
                conn.setRequestProperty("Accept-Encoding", "identity")
                val code = conn.responseCode
                if (code in 300..399) {
                    current = URL(current, conn.getHeaderField("Location") ?: return null)
                    continue
                }
                if (code !in 200..299) return null
                return conn.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16384)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (out.size() + n > maxBytes) return null
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            } catch (_: Exception) {
                return null
            } finally {
                conn.disconnect()
            }
        }
        return null
    }
}

package me.sorihiko.dango.music

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import me.sorihiko.dango.DangoLogger
import me.sorihiko.dango.lyrics.LyricLine
import me.sorihiko.dango.lyrics.LyricWord
import me.sorihiko.dango.lyrics.Lyrics
import me.sorihiko.dango.lyrics.LyricsProvider
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object ZingMp3Source : MusicSourceApi {
    override val source = MusicSource.ZING

    private const val BASE = "https://zingmp3.vn"
    private const val REFERER = "https://zingmp3.vn/"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
    private const val API_KEY = "88265e23d4284f25963e6eedac8fbfa3"
    private const val SECRET_KEY = "2aa2d1c561e809b267f3638c4a307aab"
    private const val VERSION = "1.6.34"

    private const val RT_CHART_ID = -9101L
    private const val NEW_RELEASE_ID = -9102L

    private val cookieLock = Any()
    private val cookies = ConcurrentHashMap<String, String>()
    @Volatile private var cookieTimeMs = 0L

    private val playlistEncodeIds = ConcurrentHashMap<Long, String>()
    private val cachedPlaylistTracks = ConcurrentHashMap<Long, List<NeteaseTrack>>()

    override fun recommend(): List<NeteasePlaylist> {
        val out = ArrayList<NeteasePlaylist>()
        val top100 = apiGet("/api/v2/page/get/top-100")
        val sections = top100?.get("data")?.takeIf { it.isJsonArray }?.asJsonArray
        if (sections != null) {
            for (i in 0 until sections.size()) {
                val sec = sections.get(i).takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val items = sec.get("items")?.takeIf { it.isJsonArray }?.asJsonArray ?: continue
                for (j in 0 until items.size()) {
                    val pl = items.get(j).takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val encId = pl.text("encodeId")
                    val title = cleanSourceText(pl.text("title"))
                    if (encId.isBlank() || title.isBlank()) continue
                    val cover = pl.text("thumbnailM").ifEmpty { pl.text("thumbnail") }
                    val sid = MusicSources.stableId(source, "pl:$encId")
                    playlistEncodeIds[sid] = encId
                    out.add(NeteasePlaylist(sid, title, 100, cover, false))
                    if (out.size >= 24) return out
                }
            }
        }
        return out
    }

    override fun charts(): List<NeteasePlaylist> {
        val out = ArrayList<NeteasePlaylist>()
        val chart = apiGet("/api/v2/page/get/chart-home")
        val data = chart?.get("data")?.takeIf { it.isJsonObject }?.asJsonObject
        if (data != null) {
            val rtItems = data.get("RTChart")?.takeIf { it.isJsonObject }?.asJsonObject
                ?.get("items")?.takeIf { it.isJsonArray }?.asJsonArray
            val rtTracks = parseTrackArray(rtItems)
            if (rtTracks.isNotEmpty()) {
                cachedPlaylistTracks[RT_CHART_ID] = rtTracks
                out.add(NeteasePlaylist(RT_CHART_ID, "#zingchart Realtime", rtTracks.size, rtTracks.first().coverUrl, false))
            }
            val weekChart = data.get("weekChart")?.takeIf { it.isJsonObject }?.asJsonObject
            if (weekChart != null) {
                val labels = listOf("vn" to "BXH Tuần Việt Nam", "us" to "BXH Tuần US-UK", "korea" to "BXH Tuần K-Pop")
                for ((key, label) in labels) {
                    val w = weekChart.get(key)?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val plId = w.text("playlistId")
                    val items = parseTrackArray(w.get("items")?.takeIf { it.isJsonArray }?.asJsonArray)
                    if (plId.isNotBlank()) {
                        val sid = MusicSources.stableId(source, "pl:$plId")
                        playlistEncodeIds[sid] = plId
                        if (items.isNotEmpty()) cachedPlaylistTracks[sid] = items
                        val cover = items.firstOrNull()?.coverUrl.orEmpty()
                        out.add(NeteasePlaylist(sid, label, items.size.coerceAtLeast(40), cover, false))
                    }
                }
            }
        }
        val nr = apiGet("/api/v2/page/get/newrelease-chart")
        val nrItems = nr?.get("data")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("items")?.takeIf { it.isJsonArray }?.asJsonArray
        val nrTracks = parseTrackArray(nrItems)
        if (nrTracks.isNotEmpty()) {
            cachedPlaylistTracks[NEW_RELEASE_ID] = nrTracks
            out.add(NeteasePlaylist(NEW_RELEASE_ID, "BXH Nhạc Mới", nrTracks.size, nrTracks.first().coverUrl, false))
        }
        return out
    }

    override fun playlistTracks(id: Long): List<NeteaseTrack> {
        val encId = playlistEncodeIds[id]
        if (encId != null) {
            val root = apiGet("/api/v2/page/get/playlist", mapOf("id" to encId))
            val items = root?.get("data")?.takeIf { it.isJsonObject }?.asJsonObject
                ?.get("song")?.takeIf { it.isJsonObject }?.asJsonObject
                ?.get("items")?.takeIf { it.isJsonArray }?.asJsonArray
            val parsed = parseTrackArray(items)
            if (parsed.isNotEmpty()) return parsed
        }
        return cachedPlaylistTracks[id] ?: emptyList()
    }

    override fun search(query: String): List<NeteaseTrack> {
        val out = ArrayList<NeteaseTrack>()
        val root = apiGet("/api/v2/search/multi", emptyMap(), mapOf("q" to query))
        val data = root?.get("data")?.takeIf { it.isJsonObject }?.asJsonObject
        if (data != null) {
            val top = data.get("top")?.takeIf { it.isJsonObject }?.asJsonObject
            if (top != null && top.text("objectType").equals("song", true)) {
                parseTrack(top)?.let { out.add(it) }
            }
            val songs = data.get("songs")?.takeIf { it.isJsonArray }?.asJsonArray
            out.addAll(parseTrackArray(songs))
        }
        if (out.isEmpty()) {
            out.addAll(searchAutocomplete(query))
        }
        return out.distinctBy { it.key }
    }

    private fun searchAutocomplete(query: String): List<NeteaseTrack> {
        val url = "https://ac.mp3.zing.vn/complete?type=song&num=25&query=${SourceHttp.enc(query)}"
        val bytes = httpGetBytes(url, REFERER, 2 * 1024 * 1024) ?: return emptyList()
        val parsed = try { JsonParser().parse(String(bytes, Charsets.UTF_8)) } catch (_: Exception) { return emptyList() }
        if (!parsed.isJsonObject) return emptyList()
        val dataArr = parsed.asJsonObject.get("data")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        val out = ArrayList<NeteaseTrack>()
        for (i in 0 until dataArr.size()) {
            val group = dataArr.get(i).takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val songs = group.get("song")?.takeIf { it.isJsonArray }?.asJsonArray ?: continue
            for (j in 0 until songs.size()) {
                val s = songs.get(j).takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val id = s.text("id")
                val name = cleanSourceText(s.text("name"))
                if (id.isBlank() || name.isBlank()) continue
                val artist = cleanSourceText(s.text("artist"))
                val durMs = s.number("duration") * 1000L
                val thumb = s.text("thumb").let { t ->
                    when {
                        t.isBlank() -> ""
                        t.startsWith("http") -> t
                        else -> "https://photo-resize-zmp3.zmdcdn.me/w240_r1x1_jpeg/$t"
                    }
                }
                out.add(
                    NeteaseTrack(
                        id = MusicSources.stableId(source, id),
                        name = name,
                        artists = if (artist.isNotBlank()) artist.split(",").map { it.trim() }.filter { it.isNotEmpty() } else listOf("Zing MP3"),
                        durationMs = durMs,
                        coverUrl = thumb,
                        source = source,
                        nativeId = id,
                        mediaId = id,
                    )
                )
            }
        }
        return out
    }

    private fun parseTrackArray(arr: JsonArray?): List<NeteaseTrack> {
        if (arr == null) return emptyList()
        val free = ArrayList<NeteaseTrack>()
        val vip = ArrayList<NeteaseTrack>()
        for (i in 0 until arr.size()) {
            val obj = arr.get(i).takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val isVip = obj.number("streamingStatus") == 2L
            val track = parseTrack(obj) ?: continue
            if (isVip) vip.add(track) else free.add(track)
        }
        return free + vip
    }

    private fun parseTrack(obj: JsonObject): NeteaseTrack? {
        val encodeId = obj.text("encodeId")
        val rawTitle = cleanSourceText(obj.text("title"))
        if (encodeId.isBlank() || rawTitle.isBlank()) return null
        val isVip = obj.number("streamingStatus") == 2L
        val title = if (isVip) "$rawTitle [VIP]" else rawTitle

        val artists = ArrayList<String>()
        val artistsArr = obj.get("artists")?.takeIf { it.isJsonArray }?.asJsonArray
        if (artistsArr != null) {
            for (i in 0 until artistsArr.size()) {
                val a = artistsArr.get(i).takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val n = cleanSourceText(a.text("name"))
                if (n.isNotBlank()) artists.add(n)
            }
        }
        if (artists.isEmpty()) {
            val names = cleanSourceText(obj.text("artistsNames"))
            if (names.isNotBlank()) {
                artists.addAll(names.split(",").map { it.trim() }.filter { it.isNotEmpty() })
            }
        }
        val durationMs = obj.number("duration") * 1000L
        val cover = obj.text("thumbnailM").ifEmpty { obj.text("thumbnail") }
        val albumObj = obj.get("album")?.takeIf { it.isJsonObject }?.asJsonObject
        val albumId = albumObj?.text("encodeId").orEmpty()

        return NeteaseTrack(
            id = MusicSources.stableId(source, encodeId),
            name = title,
            artists = if (artists.isNotEmpty()) artists else listOf("Zing MP3"),
            durationMs = durationMs,
            coverUrl = cover,
            source = source,
            nativeId = encodeId,
            mediaId = encodeId,
            albumId = albumId,
        ).apply {
            albumName = cleanSourceText(albumObj?.text("title").orEmpty())
        }
    }

    override fun songUrl(track: NeteaseTrack): NeteaseApi.SongUrl? {
        val u = resolveStreamUrl(track.nativeId) ?: return null
        return NeteaseApi.SongUrl(u, false)
    }

    internal fun loadAudio(track: NeteaseTrack, active: () -> Boolean): KugouMusicSource.LoadedAudio? {
        val root = apiGet("/api/v2/song/get/streaming", mapOf("id" to track.nativeId))
            ?: throw SourceAccessException("Zing MP3: Khong ket noi duoc may chu.")
        if (!active()) throw java.util.concurrent.CancellationException()

        val err = root.number("err")
        val data = root.get("data")?.takeIf { it.isJsonObject }?.asJsonObject
        val url320 = data?.text("320").orEmpty()
        val url128 = data?.text("128").orEmpty()
        val streamUrl = when {
            url320.startsWith("http") -> url320
            url128.startsWith("http") -> url128
            else -> ""
        }
        if (streamUrl.isBlank()) {
            val msg = root.text("msg").ifBlank { if (url128.equals("VIP", true)) "VIP" else "err=$err" }
            DangoLogger.warn("Zing MP3 no stream for {}: {} (128={}, 320={})", track.nativeId, msg, url128, url320)
            if (url128.equals("VIP", true) || err == -1110L || err == -1150L) {
                throw SourceAccessException("Zing MP3: Bai hat yeu cau tai khoan VIP.")
            }
            throw SourceAccessException("Zing MP3: Khong phat duoc bai nay ($msg).")
        }

        val bytes = httpGetBytes(streamUrl, REFERER, 64 * 1024 * 1024, active)
            ?: throw SourceAccessException("Zing MP3: Tai file MP3 that bai.")
        if (!active()) throw java.util.concurrent.CancellationException()
        if (bytes.size < 10_000 || !Mp3Probe.decodable(bytes)) {
            val kind = Mp3Probe.kind(bytes)
            DangoLogger.warn("Zing MP3 undecodable audio: kind={} size={}", kind, bytes.size)
            throw SourceAccessException("Zing MP3: Dinh dang am thanh khong hop le ($kind).")
        }
        DangoLogger.info("Zing MP3 loaded {}: {} bytes ({})", track.nativeId, bytes.size, Mp3Probe.kind(bytes))
        return KugouMusicSource.LoadedAudio(NeteaseApi.SongUrl(streamUrl, false), bytes)
    }

    private fun resolveStreamUrl(encodeId: String): String? {
        val root = apiGet("/api/v2/song/get/streaming", mapOf("id" to encodeId)) ?: return null
        val data = root.get("data")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val u320 = data.text("320")
        if (u320.startsWith("http")) return u320
        val u128 = data.text("128")
        if (u128.startsWith("http")) return u128
        return null
    }

    override fun lyrics(track: NeteaseTrack): Lyrics? {
        val root = apiGet("/api/v2/lyric/get/lyric", mapOf("id" to track.nativeId))
        val data = root?.get("data")?.takeIf { it.isJsonObject }?.asJsonObject
        if (data != null) {
            val sentences = data.get("sentences")?.takeIf { it.isJsonArray }?.asJsonArray
            val wordLines = parseZingSentences(sentences)
            if (wordLines.isNotEmpty()) return Lyrics(wordLines, "Zing MP3")

            val lrcUrl = data.text("file")
            if (lrcUrl.startsWith("http")) {
                val bytes = httpGetBytes(lrcUrl, REFERER, 2 * 1024 * 1024)
                if (bytes != null && bytes.isNotEmpty()) {
                    val lines = LyricsProvider.parseLrc(String(bytes, Charsets.UTF_8))
                    if (lines.isNotEmpty()) return Lyrics(lines, "Zing MP3")
                }
            }
        }
        return fetchLrcLibFallback(track)
    }

    private fun parseZingSentences(sentences: JsonArray?): List<LyricLine> {
        if (sentences == null || sentences.size() == 0) return emptyList()
        val out = ArrayList<LyricLine>()
        for (i in 0 until sentences.size()) {
            val s = sentences.get(i).takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val wordsArr = s.get("words")?.takeIf { it.isJsonArray }?.asJsonArray ?: continue
            val rawWords = ArrayList<Triple<Long, Long, String>>()
            for (j in 0 until wordsArr.size()) {
                val w = wordsArr.get(j).takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val start = w.number("startTime")
                val end = w.number("endTime")
                val text = w.text("data").trim()
                if (text.isNotEmpty()) {
                    rawWords.add(Triple(start, (end - start).coerceAtLeast(60L), text))
                }
            }
            if (rawWords.isEmpty()) continue
            val lyricWords = rawWords.mapIndexed { idx, (start, dur, text) ->
                val spaced = if (idx < rawWords.lastIndex) "$text " else text
                LyricWord(start, dur, spaced)
            }
            val lineText = lyricWords.joinToString("") { it.text }.trim()
            if (lineText.isEmpty() || LyricsProvider.isCredit(lineText)) continue
            out.add(LyricLine(rawWords.first().first, lineText, lyricWords))
        }
        out.sortBy { it.timeMs }
        return out
    }

    private fun fetchLrcLibFallback(track: NeteaseTrack): Lyrics? {
        val cleanTitle = track.name
            .replace(" [VIP]", "")
            .substringBefore(" (")
            .substringBefore(" [")
            .trim()
            .ifEmpty { track.name }
        val artist = track.artists.firstOrNull()?.takeIf { !it.equals("Zing MP3", true) }.orEmpty()
        val q = (cleanTitle + " " + artist).trim()
        val bytes = httpGetBytes(
            "https://lrclib.net/api/search?q=${SourceHttp.enc(q)}",
            "https://lrclib.net/",
            2 * 1024 * 1024,
        ) ?: return null
        val parsed = try { JsonParser().parse(String(bytes, Charsets.UTF_8)) } catch (_: Exception) { return null }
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

    private fun ensureCookie(forceRefresh: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!forceRefresh && cookies.isNotEmpty() && now - cookieTimeMs < 20 * 60 * 1000L) return
        synchronized(cookieLock) {
            val now2 = System.currentTimeMillis()
            if (!forceRefresh && cookies.isNotEmpty() && now2 - cookieTimeMs < 20 * 60 * 1000L) return
            val conn = URL("$BASE/").openConnection() as HttpURLConnection
            try {
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 8000
                conn.readTimeout = 10000
                conn.setRequestProperty("User-Agent", UA)
                conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*")
                conn.responseCode
                captureCookies(conn)
                cookieTimeMs = System.currentTimeMillis()
            } catch (e: Exception) {
                DangoLogger.warn("Zing MP3 cookie init failed: {}", e.toString())
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun captureCookies(conn: HttpURLConnection) {
        val fields = conn.headerFields ?: return
        for ((k, list) in fields) {
            if (k != null && k.equals("Set-Cookie", true) && list != null) {
                for (raw in list) {
                    val pair = raw.substringBefore(";").trim()
                    val eq = pair.indexOf('=')
                    if (eq > 0) {
                        cookies[pair.substring(0, eq).trim()] = pair.substring(eq + 1).trim()
                    }
                }
            }
        }
    }

    private fun cookieHeader(): String = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }

    private fun apiGet(
        path: String,
        signedExtra: Map<String, String> = emptyMap(),
        queryExtra: Map<String, String> = emptyMap(),
    ): JsonObject? {
        ensureCookie(false)
        val first = apiGetOnce(path, signedExtra, queryExtra)
        if (first != null && first.number("err") != -201L) return first
        ensureCookie(true)
        return apiGetOnce(path, signedExtra, queryExtra)
    }

    private fun apiGetOnce(
        path: String,
        signedExtra: Map<String, String>,
        queryExtra: Map<String, String>,
    ): JsonObject? {
        val ctime = (System.currentTimeMillis() / 1000L).toString()
        val signedMap = sortedMapOf("ctime" to ctime, "version" to VERSION)
        signedMap.putAll(signedExtra)

        val paramStr = signedMap.entries.joinToString("") { "${it.key}=${it.value}" }
        val h256 = sha256Hex(paramStr)
        val sig = hmacSha512Hex(path + h256, SECRET_KEY)

        val query = StringBuilder()
        fun addParam(k: String, v: String) {
            if (query.isNotEmpty()) query.append('&')
            query.append(SourceHttp.enc(k)).append('=').append(SourceHttp.enc(v))
        }
        for ((k, v) in signedMap) addParam(k, v)
        for ((k, v) in queryExtra) addParam(k, v)
        addParam("sig", sig)
        addParam("apiKey", API_KEY)

        val url = "$BASE$path?$query"
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 8000
            conn.readTimeout = 15000
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Referer", REFERER)
            conn.setRequestProperty("Accept", "application/json, text/plain, */*")
            conn.setRequestProperty("Accept-Encoding", "gzip")
            val ck = cookieHeader()
            if (ck.isNotEmpty()) conn.setRequestProperty("Cookie", ck)
            val code = conn.responseCode
            captureCookies(conn)
            if (code !in 200..299) {
                DangoLogger.warn("Zing MP3 HTTP {} for {}", code, path)
                return null
            }
            val rawStream = conn.inputStream
            val stream = if ("gzip".equals(conn.contentEncoding, true)) GZIPInputStream(rawStream) else rawStream
            val text = stream.use { String(it.readBytes(), Charsets.UTF_8) }
            JsonParser().parse(text).takeIf { it.isJsonObject }?.asJsonObject
        } catch (e: Exception) {
            DangoLogger.warn("Zing MP3 request {} failed: {}", path, e.toString())
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun httpGetBytes(
        url: String,
        referer: String,
        maxBytes: Int,
        active: () -> Boolean = { true },
    ): ByteArray? {
        var current = URL(url)
        for (hop in 0 until 6) {
            if (!active()) throw java.util.concurrent.CancellationException()
            val conn = current.openConnection() as HttpURLConnection
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 8000
                conn.readTimeout = 20000
                conn.setRequestProperty("User-Agent", UA)
                conn.setRequestProperty("Referer", referer)
                conn.setRequestProperty("Accept-Encoding", "identity")
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location") ?: return null
                    current = URL(current, loc)
                    continue
                }
                if (code !in 200..299) return null
                return conn.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16384)
                    while (true) {
                        if (!active()) throw java.util.concurrent.CancellationException()
                        val n = input.read(buf)
                        if (n < 0) break
                        if (out.size() + n > maxBytes) return null
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            } catch (e: java.util.concurrent.CancellationException) {
                throw e
            } catch (_: Exception) {
                return null
            } finally {
                conn.disconnect()
            }
        }
        return null
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return toHex(digest)
    }

    private fun hmacSha512Hex(data: String, key: String): String {
        val mac = Mac.getInstance("HmacSHA512")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA512"))
        return toHex(mac.doFinal(data.toByteArray(Charsets.UTF_8)))
    }

    private fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(Character.forDigit(v ushr 4, 16))
            sb.append(Character.forDigit(v and 0x0F, 16))
        }
        return sb.toString()
    }
}

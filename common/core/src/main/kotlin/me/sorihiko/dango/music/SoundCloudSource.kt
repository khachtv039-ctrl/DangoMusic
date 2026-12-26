package me.sorihiko.dango.music

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import me.sorihiko.dango.DangoLogger
import me.sorihiko.dango.lyrics.Lyrics
import me.sorihiko.dango.lyrics.LyricsProvider
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream

object SoundCloudSource : MusicSourceApi {
    override val source = MusicSource.SOUNDCLOUD

    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
    private const val ORIGIN = "https://soundcloud.com"
    private const val REFERER = "https://soundcloud.com/"
    private const val API_V2 = "https://api-v2.soundcloud.com"

    private val clientLock = Any()
    @Volatile private var cachedClientId: String = ""
    @Volatile private var clientIdTimeMs: Long = 0L

    private data class Transcoding(val url: String, val protocol: String, val mimeType: String, val priority: Int)
    private data class CachedMeta(
        val transcodings: List<Transcoding>,
        val trackAuth: String,
        val permalink: String,
        val savedAt: Long,
    )

    private val metaCache = ConcurrentHashMap<String, CachedMeta>()

    private val curatedMixes = listOf(
        Triple(-9201L, "SoundCloud V-Pop Remix", "nhac viet remix hot"),
        Triple(-9202L, "SoundCloud Lofi & Chill Việt", "lofi chill viet nam"),
        Triple(-9203L, "SoundCloud Rap Việt", "rap viet underground"),
        Triple(-9204L, "SoundCloud Speed Up / Nightcore", "viet nam speed up"),
        Triple(-9205L, "SoundCloud US-UK Remix", "us uk remix trending"),
    )

    private const val CHART_TOP_ID = -9211L
    private const val CHART_TREND_ID = -9212L

    fun permalinkOf(nativeId: String): String? = metaCache[nativeId]?.permalink?.takeIf { it.startsWith("http") }

    override fun recommend(): List<NeteasePlaylist> =
        curatedMixes.map { (id, title, _) -> NeteasePlaylist(id, title, 25, "", false) }

    override fun charts(): List<NeteasePlaylist> = listOf(
        NeteasePlaylist(CHART_TOP_ID, "SoundCloud Top 50", 30, "", false),
        NeteasePlaylist(CHART_TREND_ID, "SoundCloud Trending", 30, "", false),
    ) + recommend().take(3)

    override fun playlistTracks(id: Long): List<NeteaseTrack> {
        if (id == CHART_TOP_ID || id == CHART_TREND_ID) {
            val kind = if (id == CHART_TOP_ID) "top" else "trending"
            val cid = ensureClientId(false)
            if (cid.isNotEmpty()) {
                val root = apiGetJson("$API_V2/charts?kind=$kind&genre=soundcloud%3Agenres%3Aall-music&limit=30&offset=0")
                val arr = root?.get("collection")?.takeIf { it.isJsonArray }?.asJsonArray
                if (arr != null) {
                    val out = ArrayList<NeteaseTrack>()
                    for (i in 0 until arr.size()) {
                        val item = arr.get(i).takeIf { it.isJsonObject }?.asJsonObject ?: continue
                        val tr = item.get("track")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                        parseTrack(tr)?.let { out.add(it) }
                    }
                    if (out.isNotEmpty()) return out.distinctBy { it.key }
                }
            }
            return search(if (id == CHART_TOP_ID) "top hits remix 2025" else "nhac tre remix trending")
        }
        val q = curatedMixes.firstOrNull { it.first == id }?.third ?: return emptyList()
        return search(q)
    }

    override fun search(query: String): List<NeteaseTrack> {
        val root = apiGetJson("$API_V2/search/tracks?q=${SourceHttp.enc(query)}&limit=30&offset=0")
            ?: return emptyList()
        val arr = root.get("collection")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        val full = ArrayList<NeteaseTrack>()
        val snip = ArrayList<NeteaseTrack>()
        for (i in 0 until arr.size()) {
            val obj = arr.get(i).takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val track = parseTrack(obj) ?: continue
            if (obj.text("policy").equals("SNIP", true)) snip.add(track) else full.add(track)
        }
        return (full + snip).distinctBy { it.key }
    }

    private fun parseTrack(obj: JsonObject): NeteaseTrack? {
        val id = obj.text("id")
        if (!id.matches(Regex("[0-9]{1,20}"))) return null
        if (obj.text("policy").equals("BLOCK", true)) return null
        val streamableEl = obj.get("streamable")
        if (streamableEl != null && streamableEl.isJsonPrimitive && !streamableEl.asBoolean) return null

        val transcodings = parseTranscodings(obj)
        if (transcodings.isEmpty()) return null

        val rawTitle = cleanSourceText(obj.text("title"))
        if (rawTitle.isBlank()) return null
        val isSnip = obj.text("policy").equals("SNIP", true)
        val title = if (isSnip) "$rawTitle [Go+ 30s]" else rawTitle

        val user = obj.get("user")?.takeIf { it.isJsonObject }?.asJsonObject
        val artist = cleanSourceText(
            obj.get("publisher_metadata")?.takeIf { it.isJsonObject }?.asJsonObject?.text("artist").orEmpty()
                .ifBlank { user?.text("username").orEmpty() }
        ).ifBlank { "SoundCloud" }

        val durationMs = obj.number("duration").takeIf { it > 0 } ?: obj.number("full_duration")
        val rawCover = obj.text("artwork_url").ifBlank { user?.text("avatar_url").orEmpty() }
        val cover = rawCover.replace("-large.", "-t300x300.")
        val permalink = obj.text("permalink_url")
        val trackAuth = obj.text("track_authorization")

        metaCache[id] = CachedMeta(transcodings, trackAuth, permalink, System.currentTimeMillis())

        return NeteaseTrack(
            id = MusicSources.stableId(source, id),
            name = title,
            artists = listOf(artist),
            durationMs = durationMs,
            coverUrl = cover,
            source = source,
            nativeId = id,
            mediaId = id,
        )
    }

    private fun parseTranscodings(obj: JsonObject): List<Transcoding> {
        val arr = obj.get("media")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("transcodings")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        val out = ArrayList<Transcoding>()
        for (i in 0 until arr.size()) {
            val t = arr.get(i).takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val url = t.text("url")
            val fmt = t.get("format")?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val protocol = fmt.text("protocol")
            val mime = fmt.text("mime_type").lowercase()
            if (!url.startsWith("http")) continue
            if (mime.contains("mpegurl")) continue
            if (protocol != "progressive" && protocol != "hls") continue

            val isMp3 = mime == "audio/mpeg" || (mime.startsWith("audio/mpeg") && !mime.contains("mpegurl"))
            val isAac = mime.contains("audio/mp4") || mime.contains("mp4a") || mime.contains("aac")
            if (!isMp3 && !isAac) continue

            val priority = when {
                isMp3 && protocol == "progressive" -> 0
                isMp3 && protocol == "hls" -> 1
                isAac && protocol == "progressive" -> 2
                else -> 3
            }
            out.add(Transcoding(url, protocol, mime, priority))
        }
        return out.sortedBy { it.priority }
    }

    override fun songUrl(track: NeteaseTrack): NeteaseApi.SongUrl? {
        val meta = loadMeta(track.nativeId) ?: return null
        val chosen = meta.transcodings.firstOrNull() ?: return null
        val mediaUrl = resolveTranscodingUrl(chosen.url, meta.trackAuth) ?: return null
        return NeteaseApi.SongUrl(mediaUrl, false)
    }

    internal fun loadAudio(track: NeteaseTrack, active: () -> Boolean): KugouMusicSource.LoadedAudio? {
        tryLocalScCache(track.nativeId, active)?.let { cachedMp3 ->
            DangoLogger.info("SoundCloud loaded {} from local MP3 cache: {} bytes", track.nativeId, cachedMp3.size)
            return KugouMusicSource.LoadedAudio(NeteaseApi.SongUrl("http://127.0.0.1:8787/sc_cache?id=${track.nativeId}", false), cachedMp3)
        }
        val meta = loadMeta(track.nativeId)
            ?: throw SourceAccessException("SoundCloud: Khong lay duoc thong tin bai hat.")
        if (!active()) throw java.util.concurrent.CancellationException()

        var lastErr = "Khong co luong am thanh kha dung"

        for (tr in meta.transcodings) {
            if (!active()) throw java.util.concurrent.CancellationException()
            val resolvedUrl = resolveTranscodingUrl(tr.url, meta.trackAuth)
            if (resolvedUrl == null) {
                lastErr = "Khong lay duoc link phat (${tr.protocol}/${tr.mimeType})"
                continue
            }
            val bytes = if (tr.protocol == "progressive") {
                httpGetBytes(resolvedUrl, REFERER, 64 * 1024 * 1024, active)
            } else {
                downloadHlsAudio(resolvedUrl, active)
            }
            if (!active()) throw java.util.concurrent.CancellationException()
            if (bytes != null && bytes.size >= 10_000) {
                val rawKind = Mp3Probe.kind(bytes)
                val finalBytes = if (rawKind == "mp4" || rawKind == "aac-ts" || rawKind == "aac-adts") {
                    tryLocalAacToMp3(track.nativeId, bytes, active) ?: bytes
                } else {
                    bytes
                }
                if (Mp3Probe.decodable(finalBytes)) {
                    val finalKind = Mp3Probe.kind(finalBytes)
                    DangoLogger.info("SoundCloud loaded {} via {}: {} bytes ({})", track.nativeId, "${tr.protocol}/${tr.mimeType}", finalBytes.size, finalKind)
                    return KugouMusicSource.LoadedAudio(NeteaseApi.SongUrl(resolvedUrl, false), finalBytes)
                }
            }
            val kind = bytes?.let { Mp3Probe.kind(it) } ?: "null"
            DangoLogger.warn("SoundCloud rejected stream {}: kind={} size={}", "${tr.protocol}/${tr.mimeType}", kind, bytes?.size ?: 0)
            lastErr = "Khong giai ma duoc (${kind})"
        }
        throw SourceAccessException("SoundCloud: $lastErr")
    }

    private fun loadMeta(nativeId: String): CachedMeta? {
        val cached = metaCache[nativeId]
        if (cached != null && System.currentTimeMillis() - cached.savedAt < 30 * 60 * 1000L) return cached
        val obj = apiGetJson("$API_V2/tracks/$nativeId") ?: return cached
        parseTrack(obj)
        return metaCache[nativeId]
    }

    private fun resolveTranscodingUrl(transcodingUrl: String, trackAuth: String): String? {
        val sep = if ("?" in transcodingUrl) "&" else "?"
        val withAuth = if (trackAuth.isNotBlank()) "${transcodingUrl}${sep}track_authorization=${SourceHttp.enc(trackAuth)}" else transcodingUrl
        val obj = apiGetJson(withAuth) ?: return null
        return obj.text("url").takeIf { it.startsWith("http") }
    }

    private fun downloadHlsAudio(m3u8Url: String, active: () -> Boolean, depth: Int = 0): ByteArray? {
        if (depth > 2) return null
        val m3u8Bytes = httpGetBytes(m3u8Url, REFERER, 2 * 1024 * 1024, active) ?: return null
        val playlistText = String(m3u8Bytes, Charsets.UTF_8)
        if (!playlistText.trimStart().startsWith("#EXTM3U")) {
            return if (m3u8Bytes.size >= 10_000) m3u8Bytes else null
        }
        if (playlistText.contains("#EXT-X-KEY") && !playlistText.contains("METHOD=NONE")) {
            DangoLogger.warn("SoundCloud HLS encrypted stream skipped")
            return null
        }

        val baseUrl = URL(m3u8Url)
        val lines = playlistText.lines().map { it.trim() }.filter { it.isNotEmpty() }

        // Neu la master playlist (#EXT-X-STREAM-INF), chuyen tiep sang media playlist con
        for (i in lines.indices) {
            if (lines[i].startsWith("#EXT-X-STREAM-INF")) {
                val next = lines.drop(i + 1).firstOrNull { !it.startsWith("#") }
                if (next != null) {
                    val subUrl = if (next.startsWith("http")) next else URL(baseUrl, next).toString()
                    return downloadHlsAudio(subUrl, active, depth + 1)
                }
            }
        }

        var initMapUrl: String? = null
        var initMapRange: Pair<Long, Long>? = null
        val segments = ArrayList<Pair<String, Pair<Long, Long>?>>()
        var pendingRange: Pair<Long, Long>? = null
        var lastRangeEnd = 0L

        for (line in lines) {
            if (line.startsWith("#EXT-X-MAP:")) {
                val uri = extractAttr(line, "URI")
                if (uri != null) {
                    initMapUrl = if (uri.startsWith("http")) uri else URL(baseUrl, uri).toString()
                    val br = extractAttr(line, "BYTERANGE")
                    if (br != null) initMapRange = parseByteRange(br, 0L)
                }
            } else if (line.startsWith("#EXT-X-BYTERANGE:")) {
                val br = line.substringAfter("#EXT-X-BYTERANGE:").trim()
                val parsed = parseByteRange(br, lastRangeEnd)
                if (parsed != null) {
                    pendingRange = parsed
                    lastRangeEnd = parsed.second + 1
                }
            } else if (!line.startsWith("#")) {
                val segUrl = if (line.startsWith("http")) line else URL(baseUrl, line).toString()
                segments.add(segUrl to pendingRange)
                pendingRange = null
            }
        }
        if (segments.isEmpty()) return null

        val out = ByteArrayOutputStream()
        var isFmp4 = false
        if (initMapUrl != null) {
            val initBytes = httpGetBytes(initMapUrl, REFERER, 4 * 1024 * 1024, active, initMapRange) ?: return null
            out.write(initBytes)
            isFmp4 = AacAudioDecoder.isMp4(initBytes)
        }

        val downloaded = arrayOfNulls<ByteArray>(segments.size)
        val failed = java.util.concurrent.atomic.AtomicBoolean(false)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val futures = segments.mapIndexed { idx, pair ->
                pool.submit {
                    if (failed.get() || !active()) return@submit
                    val seg = try {
                        httpGetBytes(pair.first, REFERER, 8 * 1024 * 1024, active, pair.second)
                    } catch (_: Exception) {
                        null
                    }
                    if (seg == null) failed.set(true) else downloaded[idx] = seg
                }
            }
            for (f in futures) {
                if (!active()) throw java.util.concurrent.CancellationException()
                try { f.get() } catch (_: Exception) { failed.set(true) }
            }
        } finally {
            pool.shutdownNow()
        }
        if (failed.get()) return null

        for (idx in downloaded.indices) {
            val seg = downloaded[idx] ?: return null
            if (idx == 0 && !isFmp4 && AacAudioDecoder.isMp4(seg)) isFmp4 = true
            var offset = 0
            if (!isFmp4 && idx > 0 && seg.size >= 10 && seg[0].toInt() == 'I'.code && seg[1].toInt() == 'D'.code && seg[2].toInt() == '3'.code) {
                val tagSize = ((seg[6].toInt() and 0x7F) shl 21) or
                    ((seg[7].toInt() and 0x7F) shl 14) or
                    ((seg[8].toInt() and 0x7F) shl 7) or
                    (seg[9].toInt() and 0x7F)
                if (10 + tagSize < seg.size) offset = 10 + tagSize
            }
            val writeLen = seg.size - offset
            if (writeLen > 0) {
                if (out.size() + writeLen > 64 * 1024 * 1024) return null
                out.write(seg, offset, writeLen)
            }
        }
        return out.toByteArray()
    }

    private fun extractAttr(line: String, key: String): String? {
        val marker = "$key=\""
        val start = line.indexOf(marker)
        if (start < 0) return null
        val vStart = start + marker.length
        val vEnd = line.indexOf('"', vStart)
        return if (vEnd > vStart) line.substring(vStart, vEnd) else null
    }

    private fun parseByteRange(spec: String, defaultOffset: Long): Pair<Long, Long>? {
        val parts = spec.split("@")
        val length = parts[0].toLongOrNull() ?: return null
        val start = if (parts.size > 1) (parts[1].toLongOrNull() ?: defaultOffset) else defaultOffset
        if (length <= 0L || start < 0L) return null
        return start to (start + length - 1L)
    }

    override fun lyrics(track: NeteaseTrack): Lyrics? {
        val cleanTitle = track.name
            .replace(" [Go+ 30s]", "")
            .substringBefore(" (")
            .substringBefore(" [")
            .substringBefore(" - ")
            .trim()
            .ifEmpty { track.name }
        val artist = track.artists.firstOrNull()?.takeIf { !it.equals("SoundCloud", true) }.orEmpty()
        val durSec = (track.durationMs / 1000L).takeIf { it > 0 }

        if (artist.isNotBlank() && durSec != null) {
            val getUrl = "https://lrclib.net/api/get?track_name=${SourceHttp.enc(cleanTitle)}&artist_name=${SourceHttp.enc(artist)}&duration=$durSec"
            fetchLrcLib(getUrl)?.let { return it }
        }
        val queries = listOf(cleanTitle, "$cleanTitle $artist").distinct()
        for (q in queries) {
            if (q.isBlank()) continue
            val bytes = httpGetBytes("https://lrclib.net/api/search?q=${SourceHttp.enc(q)}", "https://lrclib.net/", 2 * 1024 * 1024)
                ?: continue
            val parsed = try { JsonParser().parse(String(bytes, Charsets.UTF_8)) } catch (_: Exception) { continue }
            if (!parsed.isJsonArray) continue
            val arr = parsed.asJsonArray
            for (i in 0 until arr.size()) {
                val obj = arr.get(i).takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val synced = obj.text("syncedLyrics")
                if (synced.isNotBlank()) {
                    val lines = LyricsProvider.parseLrc(synced)
                    if (lines.isNotEmpty()) return Lyrics(lines, "LRCLIB")
                }
            }
        }
        return null
    }

    private fun fetchLrcLib(url: String): Lyrics? {
        val bytes = httpGetBytes(url, "https://lrclib.net/", 2 * 1024 * 1024) ?: return null
        val parsed = try { JsonParser().parse(String(bytes, Charsets.UTF_8)) } catch (_: Exception) { return null }
        if (!parsed.isJsonObject) return null
        val synced = parsed.asJsonObject.text("syncedLyrics")
        if (synced.isBlank()) return null
        val lines = LyricsProvider.parseLrc(synced)
        return if (lines.isEmpty()) null else Lyrics(lines, "LRCLIB")
    }

    private fun ensureClientId(forceRefresh: Boolean): String {
        val now = System.currentTimeMillis()
        if (!forceRefresh && cachedClientId.isNotEmpty() && now - clientIdTimeMs < 6 * 60 * 60 * 1000L) {
            return cachedClientId
        }
        synchronized(clientLock) {
            val now2 = System.currentTimeMillis()
            if (!forceRefresh && cachedClientId.isNotEmpty() && now2 - clientIdTimeMs < 6 * 60 * 60 * 1000L) {
                return cachedClientId
            }
            val htmlBytes = httpGetBytes("https://soundcloud.com/", REFERER, 4 * 1024 * 1024) ?: return cachedClientId
            val html = String(htmlBytes, Charsets.UTF_8)
            val scriptUrls = ArrayList<String>()
            var pos = 0
            val prefix = "https://a-v2.sndcdn.com/assets/"
            while (true) {
                val idx = html.indexOf(prefix, pos)
                if (idx < 0) break
                val endQuote = html.indexOf('"', idx)
                val endApos = html.indexOf('\'', idx)
                val end = listOf(endQuote, endApos).filter { it > idx }.minOrNull() ?: break
                val candidate = html.substring(idx, end)
                if (candidate.endsWith(".js")) scriptUrls.add(candidate)
                pos = end
            }
            val recent = scriptUrls.takeLast(8).reversed()
            for (jsUrl in recent) {
                val jsBytes = httpGetBytes(jsUrl, REFERER, 8 * 1024 * 1024) ?: continue
                val js = String(jsBytes, Charsets.UTF_8)
                val found = extractClientId(js)
                if (found != null) {
                    cachedClientId = found
                    clientIdTimeMs = System.currentTimeMillis()
                    DangoLogger.info("SoundCloud client_id refreshed successfully")
                    return found
                }
            }
            DangoLogger.warn("SoundCloud: could not extract client_id from web assets")
            return cachedClientId
        }
    }

    private fun extractClientId(js: String): String? {
        val markers = listOf("client_id:\"", "client_id:'", "client_id=\"", "client_id='", "client_id=")
        for (marker in markers) {
            var pos = 0
            while (true) {
                val idx = js.indexOf(marker, pos)
                if (idx < 0) break
                val start = idx + marker.length
                var end = start
                while (end < js.length && end - start < 45) {
                    val c = js[end]
                    if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9') end++ else break
                }
                val len = end - start
                if (len in 20..40) return js.substring(start, end)
                pos = start
            }
        }
        return null
    }

    private fun apiGetJson(urlWithoutClientId: String): JsonObject? {
        val cid = ensureClientId(false)
        if (cid.isEmpty()) return null
        val first = apiGetJsonOnce(urlWithoutClientId, cid)
        if (first != null) return first
        val refreshed = ensureClientId(true)
        if (refreshed.isEmpty() || refreshed == cid) return null
        return apiGetJsonOnce(urlWithoutClientId, refreshed)
    }

    private fun apiGetJsonOnce(baseUrl: String, clientId: String): JsonObject? {
        val sep = if ("?" in baseUrl) "&" else "?"
        val fullUrl = "${baseUrl}${sep}client_id=${SourceHttp.enc(clientId)}"
        val conn = URL(fullUrl).openConnection() as HttpURLConnection
        return try {
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 8000
            conn.readTimeout = 15000
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Origin", ORIGIN)
            conn.setRequestProperty("Referer", REFERER)
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("Accept-Encoding", "gzip")
            val code = conn.responseCode
            if (code !in 200..299) {
                DangoLogger.warn("SoundCloud API HTTP {} for {}", code, baseUrl.substringBefore("?"))
                return null
            }
            val raw = conn.inputStream
            val stream = if ("gzip".equals(conn.contentEncoding, true)) GZIPInputStream(raw) else raw
            val text = stream.use { String(it.readBytes(), Charsets.UTF_8) }
            JsonParser().parse(text).takeIf { it.isJsonObject }?.asJsonObject
        } catch (e: Exception) {
            DangoLogger.warn("SoundCloud API error: {}", e.toString())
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
        byteRange: Pair<Long, Long>? = null,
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
                if (byteRange != null) {
                    conn.setRequestProperty("Range", "bytes=${byteRange.first}-${byteRange.second}")
                }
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

    private fun tryLocalScCache(trackId: String, active: () -> Boolean): ByteArray? {
        if (!active()) throw java.util.concurrent.CancellationException()
        val conn = URL("http://127.0.0.1:8787/sc_cache?id=${SourceHttp.enc(trackId)}").openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 400
            conn.readTimeout = 5000
            conn.setRequestProperty("Accept-Encoding", "identity")
            if (conn.responseCode != 200) return null
            val bytes = conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(32768)
                while (true) {
                    if (!active()) throw java.util.concurrent.CancellationException()
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > 64 * 1024 * 1024) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            if (bytes.size >= 10_000 && Mp3Probe.decodable(bytes)) bytes else null
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun tryLocalAacToMp3(trackId: String, aacBytes: ByteArray, active: () -> Boolean): ByteArray? {
        if (!active()) throw java.util.concurrent.CancellationException()
        val conn = URL("http://127.0.0.1:8787/aac2mp3?id=${SourceHttp.enc(trackId)}").openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 500
            conn.readTimeout = 45000
            conn.setFixedLengthStreamingMode(aacBytes.size)
            conn.setRequestProperty("Content-Type", "application/octet-stream")
            conn.setRequestProperty("Accept-Encoding", "identity")
            conn.outputStream.use { it.write(aacBytes) }
            if (!active()) throw java.util.concurrent.CancellationException()
            if (conn.responseCode != 200) return null
            val mp3 = conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(32768)
                while (true) {
                    if (!active()) throw java.util.concurrent.CancellationException()
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > 64 * 1024 * 1024) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            if (mp3.size >= 10_000) mp3 else null
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }
}

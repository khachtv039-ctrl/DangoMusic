package me.sorihiko.dango.music

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import me.sorihiko.dango.DangoLogger
import me.sorihiko.dango.lyrics.Lyrics
import me.sorihiko.dango.lyrics.LyricsProvider
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

object YtMusicSource : MusicSourceApi {
    override val source = MusicSource.YTMUSIC

    private const val WEB_REMIX_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
    private const val VR_UA_165 = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
    private const val VR_UA_171 = "com.google.android.apps.youtube.vr.oculus/1.71.26 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
    private const val TV_UA = "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version"
    private const val TESTSUITE_UA = "com.google.android.youtube/1.9 (Linux; U; Android 11) gzip"

    @Volatile private var cachedVisitorData: String = ""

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
            if (t.isEmpty() || t == "•" || t == "&" || t == "," || t.equals("Bài hát", true) || t.equals("Song", true) || t.equals("Video", true)) continue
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

    private data class ClientProfile(
        val label: String,
        val clientName: String,
        val clientVersion: String,
        val clientId: String,
        val ua: String,
        val vrDevice: Boolean = false,
        val embedded: Boolean = false,
        val androidSdk: Int = 0,
    )

    private val playerProfiles = listOf(
        ClientProfile("VR_165", "ANDROID_VR", "1.65.10", "28", VR_UA_165, vrDevice = true, androidSdk = 32),
        ClientProfile("VR_171", "ANDROID_VR", "1.71.26", "28", VR_UA_171, vrDevice = true, androidSdk = 32),
        ClientProfile("TV_EMB", "TVHTML5_SIMPLY_EMBEDDED_PLAYER", "2.0", "85", TV_UA, embedded = true),
        ClientProfile("TESTSUITE", "ANDROID_TESTSUITE", "1.9", "30", TESTSUITE_UA, androidSdk = 30),
    )

    private fun visitorData(): String {
        val existing = cachedVisitorData
        if (existing.isNotEmpty()) return existing
        val payload = JsonObject().apply {
            add("context", JsonObject().apply {
                add("client", JsonObject().apply {
                    addProperty("clientName", "WEB")
                    addProperty("clientVersion", "2.20250310.00.00")
                })
            })
        }
        val root = postJson("https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false", payload.toString(), WEB_REMIX_UA, emptyMap())
        val vd = root?.get("responseContext")?.takeIf { it.isJsonObject }?.asJsonObject?.text("visitorData").orEmpty()
        if (vd.isNotEmpty()) cachedVisitorData = vd
        return vd
    }

    override fun songUrl(track: NeteaseTrack): NeteaseApi.SongUrl? {
        val vd = visitorData()
        for (p in playerProfiles) {
            val stream = resolveStreamWithProfile(track.nativeId, p, vd)
            if (stream != null) return NeteaseApi.SongUrl(stream.first, false)
        }
        return null
    }

    internal fun loadAudio(track: NeteaseTrack, active: () -> Boolean): KugouMusicSource.LoadedAudio? {
        val vd = visitorData()
        val reasons = ArrayList<String>()

        for (p in playerProfiles) {
            if (!active()) throw java.util.concurrent.CancellationException()
            val resolved = resolveStreamWithProfile(track.nativeId, p, vd)
            if (resolved == null) {
                reasons.add("${p.label}:no-url")
                continue
            }
            val (url, contentLen) = resolved
            val bytes = downloadAudio(url, p.ua, contentLen, active)
            if (!active()) throw java.util.concurrent.CancellationException()
            if (bytes != null && bytes.size >= 10_000) {
                val kind = Mp3Probe.kind(bytes)
                if (kind == "webm-opus" || kind == "ogg-vorbis" || kind == "flac" || kind == "id3" || kind == "mpeg-like") {
                    DangoLogger.info("YT Music loaded via {}", "${p.label} (${bytes.size} bytes, fmt=$kind)")
                    return KugouMusicSource.LoadedAudio(NeteaseApi.SongUrl(url, false), bytes)
                }
                DangoLogger.warn("YT Music rejected format: {}", "${p.label} fmt=$kind size=${bytes.size}")
                reasons.add("${p.label}:fmt=$kind")
            } else {
                reasons.add("${p.label}:dl-fail")
            }
        }

        // Fallback qua API cong khai (Piped / Invidious) neu YouTube chan truc tiep theo IP
        val fallbackStream = resolveViaPublicFallback(track.nativeId, active)
        if (fallbackStream != null) {
            val bytes = downloadAudio(fallbackStream, WEB_REMIX_UA, 0L, active)
            if (!active()) throw java.util.concurrent.CancellationException()
            if (bytes != null && bytes.size >= 10_000 && Mp3Probe.kind(bytes) == "webm-opus") {
                DangoLogger.info("YT Music loaded via public fallback: {} bytes", bytes.size)
                return KugouMusicSource.LoadedAudio(NeteaseApi.SongUrl(fallbackStream, false), bytes)
            }
            reasons.add("fallback:dl-fail")
        }

        val summary = reasons.joinToString(", ")
        DangoLogger.warn("YT Music all sources failed: {}", "${track.nativeId} -> $summary")
        throw SourceAccessException("YT Music failed ($summary)")
    }

    private fun resolveStreamWithProfile(videoId: String, p: ClientProfile, vd: String): Pair<String, Long>? {
        val client = JsonObject().apply {
            addProperty("clientName", p.clientName)
            addProperty("clientVersion", p.clientVersion)
            addProperty("hl", "en")
            addProperty("gl", "US")
            if (vd.isNotEmpty()) addProperty("visitorData", vd)
            if (p.vrDevice) {
                addProperty("deviceMake", "Oculus")
                addProperty("deviceModel", "Quest 3")
                addProperty("osName", "Android")
                addProperty("osVersion", "12L")
            }
            if (p.androidSdk > 0) addProperty("androidSdkVersion", p.androidSdk)
        }
        val context = JsonObject().apply {
            add("client", client)
            if (p.embedded) {
                add("thirdParty", JsonObject().apply {
                    addProperty("embedUrl", "https://www.youtube.com/")
                })
            }
        }
        val payload = JsonObject().apply {
            addProperty("videoId", videoId)
            add("context", context)
            addProperty("contentCheckOk", true)
            addProperty("racyCheckOk", true)
        }
        val headers = HashMap<String, String>()
        headers["X-YouTube-Client-Name"] = p.clientId
        headers["X-YouTube-Client-Version"] = p.clientVersion
        if (vd.isNotEmpty()) headers["X-Goog-Visitor-Id"] = vd
        if (p.embedded) {
            headers["Origin"] = "https://www.youtube.com"
            headers["Referer"] = "https://www.youtube.com/"
        }

        val root = postJson("https://www.youtube.com/youtubei/v1/player?prettyPrint=false", payload.toString(), p.ua, headers)
            ?: return null

        val status = root.get("playabilityStatus")?.takeIf { it.isJsonObject }?.asJsonObject?.text("status").orEmpty()
        val formats = root.get("streamingData")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("adaptiveFormats")?.takeIf { it.isJsonArray }?.asJsonArray
        if (formats == null) {
            val reason = root.get("playabilityStatus")?.takeIf { it.isJsonObject }?.asJsonObject?.text("reason").orEmpty()
            DangoLogger.warn("YT Music no streamingData: {}", "${p.label} status=$status reason=$reason")
            return null
        }

        val preferredItags = listOf(251L, 250L, 249L)
        val candidates = ArrayList<Triple<Long, String, Long>>()
        for (i in 0 until formats.size()) {
            val f = formats.get(i).takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val url = f.text("url")
            if (url.isBlank()) continue
            val mime = f.text("mimeType")
            val itag = f.number("itag")
            val clen = f.text("contentLength").toLongOrNull() ?: 0L
            if (itag in preferredItags || (mime.contains("audio/webm", true) && mime.contains("opus", true))) {
                candidates.add(Triple(itag, url, clen))
            }
        }
        if (candidates.isEmpty()) {
            DangoLogger.warn("YT Music 0 webm formats: {}", "${p.label} status=$status total=${formats.size()}")
            return null
        }
        for (target in preferredItags) {
            candidates.firstOrNull { it.first == target }?.let { return it.second to it.third }
        }
        val first = candidates.first()
        return first.second to first.third
    }

    private fun resolveViaPublicFallback(videoId: String, active: () -> Boolean): String? {
        val pipedBases = listOf(
            "https://api.piped.private.coffee",
            "https://pipedapi.kavin.rocks",
        )
        for (base in pipedBases) {
            if (!active()) throw java.util.concurrent.CancellationException()
            val bytes = downloadSimple("$base/streams/$videoId", WEB_REMIX_UA, 2 * 1024 * 1024, active) ?: continue
            val parsed = try { JsonParser().parse(String(bytes, Charsets.UTF_8)) } catch (_: Exception) { continue }
            if (!parsed.isJsonObject) continue
            val streams = parsed.asJsonObject.get("audioStreams")?.takeIf { it.isJsonArray }?.asJsonArray ?: continue
            var bestUrl = ""
            var bestBitrate = -1L
            for (i in 0 until streams.size()) {
                val s = streams.get(i).takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val mime = s.text("mimeType")
                val url = s.text("url")
                if (url.isNotBlank() && mime.contains("webm", true)) {
                    val br = s.number("bitrate")
                    if (br > bestBitrate) {
                        bestBitrate = br
                        bestUrl = url
                    }
                }
            }
            if (bestUrl.isNotBlank()) return bestUrl
        }
        val invBases = listOf(
            "https://inv.nadeko.net",
            "https://yewtu.be",
        )
        for (base in invBases) {
            if (!active()) throw java.util.concurrent.CancellationException()
            val bytes = downloadSimple("$base/api/v1/videos/$videoId?fields=adaptiveFormats", WEB_REMIX_UA, 2 * 1024 * 1024, active) ?: continue
            val parsed = try { JsonParser().parse(String(bytes, Charsets.UTF_8)) } catch (_: Exception) { continue }
            if (!parsed.isJsonObject) continue
            val formats = parsed.asJsonObject.get("adaptiveFormats")?.takeIf { it.isJsonArray }?.asJsonArray ?: continue
            for (i in 0 until formats.size()) {
                val f = formats.get(i).takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val type = f.text("type")
                val url = f.text("url")
                if (url.isNotBlank() && type.contains("audio/webm", true) && type.contains("opus", true)) {
                    return url
                }
            }
        }
        return null
    }

    override fun lyrics(track: NeteaseTrack): Lyrics? {
        val artist = track.artists.firstOrNull().orEmpty()
        val durSec = (track.durationMs / 1000L).takeIf { it > 0 }
        val getUrl = buildString {
            append("https://lrclib.net/api/get?track_name=").append(SourceHttp.enc(track.name))
            if (artist.isNotBlank()) append("&artist_name=").append(SourceHttp.enc(artist))
            if (durSec != null) append("&duration=").append(durSec)
        }
        fetchLrcLib(getUrl)?.let { return it }
        val q = (track.name + " " + artist).trim()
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
            val code = conn.responseCode
            if (code !in 200..299) {
                DangoLogger.warn("YT Music POST HTTP {}", "$code (${url.substringBefore("?")})")
                return null
            }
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

    private fun downloadAudio(url: String, ua: String, expectedLen: Long, active: () -> Boolean, maxBytes: Int = 64 * 1024 * 1024): ByteArray? {
        val chunked = downloadChunked(url, ua, expectedLen, active, maxBytes)
        if (chunked != null && chunked.size >= 10_000) return chunked
        if (!active()) throw java.util.concurrent.CancellationException()
        return downloadSimple(url, ua, maxBytes, active)
    }

    private fun downloadChunked(url: String, ua: String, expectedLen: Long, active: () -> Boolean, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        var offset = 0L
        var total = expectedLen
        val chunkSize = 2L * 1024L * 1024L

        while (offset < maxBytes) {
            if (!active()) throw java.util.concurrent.CancellationException()
            val end = if (total > 0) minOf(offset + chunkSize - 1, total - 1) else offset + chunkSize - 1
            val requestedBytes = end - offset + 1
            var current = URL(url)
            var gotChunk = false
            var done = false

            for (hop in 0 until 5) {
                val conn = current.openConnection() as HttpURLConnection
                try {
                    conn.instanceFollowRedirects = false
                    conn.connectTimeout = 8000
                    conn.readTimeout = 20000
                    conn.setRequestProperty("User-Agent", ua)
                    conn.setRequestProperty("Accept-Encoding", "identity")
                    conn.setRequestProperty("Range", "bytes=$offset-$end")
                    val code = conn.responseCode
                    if (code in 300..399) {
                        val loc = conn.getHeaderField("Location") ?: return null
                        current = URL(current, loc)
                        continue
                    }
                    if (code == 206 || code == 200) {
                        val contentRange = conn.getHeaderField("Content-Range")
                        if (contentRange != null && "/" in contentRange) {
                            contentRange.substringAfter("/").toLongOrNull()?.let { if (it > 0) total = it }
                        }
                        var readThisChunk = 0L
                        conn.inputStream.use { input ->
                            val buf = ByteArray(16384)
                            while (true) {
                                if (!active()) throw java.util.concurrent.CancellationException()
                                val n = input.read(buf)
                                if (n < 0) break
                                if (out.size() + n > maxBytes) return null
                                out.write(buf, 0, n)
                                readThisChunk += n
                            }
                        }
                        offset += readThisChunk
                        gotChunk = true
                        if (code == 200 || readThisChunk == 0L || (total > 0 && offset >= total) || (total <= 0 && readThisChunk < requestedBytes)) {
                            done = true
                        }
                        break
                    }
                    DangoLogger.warn("YT Music chunked HTTP {}", "$code at offset $offset")
                    return null
                } catch (e: java.util.concurrent.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    DangoLogger.warn("YT Music chunked error: {}", e.toString())
                    return null
                } finally {
                    conn.disconnect()
                }
            }
            if (!gotChunk) return null
            if (done) break
        }
        return if (out.size() > 0) out.toByteArray() else null
    }

    private fun downloadSimple(url: String, ua: String, maxBytes: Int = 64 * 1024 * 1024, active: () -> Boolean = { true }): ByteArray? {
        var current = URL(url)
        for (hop in 0 until 6) {
            if (!active()) throw java.util.concurrent.CancellationException()
            val conn = current.openConnection() as HttpURLConnection
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 7000
                conn.readTimeout = 15000
                conn.setRequestProperty("User-Agent", ua)
                conn.setRequestProperty("Accept-Encoding", "identity")
                val code = conn.responseCode
                if (code in 300..399) {
                    current = URL(current, conn.getHeaderField("Location") ?: return null)
                    continue
                }
                if (code !in 200..299) {
                    DangoLogger.warn("YT Music GET HTTP {}", "$code (${current.host})")
                    return null
                }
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
}

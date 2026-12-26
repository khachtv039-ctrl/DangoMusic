package me.sorihiko.dango.music

import me.sorihiko.dango.DangoLogger
import net.sourceforge.jaad.aac.Decoder
import net.sourceforge.jaad.aac.SampleBuffer
import java.io.ByteArrayOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

internal class AacAudioDecoder(bytes: ByteArray) : AudioDecoder {
    private val asc: ByteArray
    private val frames: List<ByteArray>
    private val decoder: Decoder
    private val sampleBuffer = SampleBuffer()
    private var index = 0
    private var frameMs: Float
    private var syncReads = 0

    @Volatile private var closed = false
    private var predecodeStarted = false
    private var predecodeThread: Thread? = null
    private val queue = ArrayBlockingQueue<Any>(64)

    private var decodedFrames = 0
    private var errorFrames = 0
    private var zeroFrames = 0
    private var seenSound = false
    private var firstErrorMsg = ""
    private var totalDecodeNanos = 0L
    private var maxDecodeNanos = 0L

    init {
        val parsed = when {
            isMp4(bytes) -> parseMp4(bytes)
            isMpegTs(bytes) -> parseAdts(demuxMpegTs(bytes))
            else -> parseAdts(bytes)
        }
        asc = parsed.first
        frames = parsed.second
        if (frames.isEmpty()) throw IllegalStateException("No AAC audio frames found")
        val estRate = sampleRateFromAsc(asc)
        frameMs = 1024f * 1000f / estRate
        decoder = Decoder(asc)
    }

    private fun decodeNextChunk(): AudioDecoder.Frame? {
        var rate = 0
        var channels = 0
        var chunkCount = 0
        var combined: ShortArray? = null
        var combinedLen = 0
        val batchSize = 2

        while (index < frames.size && chunkCount < batchSize && !closed) {
            val frame = frames[index++]
            if (frame.isEmpty()) continue
            val t0 = System.nanoTime()
            try {
                decoder.decodeFrame(frame, sampleBuffer)
                val dt = System.nanoTime() - t0
                totalDecodeNanos += dt
                if (dt > maxDecodeNanos) maxDecodeNanos = dt
                decodedFrames++
            } catch (e: Exception) {
                errorFrames++
                if (firstErrorMsg.isEmpty()) {
                    firstErrorMsg = "${e.javaClass.simpleName}: ${e.message}"
                    DangoLogger.warn("AacAudioDecoder frame {} error: {}", index - 1, firstErrorMsg)
                }
                continue
            }
            val raw = sampleBuffer.data ?: continue
            if (raw.size < 2) continue
            val r = sampleBuffer.sampleRate
            val ch = sampleBuffer.channels
            if (r !in 8000..192000 || ch !in 1..2) continue
            if (rate == 0) {
                rate = r
                channels = ch
                frameMs = (raw.size / 2) * 1000f / (r * ch)
            } else if (r != rate || ch != channels) {
                index--
                break
            }

            val sampleCount = raw.size / 2
            if (combined == null) {
                combined = ShortArray(sampleCount * batchSize)
            } else if (combinedLen + sampleCount > combined.size) {
                combined = combined.copyOf(combinedLen + sampleCount)
            }
            val dst = combined
            var peak = 0
            if (sampleBuffer.isBigEndian) {
                for (i in 0 until sampleCount) {
                    val v = (((raw[i * 2].toInt() and 0xFF) shl 8) or (raw[i * 2 + 1].toInt() and 0xFF)).toShort()
                    dst[combinedLen + i] = v
                    val a = if (v < 0) -v.toInt() else v.toInt()
                    if (a > peak) peak = a
                }
            } else {
                for (i in 0 until sampleCount) {
                    val v = ((raw[i * 2].toInt() and 0xFF) or ((raw[i * 2 + 1].toInt() and 0xFF) shl 8)).toShort()
                    dst[combinedLen + i] = v
                    val a = if (v < 0) -v.toInt() else v.toInt()
                    if (a > peak) peak = a
                }
            }
            if (peak > 8) {
                seenSound = true
            } else if (seenSound) {
                zeroFrames++
            }
            combinedLen += sampleCount
            chunkCount++
        }

        val out = combined ?: return null
        if (combinedLen <= 0 || rate <= 0 || channels <= 0) return null
        return AudioDecoder.Frame(out, combinedLen, rate, channels)
    }

    private fun startPredecode() {
        predecodeStarted = true
        val worker = Thread({
            try {
                while (!closed) {
                    val chunk = decodeNextChunk()
                    if (chunk == null) {
                        queue.put(EOF_MARKER)
                        break
                    }
                    queue.put(chunk)
                }
            } catch (_: InterruptedException) {
            } catch (t: Throwable) {
                DangoLogger.warn("AacAudioDecoder predecode stopped: {}", t.toString())
                try { queue.offer(EOF_MARKER) } catch (_: Exception) {}
            }
        }, "Dango-AacPredecode")
        worker.isDaemon = true
        worker.priority = (Thread.NORM_PRIORITY + 1).coerceAtMost(Thread.MAX_PRIORITY)
        predecodeThread = worker
        worker.start()
    }

    override fun read(): AudioDecoder.Frame? {
        if (closed) return null
        if (!predecodeStarted) {
            if (syncReads < 2) {
                syncReads++
                return decodeNextChunk()
            }
            startPredecode()
        }
        while (!closed) {
            val item = try {
                queue.poll(250, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                return null
            } ?: continue
            if (item === EOF_MARKER) return null
            return item as AudioDecoder.Frame
        }
        return null
    }

    override fun skipTo(ms: Long, active: () -> Boolean): Float {
        if (ms <= 0L) return 0f
        var skipped = 0f
        while (skipped + frameMs <= ms && index < frames.size && active()) {
            index++
            skipped += frameMs
        }
        return skipped
    }

    override fun close() {
        if (closed) return
        closed = true
        predecodeThread?.interrupt()
        queue.clear()
        if (decodedFrames > 20) {
            val avgMs = (totalDecodeNanos / 1_000_000.0) / decodedFrames
            val maxMs = maxDecodeNanos / 1_000_000.0
            DangoLogger.info(
                "AacAudioDecoder stats [de.sfuhrm:jaad:0.8.7]: {}",
                String.format(
                    java.util.Locale.ROOT,
                    "decoded=%d errors=%d zeroFrames=%d avgMs=%.2f maxMs=%.2f",
                    decodedFrames,
                    errorFrames,
                    zeroFrames,
                    avgMs,
                    maxMs,
                ),
            )
        }
    }

    companion object {
        private val EOF_MARKER = Any()
        private val SAMPLE_RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

        private fun sampleRateFromAsc(asc: ByteArray): Int {
            if (asc.size < 2) return 44100
            val freqIdx = ((asc[0].toInt() and 0x07) shl 1) or ((asc[1].toInt() and 0x80) ushr 7)
            return if (freqIdx in SAMPLE_RATES.indices) SAMPLE_RATES[freqIdx] else 44100
        }

        fun isMp4(b: ByteArray): Boolean =
            b.size >= 8 && b[4].toInt() == 'f'.code && b[5].toInt() == 't'.code && b[6].toInt() == 'y'.code && b[7].toInt() == 'p'.code

        fun isMpegTs(b: ByteArray): Boolean =
            b.size >= 376 && (b[0].toInt() and 0xFF) == 0x47 && (b[188].toInt() and 0xFF) == 0x47

        fun isAdts(b: ByteArray): Boolean {
            val pos = skipLeadingId3(b, 0)
            return isAdtsFrameAt(b, pos)
        }

        private fun skipLeadingId3(b: ByteArray, start: Int): Int {
            var pos = start
            while (pos + 10 <= b.size && b[pos].toInt() == 'I'.code && b[pos + 1].toInt() == 'D'.code && b[pos + 2].toInt() == '3'.code) {
                val size = ((b[pos + 6].toInt() and 0x7F) shl 21) or
                    ((b[pos + 7].toInt() and 0x7F) shl 14) or
                    ((b[pos + 8].toInt() and 0x7F) shl 7) or
                    (b[pos + 9].toInt() and 0x7F)
                val next = pos + 10 + size
                if (next <= pos || next > b.size) break
                pos = next
            }
            return pos
        }

        private fun isAdtsFrameAt(b: ByteArray, pos: Int): Boolean {
            if (pos + 7 > b.size) return false
            val b0 = b[pos].toInt() and 0xFF
            val b1 = b[pos + 1].toInt() and 0xFF
            if (b0 != 0xFF || (b1 and 0xF6) != 0xF0) return false
            val freqIdx = (b[pos + 2].toInt() and 0x3C) ushr 2
            if (freqIdx >= SAMPLE_RATES.size) return false
            val frameLen = ((b[pos + 3].toInt() and 0x03) shl 11) or
                ((b[pos + 4].toInt() and 0xFF) shl 3) or
                ((b[pos + 5].toInt() and 0xE0) ushr 5)
            if (frameLen < 7 || pos + frameLen > b.size) return false
            if (pos + frameLen + 2 <= b.size) {
                val n0 = b[pos + frameLen].toInt() and 0xFF
                val n1 = b[pos + frameLen + 1].toInt() and 0xFF
                if (n0 == 0xFF && (n1 and 0xF6) == 0xF0) return true
                val afterId3 = skipLeadingId3(b, pos + frameLen)
                if (afterId3 + 2 <= b.size && (b[afterId3].toInt() and 0xFF) == 0xFF && (b[afterId3 + 1].toInt() and 0xF6) == 0xF0) return true
                return false
            }
            return true
        }

        private fun demuxMpegTs(b: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            var audioPid = -1
            var pos = 0
            while (pos + 188 <= b.size) {
                if ((b[pos].toInt() and 0xFF) != 0x47) {
                    pos++
                    continue
                }
                val pusi = (b[pos + 1].toInt() and 0x40) != 0
                val pid = ((b[pos + 1].toInt() and 0x1F) shl 8) or (b[pos + 2].toInt() and 0xFF)
                val afc = (b[pos + 3].toInt() and 0x30) ushr 4
                var offset = pos + 4
                if (afc == 2 || afc == 0) {
                    pos += 188
                    continue
                }
                if (afc == 3) {
                    val adaptLen = b[offset].toInt() and 0xFF
                    offset += 1 + adaptLen
                }
                val packetEnd = pos + 188
                if (offset < packetEnd && pid != 0 && pid != 0x1FFF) {
                    if (pusi && offset + 9 <= packetEnd &&
                        b[offset].toInt() == 0 && b[offset + 1].toInt() == 0 && b[offset + 2].toInt() == 1
                    ) {
                        val streamId = b[offset + 3].toInt() and 0xFF
                        if (streamId in 0xC0..0xDF) {
                            if (audioPid < 0) audioPid = pid
                            if (pid == audioPid) {
                                val pesHeaderLen = b[offset + 8].toInt() and 0xFF
                                val payloadStart = offset + 9 + pesHeaderLen
                                if (payloadStart < packetEnd) {
                                    out.write(b, payloadStart, packetEnd - payloadStart)
                                }
                            }
                        }
                    } else if (audioPid == pid) {
                        out.write(b, offset, packetEnd - offset)
                    }
                }
                pos += 188
            }
            return out.toByteArray()
        }

        private fun parseAdts(b: ByteArray): Pair<ByteArray, List<ByteArray>> {
            val frames = ArrayList<ByteArray>(4096)
            var asc: ByteArray? = null
            var pos = 0
            val len = b.size
            while (pos + 7 <= len) {
                pos = skipLeadingId3(b, pos)
                if (pos + 7 > len) break
                val b0 = b[pos].toInt() and 0xFF
                val b1 = b[pos + 1].toInt() and 0xFF
                if (b0 != 0xFF || (b1 and 0xF6) != 0xF0) {
                    pos++
                    continue
                }
                val protectionAbsent = (b1 and 0x01) != 0
                val headerLen = if (protectionAbsent) 7 else 9
                val frameLen = ((b[pos + 3].toInt() and 0x03) shl 11) or
                    ((b[pos + 4].toInt() and 0xFF) shl 3) or
                    ((b[pos + 5].toInt() and 0xE0) ushr 5)
                if (frameLen <= headerLen || pos + frameLen > len) {
                    pos++
                    continue
                }
                if (asc == null) {
                    val profile = ((b[pos + 2].toInt() and 0xC0) ushr 6) + 1
                    val freqIdx = (b[pos + 2].toInt() and 0x3C) ushr 2
                    val chanCfg = ((b[pos + 2].toInt() and 0x01) shl 2) or ((b[pos + 3].toInt() and 0xC0) ushr 6)
                    asc = byteArrayOf(
                        ((profile shl 3) or (freqIdx ushr 1)).toByte(),
                        (((freqIdx and 1) shl 7) or (chanCfg shl 3)).toByte(),
                    )
                }
                frames.add(b.copyOfRange(pos + headerLen, pos + frameLen))
                pos += frameLen
            }
            return (asc ?: byteArrayOf(0x12, 0x10)) to frames
        }

        private fun readU32(b: ByteArray, o: Int): Long =
            ((b[o].toLong() and 0xFF) shl 24) or
                ((b[o + 1].toLong() and 0xFF) shl 16) or
                ((b[o + 2].toLong() and 0xFF) shl 8) or
                (b[o + 3].toLong() and 0xFF)

        private fun readU64(b: ByteArray, o: Int): Long =
            (readU32(b, o) shl 32) or (readU32(b, o + 4) and 0xFFFFFFFFL)

        private fun boxType(b: ByteArray, o: Int): String =
            String(byteArrayOf(b[o], b[o + 1], b[o + 2], b[o + 3]), Charsets.ISO_8859_1)

        private fun parseMp4(b: ByteArray): Pair<ByteArray, List<ByteArray>> {
            var asc: ByteArray? = null
            var trexDefaultSize = 0
            var stszSizes: IntArray? = null
            var chunkOffsets: LongArray? = null
            var stscEntries: List<Triple<Int, Int, Int>>? = null

            val frames = ArrayList<ByteArray>(8192)
            var pendingSizes: IntArray? = null
            var pendingMoofStart = -1
            var pendingDataOffset: Int? = null

            fun walkMoov(start: Int, end: Int) {
                var p = start
                while (p + 8 <= end) {
                    var sz = readU32(b, p)
                    val type = boxType(b, p + 4)
                    var hdr = 8
                    if (sz == 1L && p + 16 <= end) {
                        sz = readU64(b, p + 8)
                        hdr = 16
                    } else if (sz == 0L) {
                        sz = (end - p).toLong()
                    }
                    if (sz < hdr || p + sz > end) break
                    val payload = p + hdr
                    val boxEnd = (p + sz).toInt()
                    when (type) {
                        "trak", "mdia", "minf", "stbl", "mvex" -> walkMoov(payload, boxEnd)
                        "stsd" -> if (payload + 8 <= boxEnd) walkMoov(payload + 8, boxEnd)
                        "mp4a" -> {
                            val childStart = payload + 28
                            if (childStart < boxEnd) walkMoov(childStart, boxEnd)
                            if (asc == null) asc = scanEsdsInRange(b, payload, boxEnd)
                        }
                        "esds" -> if (asc == null && payload + 4 < boxEnd) {
                            asc = extractAscFromEsds(b, payload + 4, boxEnd)
                        }
                        "trex" -> if (payload + 20 <= boxEnd) {
                            trexDefaultSize = readU32(b, payload + 16).toInt()
                        }
                        "stsz" -> if (payload + 12 <= boxEnd) {
                            val uniform = readU32(b, payload + 4).toInt()
                            val count = readU32(b, payload + 8).toInt()
                            if (count in 1..200000) {
                                val arr = IntArray(count)
                                if (uniform > 0) {
                                    arr.fill(uniform)
                                } else {
                                    var sp = payload + 12
                                    for (i in 0 until count) {
                                        if (sp + 4 > boxEnd) break
                                        arr[i] = readU32(b, sp).toInt()
                                        sp += 4
                                    }
                                }
                                stszSizes = arr
                            }
                        }
                        "stco" -> if (payload + 8 <= boxEnd) {
                            val count = readU32(b, payload + 4).toInt()
                            if (count in 1..200000) {
                                val arr = LongArray(count)
                                var sp = payload + 8
                                for (i in 0 until count) {
                                    if (sp + 4 > boxEnd) break
                                    arr[i] = readU32(b, sp)
                                    sp += 4
                                }
                                chunkOffsets = arr
                            }
                        }
                        "co64" -> if (payload + 8 <= boxEnd) {
                            val count = readU32(b, payload + 4).toInt()
                            if (count in 1..200000) {
                                val arr = LongArray(count)
                                var sp = payload + 8
                                for (i in 0 until count) {
                                    if (sp + 8 > boxEnd) break
                                    arr[i] = readU64(b, sp)
                                    sp += 8
                                }
                                chunkOffsets = arr
                            }
                        }
                        "stsc" -> if (payload + 8 <= boxEnd) {
                            val count = readU32(b, payload + 4).toInt()
                            if (count in 1..200000) {
                                val list = ArrayList<Triple<Int, Int, Int>>(count)
                                var sp = payload + 8
                                for (i in 0 until count) {
                                    if (sp + 12 > boxEnd) break
                                    list.add(Triple(readU32(b, sp).toInt(), readU32(b, sp + 4).toInt(), readU32(b, sp + 8).toInt()))
                                    sp += 12
                                }
                                stscEntries = list
                            }
                        }
                    }
                    p = boxEnd
                }
            }

            fun parseMoof(moofStart: Int, start: Int, end: Int) {
                var defaultSampleSize = trexDefaultSize
                val sizesList = ArrayList<Int>()
                var dataOffset: Int? = null

                fun walkTraf(tStart: Int, tEnd: Int) {
                    var p = tStart
                    while (p + 8 <= tEnd) {
                        var sz = readU32(b, p)
                        val type = boxType(b, p + 4)
                        var hdr = 8
                        if (sz == 1L && p + 16 <= tEnd) {
                            sz = readU64(b, p + 8)
                            hdr = 16
                        }
                        if (sz < hdr || p + sz > tEnd) break
                        val payload = p + hdr
                        val boxEnd = (p + sz).toInt()
                        when (type) {
                            "traf" -> walkTraf(payload, boxEnd)
                            "tfhd" -> if (payload + 8 <= boxEnd) {
                                val flags = (readU32(b, payload) and 0xFFFFFFL).toInt()
                                var fp = payload + 8
                                if ((flags and 0x000001) != 0) fp += 8
                                if ((flags and 0x000002) != 0) fp += 4
                                if ((flags and 0x000008) != 0) fp += 4
                                if ((flags and 0x000010) != 0 && fp + 4 <= boxEnd) {
                                    defaultSampleSize = readU32(b, fp).toInt()
                                }
                            }
                            "trun" -> if (payload + 8 <= boxEnd) {
                                val flags = (readU32(b, payload) and 0xFFFFFFL).toInt()
                                val count = readU32(b, payload + 4).toInt()
                                var fp = payload + 8
                                if ((flags and 0x000001) != 0 && fp + 4 <= boxEnd) {
                                    val doff = readU32(b, fp).toInt()
                                    if (dataOffset == null) dataOffset = doff
                                    fp += 4
                                }
                                if ((flags and 0x000004) != 0) fp += 4
                                val hasDur = (flags and 0x000100) != 0
                                val hasSize = (flags and 0x000200) != 0
                                val hasFlags = (flags and 0x000400) != 0
                                val hasCts = (flags and 0x000800) != 0
                                for (i in 0 until count.coerceAtMost(100000)) {
                                    if (hasDur) fp += 4
                                    val sSize = if (hasSize && fp + 4 <= boxEnd) {
                                        val v = readU32(b, fp).toInt()
                                        fp += 4
                                        v
                                    } else {
                                        defaultSampleSize
                                    }
                                    if (hasFlags) fp += 4
                                    if (hasCts) fp += 4
                                    if (sSize > 0) sizesList.add(sSize)
                                }
                            }
                        }
                        p = boxEnd
                    }
                }

                walkTraf(start, end)
                pendingMoofStart = moofStart
                pendingDataOffset = dataOffset
                pendingSizes = if (sizesList.isNotEmpty()) sizesList.toIntArray() else null
            }

            var pos = 0
            val len = b.size
            while (pos + 8 <= len) {
                var sz = readU32(b, pos)
                val type = boxType(b, pos + 4)
                var hdr = 8
                if (sz == 1L && pos + 16 <= len) {
                    sz = readU64(b, pos + 8)
                    hdr = 16
                } else if (sz == 0L) {
                    sz = (len - pos).toLong()
                }
                if (sz < hdr || pos + sz > len) break
                val payload = pos + hdr
                val boxEnd = (pos + sz).toInt()
                when (type) {
                    "moov" -> walkMoov(payload, boxEnd)
                    "moof" -> parseMoof(pos, payload, boxEnd)
                    "mdat" -> {
                        val sizes = pendingSizes
                        if (sizes != null) {
                            var sp = payload
                            val dOff = pendingDataOffset
                            if (dOff != null && pendingMoofStart >= 0) {
                                val cand = pendingMoofStart + dOff
                                if (cand in payload until boxEnd) sp = cand
                            }
                            for (s in sizes) {
                                if (s <= 0 || sp + s > boxEnd) break
                                frames.add(b.copyOfRange(sp, sp + s))
                                sp += s
                            }
                            pendingSizes = null
                            pendingDataOffset = null
                            pendingMoofStart = -1
                        }
                    }
                }
                pos = boxEnd
            }

            if (frames.isEmpty() && stszSizes != null && chunkOffsets != null && stscEntries != null) {
                val sizes = stszSizes!!
                val offsets = chunkOffsets!!
                val stsc = stscEntries!!
                var sampleIdx = 0
                for (chunkIdx in offsets.indices) {
                    val chunkNum = chunkIdx + 1
                    var samplesPerChunk = 1
                    for (e in stsc) {
                        if (e.first <= chunkNum) samplesPerChunk = e.second else break
                    }
                    var off = offsets[chunkIdx].toInt()
                    for (j in 0 until samplesPerChunk) {
                        if (sampleIdx >= sizes.size) break
                        val s = sizes[sampleIdx++]
                        if (s > 0 && off >= 0 && off + s <= len) {
                            frames.add(b.copyOfRange(off, off + s))
                        }
                        off += s
                    }
                }
            }

            return (asc ?: byteArrayOf(0x12, 0x10)) to frames
        }

        private fun scanEsdsInRange(b: ByteArray, start: Int, end: Int): ByteArray? {
            var p = start
            while (p + 12 <= end) {
                if (b[p].toInt() == 'e'.code && b[p + 1].toInt() == 's'.code && b[p + 2].toInt() == 'd'.code && b[p + 3].toInt() == 's'.code) {
                    val res = extractAscFromEsds(b, p + 8, end)
                    if (res != null) return res
                }
                p++
            }
            return null
        }

        private fun extractAscFromEsds(b: ByteArray, start: Int, end: Int): ByteArray? {
            var p = start
            fun readDescLen(): Int {
                var len = 0
                var count = 0
                while (p < end && count < 4) {
                    val v = b[p++].toInt() and 0xFF
                    len = (len shl 7) or (v and 0x7F)
                    count++
                    if ((v and 0x80) == 0) break
                }
                return len
            }
            while (p + 2 < end) {
                val tag = b[p++].toInt() and 0xFF
                val descLen = readDescLen()
                if (descLen <= 0 || p + descLen > end) break
                when (tag) {
                    0x03 -> {
                        if (p + 3 > end) return null
                        val flags = b[p + 2].toInt() and 0xFF
                        p += 3
                        if ((flags and 0x80) != 0) p += 2
                        if ((flags and 0x40) != 0 && p < end) p += 1 + (b[p].toInt() and 0xFF)
                        if ((flags and 0x20) != 0) p += 2
                    }
                    0x04 -> p += 13
                    0x05 -> return b.copyOfRange(p, p + descLen)
                    else -> p += descLen
                }
            }
            return null
        }
    }
}

package me.sorihiko.dango.music

import io.github.jaredmdobson.concentus.OpusDecoder

internal class WebmOpusDecoder(private val data: ByteArray) : AudioDecoder {
    private val packets = extractPackets(data)
    private var index = 0
    private val decoder = OpusDecoder(48000, 2)
    private val pcmBuf = ShortArray(5760 * 2)

    override fun read(): AudioDecoder.Frame? {
        while (index < packets.size) {
            val pkt = packets[index++]
            if (pkt.isEmpty()) continue
            val samples = try {
                decoder.decode(pkt, 0, pkt.size, pcmBuf, 0, 5760, false)
            } catch (_: Exception) {
                continue
            }
            if (samples > 0) {
                val len = samples * 2
                return AudioDecoder.Frame(pcmBuf.copyOf(len), len, 48000, 2)
            }
        }
        return null
    }

    override fun skipTo(ms: Long, active: () -> Boolean): Float {
        var skipped = 0f
        while (skipped < ms && index < packets.size && active()) {
            val pkt = packets[index++]
            val frameMs = opusPacketMs(pkt)
            skipped += frameMs
        }
        return skipped
    }

    override fun close() {}

    companion object {
        private val CONTAINERS = setOf(0x18538067L, 0x1F43B675L, 0xA0L)

        private fun opusPacketMs(pkt: ByteArray): Float {
            if (pkt.isEmpty()) return 20f
            val toc = pkt[0].toInt() and 0xFF
            val config = toc shr 3
            val frameSizeMs = when {
                config < 12 -> when (config and 3) { 0 -> 10f; 1 -> 20f; 2 -> 40f; else -> 60f }
                config < 16 -> if ((config and 1) == 0) 10f else 20f
                else -> when (config and 3) { 0 -> 2.5f; 1 -> 5f; 2 -> 10f; else -> 20f }
            }
            val c = toc and 3
            val count = when (c) {
                0 -> 1
                1, 2 -> 2
                else -> if (pkt.size > 1) (pkt[1].toInt() and 0x3F).coerceAtLeast(1) else 1
            }
            return frameSizeMs * count
        }

        private fun extractPackets(buf: ByteArray): List<ByteArray> {
            val out = ArrayList<ByteArray>(4096)
            var pos = 0
            val len = buf.size

            fun readId(): Pair<Long, Int>? {
                if (pos >= len) return null
                val first = buf[pos].toInt() and 0xFF
                if (first == 0) return null
                var mask = 0x80
                var width = 1
                while (width <= 4 && (first and mask) == 0) {
                    mask = mask shr 1
                    width++
                }
                if (width > 4 || pos + width > len) return null
                var v = 0L
                for (i in 0 until width) v = (v shl 8) or (buf[pos + i].toLong() and 0xFFL)
                return v to width
            }

            fun readVint(offset: Int): Triple<Long, Int, Boolean>? {
                if (offset >= len) return null
                val first = buf[offset].toInt() and 0xFF
                if (first == 0) return null
                var mask = 0x80
                var width = 1
                while (width <= 8 && (first and mask) == 0) {
                    mask = mask shr 1
                    width++
                }
                if (width > 8 || offset + width > len) return null
                var v = (first and (mask - 1)).toLong()
                var allOnes = (first and (mask - 1)) == (mask - 1)
                for (i in 1 until width) {
                    val b = buf[offset + i].toInt() and 0xFF
                    if (b != 0xFF) allOnes = false
                    v = (v shl 8) or b.toLong()
                }
                return Triple(v, width, allOnes)
            }

            while (pos < len) {
                val idPair = readId() ?: break
                val id = idPair.first
                pos += idPair.second
                val sizeTriple = readVint(pos) ?: break
                val size = sizeTriple.first
                pos += sizeTriple.second
                val unknown = sizeTriple.third

                if (id in CONTAINERS) {
                    continue
                }
                if (unknown || size < 0 || pos + size > len) break
                val end = pos + size.toInt()
                if (id == 0xA3L || id == 0xA1L) {
                    parseBlock(buf, pos, end, out)
                }
                pos = end
            }
            return out
        }

        private fun parseBlock(buf: ByteArray, start: Int, end: Int, out: MutableList<ByteArray>) {
            var p = start
            if (p >= end) return
            val first = buf[p].toInt() and 0xFF
            var mask = 0x80
            var width = 1
            while (width <= 8 && (first and mask) == 0) {
                mask = mask shr 1
                width++
            }
            p += width + 2
            if (p >= end) return
            val flags = buf[p++].toInt() and 0xFF
            val lacing = (flags shr 1) and 0x03
            if (lacing == 0) {
                if (p < end) out.add(buf.copyOfRange(p, end))
                return
            }
            if (p >= end) return
            val frameCount = (buf[p++].toInt() and 0xFF) + 1
            if (lacing == 2) {
                val frameLen = (end - p) / frameCount
                if (frameLen > 0) {
                    for (i in 0 until frameCount) {
                        val s = p + i * frameLen
                        if (s + frameLen <= end) out.add(buf.copyOfRange(s, s + frameLen))
                    }
                }
            } else if (lacing == 1) {
                val sizes = IntArray(frameCount)
                var total = 0
                for (i in 0 until frameCount - 1) {
                    var sz = 0
                    while (p < end) {
                        val b = buf[p++].toInt() and 0xFF
                        sz += b
                        if (b < 255) break
                    }
                    sizes[i] = sz
                    total += sz
                }
                sizes[frameCount - 1] = (end - p - total).coerceAtLeast(0)
                for (sz in sizes) {
                    if (sz > 0 && p + sz <= end) out.add(buf.copyOfRange(p, p + sz))
                    p += sz
                }
            } else {
                if (p < end) out.add(buf.copyOfRange(p, end))
            }
        }
    }
}

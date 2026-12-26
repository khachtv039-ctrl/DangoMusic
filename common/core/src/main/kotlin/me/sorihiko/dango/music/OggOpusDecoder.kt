package me.sorihiko.dango.music

import io.github.jaredmdobson.concentus.OpusDecoder
import java.io.ByteArrayOutputStream

internal class OggOpusDecoder(data: ByteArray) : AudioDecoder {
    private val packets: List<ByteArray>
    private var preSkip: Int
    private var index = 0
    private val decoder = OpusDecoder(48000, 2)
    private val pcmBuf = ShortArray(5760 * 2)

    init {
        val parsed = extractPackets(data)
        packets = parsed.first
        preSkip = parsed.second
        if (packets.isEmpty()) throw IllegalStateException("No Ogg Opus packets found")
    }

    override fun read(): AudioDecoder.Frame? {
        while (index < packets.size) {
            val pkt = packets[index++]
            if (pkt.isEmpty()) continue
            val samples = try {
                decoder.decode(pkt, 0, pkt.size, pcmBuf, 0, 5760, false)
            } catch (_: Exception) {
                continue
            }
            if (samples <= 0) continue
            var startSample = 0
            if (preSkip > 0) {
                val skipNow = minOf(preSkip, samples)
                preSkip -= skipNow
                startSample = skipNow
            }
            val keepSamples = samples - startSample
            if (keepSamples <= 0) continue
            val outShorts = keepSamples * 2
            val out = ShortArray(outShorts)
            System.arraycopy(pcmBuf, startSample * 2, out, 0, outShorts)
            return AudioDecoder.Frame(out, outShorts, 48000, 2)
        }
        return null
    }

    override fun skipTo(ms: Long, active: () -> Boolean): Float {
        var skipped = 0f
        while (skipped < ms && index < packets.size && active()) {
            skipped += opusPacketMs(packets[index++])
        }
        preSkip = 0
        return skipped
    }

    override fun close() {}

    companion object {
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

        private fun startsWithAscii(b: ByteArray, tag: String): Boolean {
            if (b.size < tag.length) return false
            for (i in tag.indices) if ((b[i].toInt() and 0xFF) != tag[i].code) return false
            return true
        }

        private fun extractPackets(b: ByteArray): Pair<List<ByteArray>, Int> {
            val out = ArrayList<ByteArray>(4096)
            val cur = ByteArrayOutputStream()
            var preSkip = 0
            var pos = 0
            val len = b.size

            while (pos + 27 <= len) {
                if (b[pos].toInt() != 'O'.code || b[pos + 1].toInt() != 'g'.code ||
                    b[pos + 2].toInt() != 'g'.code || b[pos + 3].toInt() != 'S'.code
                ) {
                    pos++
                    continue
                }
                val segCount = b[pos + 26].toInt() and 0xFF
                val tableStart = pos + 27
                var dataPos = tableStart + segCount
                if (dataPos > len) break

                for (i in 0 until segCount) {
                    val segLen = b[tableStart + i].toInt() and 0xFF
                    if (dataPos + segLen > len) {
                        dataPos = len
                        break
                    }
                    if (segLen > 0) {
                        cur.write(b, dataPos, segLen)
                        dataPos += segLen
                    }
                    if (segLen < 255) {
                        val pkt = cur.toByteArray()
                        cur.reset()
                        if (startsWithAscii(pkt, "OpusHead")) {
                            if (pkt.size >= 12) {
                                preSkip = (pkt[10].toInt() and 0xFF) or ((pkt[11].toInt() and 0xFF) shl 8)
                            }
                        } else if (!startsWithAscii(pkt, "OpusTags") && pkt.isNotEmpty()) {
                            out.add(pkt)
                        }
                    }
                }
                pos = dataPos
            }
            return out to preSkip
        }
    }
}

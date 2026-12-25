package com.halah.vxpemu.core

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Minimal Standard MIDI File renderer: parses SMF (formats 0/1/2, PPQ and
 * SMPTE divisions) into a 22050 Hz mono PCM16 stream with simple harmonically
 * rich oscillators and per-note envelopes. MRE titles ship their music as
 * .mid resources and hand the bytes to vm_midi_play_by_bytes, so the platform
 * has to synthesize them itself — Android offers no built-in SMF player.
 *
 * Tempo changes, running status, note-on velocity 0 (note-off) and all-notes
 * -off (CC 123) are honoured. Program changes are ignored: every voice uses
 * the same soft-square-ish timbre, which is enough to make the music audible
 * and recognisable on a phone speaker.
 */
object MidiSynth {
    const val SAMPLE_RATE = 22050
    private const val MAX_SECONDS = 600.0
    private const val WAVE_SIZE = 1024
    private const val MAX_VOICES = 24

    // One period of a buzzy square-ish wave (fundamental + odd harmonics).
    private val WAVE = FloatArray(WAVE_SIZE) { i ->
        val p = 2.0 * PI * i / WAVE_SIZE
        (sin(p) + 0.33 * sin(3 * p) + 0.12 * sin(5 * p)).toFloat() * 0.62f
    }

    private class NoteEvent(val tick: Long, val on: Boolean, val key: Int, val velocity: Int)

    private class Voice(
        val key: Int,
        var phase: Double,
        val step: Double,
        val peak: Double,
        var released: Boolean = false,
        var releaseLevel: Double = 0.0
    ) {
        var ageSec = 0.0
        var dead = false
    }

    /**
     * Render [data] (a complete .mid file) to PCM16 little-endian mono bytes
     * at [SAMPLE_RATE]. Returns null when the bytes are not a decodable SMF
     * or contain no notes.
     */
    fun render(data: ByteArray): ByteArray? {
        return try {
            renderInternal(data)
        } catch (e: Exception) {
            null
        }
    }

    private fun renderInternal(data: ByteArray): ByteArray? {
        if (data.size < 14) return null
        if (data[0] != 'M'.code.toByte() || data[1] != 'T'.code.toByte() ||
            data[2] != 'h'.code.toByte() || data[3] != 'd'.code.toByte()
        ) return null
        val headerLen = u32(data, 4)
        if (headerLen < 6 || 8 + headerLen > data.size) return null
        val trackCount = u16(data, 10)
        val division = u16(data, 12)
        val smpte = division and 0x8000 != 0
        val ppq = if (smpte) 480 else maxOf(1, division)
        val ticksPerSecond = if (smpte) {
            val fps = 256 - ((division ushr 8) and 0xFF)
            val tpf = division and 0xFF
            maxOf(1, fps * tpf).toDouble()
        } else 0.0

        val notes = mutableListOf<NoteEvent>()
        val tempos = mutableListOf<Pair<Long, Int>>() // tick -> microseconds per quarter
        var endTick = 0L

        var pos = 8 + headerLen
        var tracks = 0
        while (tracks < trackCount && pos + 8 <= data.size) {
            val chunkType = String(data, pos, 4, Charsets.US_ASCII)
            val chunkLen = u32(data, pos + 4)
            val chunkStart = pos + 8
            val chunkEnd = minOf(data.size.toLong(), chunkStart.toLong() + chunkLen.toLong()).toInt()
            if (chunkType == "MTrk") {
                var p = chunkStart
                var tick = 0L
                var runningStatus = 0
                while (p < chunkEnd) {
                    val (delta, afterDelta) = readVlq(data, p, chunkEnd) ?: break
                    tick += delta
                    p = afterDelta
                    if (p >= chunkEnd) break
                    var status = data[p].toInt() and 0xFF
                    if (status and 0x80 == 0) {
                        status = runningStatus
                        if (status == 0) break
                    } else {
                        p++
                        if (status < 0xF0) runningStatus = status
                    }
                    when {
                        status == 0xFF -> { // meta event
                            if (p >= chunkEnd) break
                            val metaType = data[p].toInt() and 0xFF
                            p++
                            val (len, afterLen) = readVlq(data, p, chunkEnd) ?: break
                            p = afterLen
                            val payloadEnd = minOf(chunkEnd.toLong(), p + len).toInt()
                            if (metaType == 0x51 && payloadEnd - p >= 3) {
                                val us = ((data[p].toInt() and 0xFF) shl 16) or
                                    ((data[p + 1].toInt() and 0xFF) shl 8) or
                                    (data[p + 2].toInt() and 0xFF)
                                tempos.add(Pair(tick, us))
                            } else if (metaType == 0x2F) {
                                if (tick > endTick) endTick = tick
                            }
                            p = payloadEnd
                        }
                        status == 0xF0 || status == 0xF7 -> { // sysex: VLQ length + payload
                            val (len, afterLen) = readVlq(data, p, chunkEnd) ?: break
                            p = minOf(chunkEnd.toLong(), afterLen + len).toInt()
                        }
                        status in 0x80..0xEF -> {
                            val kind = status and 0xF0
                            val channel = status and 0x0F
                            val needTwo = kind == 0xC0 || kind == 0xD0
                            if (p >= chunkEnd) break
                            val d1 = data[p].toInt() and 0x7F
                            p++
                            var d2 = 0
                            if (!needTwo) {
                                if (p >= chunkEnd) break
                                d2 = data[p].toInt() and 0x7F
                                p++
                            }
                            when (kind) {
                                0x90 -> {
                                    if (d2 == 0) notes.add(NoteEvent(tick, false, channel * 128 + d1, 0))
                                    else notes.add(NoteEvent(tick, true, channel * 128 + d1, d2))
                                }
                                0x80 -> notes.add(NoteEvent(tick, false, channel * 128 + d1, d2))
                                0xB0 -> {
                                    if (d1 == 123) { // all notes off
                                        for (n in 0..127) notes.add(NoteEvent(tick, false, channel * 128 + n, 0))
                                    }
                                }
                            }
                            if (tick > endTick) endTick = tick
                        }
                        else -> break
                    }
                }
                tracks++
            }
            if (chunkLen < 0 || chunkStart + chunkLen > data.size) break
            pos = chunkStart + chunkLen.toInt()
        }
        if (notes.isEmpty()) return null

        notes.sortWith(compareBy<NoteEvent> { it.tick }.thenBy { if (it.on) 1 else 0 })
        tempos.sortBy { it.first }
        if (tempos.isEmpty() || tempos[0].first > 0L) tempos.add(0, Pair(0L, 500000))

        fun secondsAt(tick: Long): Double {
            if (smpte) return tick / ticksPerSecond
            var seconds = 0.0
            var lastTick = 0L
            var usPerQuarter = tempos[0].second
            for ((t, us) in tempos) {
                if (t >= tick) break
                seconds += (t - lastTick).toDouble() / ppq * usPerQuarter / 1_000_000.0
                lastTick = t
                usPerQuarter = us
            }
            seconds += (tick - lastTick).toDouble() / ppq * usPerQuarter / 1_000_000.0
            return seconds
        }

        val totalSeconds = secondsAt(endTick).coerceIn(0.05, MAX_SECONDS)
        val sampleCount = (totalSeconds * SAMPLE_RATE).toInt().coerceAtLeast(1)
        val pcm = ShortArray(sampleCount)

        val voices = mutableListOf<Voice>()
        fun envelope(v: Voice, dt: Double): Double {
            v.ageSec += dt
            if (v.released) {
                v.releaseLevel *= exp(-dt / 0.055)
                if (v.releaseLevel < 0.004) v.dead = true
                return v.releaseLevel
            }
            // Attack 5 ms, decay to 70% sustain over 90 ms.
            val level = when {
                v.ageSec < 0.005 -> v.peak * (v.ageSec / 0.005)
                v.ageSec < 0.095 -> v.peak * (1.0 - 0.3 * (v.ageSec - 0.005) / 0.09)
                else -> v.peak * 0.7
            }
            return level
        }

        var eventIndex = 0
        val dt = 1.0 / SAMPLE_RATE
        var i = 0
        while (i < sampleCount) {
            val nowSec = i.toDouble() / SAMPLE_RATE
            while (eventIndex < notes.size && secondsAt(notes[eventIndex].tick) <= nowSec) {
                val ev = notes[eventIndex++]
                if (ev.on) {
                    val note = ev.key and 0x7F
                    val freq = 440.0 * Math.pow(2.0, (note - 69) / 12.0)
                    // Steal the oldest voice when saturated.
                    if (voices.size >= MAX_VOICES) {
                        var oldest = voices[0]
                        for (v in voices) if (v.ageSec > oldest.ageSec) oldest = v
                        voices.remove(oldest)
                    }
                    voices.add(
                        Voice(
                            key = ev.key,
                            phase = 0.0,
                            step = freq * WAVE_SIZE / SAMPLE_RATE,
                            // Per-voice headroom: with up to MAX_VOICES
                            // summing through the soft clip below, peaks must
                            // stay well under 1.0 to avoid mushy saturation.
                            peak = (ev.velocity / 127.0).coerceIn(0.05, 1.0) * 0.38
                        )
                    )
                } else {
                    for (v in voices) {
                        if (v.key == ev.key && !v.released) {
                            val level = envelopeLevelNow(v)
                            v.released = true
                            v.releaseLevel = level
                        }
                    }
                }
            }
            var mix = 0.0
            val it = voices.iterator()
            while (it.hasNext()) {
                val v = it.next()
                val idx = (v.phase.toInt() and (WAVE_SIZE - 1))
                val level = envelope(v, dt)
                mix += WAVE[idx] * level
                v.phase += v.step
                if (v.phase >= WAVE_SIZE) v.phase -= WAVE_SIZE
                if (v.dead) it.remove()
            }
            // Soft-clip saturation instead of hard clipping: dense polyphony
            // bends smoothly into the limit rather than crackling.
            val shaped = tanh(mix * 1.7)
            val clamped = shaped.coerceIn(-1.0, 1.0)
            pcm[i] = (clamped * Short.MAX_VALUE).toInt().toShort()
            i++
        }

        val bytes = ByteArray(pcm.size * 2)
        for (j in pcm.indices) {
            val v = pcm[j].toInt()
            bytes[j * 2] = v.toByte()
            bytes[j * 2 + 1] = (v shr 8).toByte()
        }
        return bytes
    }

    private fun envelopeLevelNow(v: Voice): Double {
        if (v.released) return v.releaseLevel
        return when {
            v.ageSec < 0.005 -> v.peak * (v.ageSec / 0.005).coerceAtMost(1.0)
            v.ageSec < 0.095 -> v.peak * (1.0 - 0.3 * (v.ageSec - 0.005) / 0.09)
            else -> v.peak * 0.7
        }
    }

    private fun readVlq(data: ByteArray, pos: Int, end: Int): Pair<Long, Int>? {
        var value = 0L
        var p = pos
        var guard = 0
        while (p < end && guard < 5) {
            val b = data[p].toInt() and 0xFF
            p++
            value = (value shl 7) or (b and 0x7F).toLong()
            if (b and 0x80 == 0) return Pair(value, p)
            guard++
        }
        return null
    }

    private fun u16(d: ByteArray, off: Int): Int =
        ((d[off].toInt() and 0xFF) shl 8) or (d[off + 1].toInt() and 0xFF)

    private fun u32(d: ByteArray, off: Int): Int =
        ((d[off].toInt() and 0xFF) shl 24) or ((d[off + 1].toInt() and 0xFF) shl 16) or
            ((d[off + 2].toInt() and 0xFF) shl 8) or (d[off + 3].toInt() and 0xFF)
}

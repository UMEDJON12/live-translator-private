package com.umedjon.livetranslator

import kotlin.math.abs

// AudioTrack may contain hundreds of milliseconds of future audio. Keep only
// positions of voiced 10 ms windows, including across partial PCM16 writes.
internal class OutputVoiceGate {
    private val voiced = ArrayDeque<Long>()
    private var frames = 0L
    private var power = 0L
    private var peak = 0
    private var until = -1L

    fun written(bytes: ByteArray, offset: Int, count: Int, volume: Int) {
        for (i in offset until offset+count step 2) {
            val sample = (bytes[i].toInt() and 255) or (bytes[i+1].toInt() shl 8)
            power += sample * sample
            peak = maxOf(peak,abs(sample))
            frames++
            if (frames % 240 == 0L) {
                // Compensate for translation volume. Reject isolated clicks.
                val scale = volume / 100.0
                if (volume > 0 && peak >= 280*scale && power >= 240*180*180*scale*scale &&
                    power >= 8L*peak*peak) voiced.addLast(frames)
                power = 0
                peak = 0
            }
        }
    }

    fun active(played: Long, now: Long, enabled: Boolean): Boolean {
        // Look ahead one window for the onset. Measure release in real time
        // even during speed changes, silent packets and network stalls.
        while (voiced.isNotEmpty() && voiced.first() <= played + 240) {
            voiced.removeFirst()
            until = now + 500
        }
        if (!enabled) until = -1
        return now < until
    }

    fun flushed(keepGrace: Boolean) {
        voiced.clear()
        frames = 0
        power = 0
        peak = 0
        if (!keepGrace) until = -1
    }
}

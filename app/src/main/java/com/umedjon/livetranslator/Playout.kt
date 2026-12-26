package com.umedjon.livetranslator

import kotlin.math.abs
import kotlin.math.roundToInt

// 24 kHz mono PCM16. An empty entry marks a server turn boundary.
class Playout {
    private val queue = ArrayDeque<ByteArray>()
    private var queued = 0
    private var started = false
    private var waitingSince = -1L
    private var lastPacket = 0L
    private var tail = ByteArray(0)
    private var fade = 0
    private var gain = 0f
    private var first = true

    var dropped = 0L
        private set

    fun add(part: ByteArray, now: Long) {
        if (part.isEmpty() && (queue.lastOrNull()?.isEmpty() == true || queue.isEmpty() && !started)) return
        while (queue.size >= 120) { queued -= queue.removeFirst().size; dropped++ }
        queue.addLast(part)
        queued += part.size
        if (waitingSince < 0) waitingSince = now
        lastPacket = now
    }

    // Includes the uncommitted fade-out. Turn markers have no duration.
    val queuedFrames: Int get() = (queued + tail.size) / 2

    fun idle() = queue.isEmpty() && tail.isEmpty()

    fun next(now: Long, volume: Int, bufferedMs: Long? = null, speed: Float = 1f): ByteArray? {
        if (!started) {
            if (queue.isEmpty()) return null
            // 150 ms of playback, with a deadline for short utterances and slow networks.
            if (queued < 150*48*speed && now-waitingSince < 160 && queue.none { it.isEmpty() }) return null
            Diagnostics.log(Event.JITTER,"waitMs=${now-waitingSince} queuedMs=${queuedFrames/24} speed=$speed")
            started = true
        }
        val part = queue.removeFirstOrNull()
        if (part == null) {
            if (tail.isEmpty()) return null
            // Fade just before the hardware runs dry, even across irregular packet intervals.
            if (bufferedMs != null && bufferedMs > 25 && now-lastPacket < 450) return null
            if (bufferedMs == null && now-lastPacket < 120) return null
        }
        if (part != null) queued -= part.size
        if (queue.isEmpty()) waitingSince = -1L
        val end = part == null || part.isEmpty()
        val pcm = if (end) tail else tail + part!!
        // Keep 5 ms uncommitted so even a stream without turnComplete can fade out.
        val length = if (end) pcm.size else maxOf(0,pcm.size-240)
        tail = pcm.copyOfRange(length,pcm.size)
        val target = volume.coerceIn(0,200)/100f
        if (first) { gain = target; first = false }
        for (i in 0 until length step 2) {
            gain += (target-gain)*0.015f
            val raw = (pcm[i].toInt() and 255) or (pcm[i+1].toInt() shl 8)
            var envelope = minOf(120,fade)/120f
            if (fade < 120) fade++
            if (end) envelope *= (length-i-2)/240f
            val sample = (limit(raw*gain)*envelope).roundToInt()
            pcm[i] = sample.toByte()
            pcm[i+1] = (sample shr 8).toByte()
        }
        if (end) {
            fade = 0
            // A packet gap alone doesn't restart the jitter buffer.
            if (part != null) started = false
        }
        return pcm.copyOf(length)
    }

    fun drained() {
        if (idle()) started = false
    }

    companion object {
        // Unit slope at the knee, asymptotic ceiling below full scale.
        fun limit(sample: Float): Float {
            val excess = abs(sample)-26000f
            if (excess <= 0f) return sample
            val level = 26000f + 6600f*excess/(6600f+excess)
            return if (sample < 0) -level else level
        }
    }
}

package com.umedjon.livetranslator

import kotlin.math.abs
import kotlin.math.roundToInt

// Track arrival times of Gemini packets, not the smaller writes to AudioTrack.
internal class JitterBuffer {
    var targetMs = 450
        private set
    private var last = -1L
    private var lastGap = -1L
    private var stableMs = 0L
    private var longestGap = 0L
    private var lastStarved = -1L

    fun packet(now: Long) {
        val gap = if (last < 0) 0 else now-last
        last = now
        if (gap >= 375) {
            stableMs = 0
            if (lastGap >= 0 && now-lastGap <= 5000) {
                raise("packetGap",gap)
                lastGap = -1
            } else {
                lastGap = now
                if (targetMs < 450) change(450,"packetGap",gap)
            }
        } else if (gap >= 280 && targetMs <= 450) {
            stableMs = 0
            if (targetMs < 450) change(450,"packetGap",gap)
        } else {
            longestGap = maxOf(longestGap,gap)
            stableMs += gap
            if (stableMs >= 15000) {
                stableMs = 0
                // Leave a margin above the longest recent packet interval.
                val floor = if (longestGap <= 220) 250 else 300
                longestGap = 0
                change(maxOf(floor,targetMs-100),"stable",gap)
            }
        }
    }

    fun end() { last = -1 }

    fun starved(now: Long) {
        stableMs = 0
        // An empty software queue and a delayed hardware counter can report the same gap.
        if (lastStarved >= 0 && now-lastStarved < 750) return
        lastStarved = now
        raise("underrun",0)
    }

    private fun raise(reason: String, gap: Long) = change(minOf(850,maxOf(450,targetMs)+200),reason,gap)

    private fun change(value: Int, reason: String, gap: Long) {
        if (targetMs == value) return
        targetMs = value
        Diagnostics.log(Event.JITTER,"targetMs=$value reason=$reason gapMs=$gap")
    }
}

// 24 kHz mono PCM16. An empty entry marks a server turn boundary.
class Playout internal constructor(private val jitter: JitterBuffer = JitterBuffer()) {
    private val queue = ArrayDeque<ByteArray>()
    private var queued = 0
    private var offset = 0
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
        if (part.isEmpty()) jitter.end() else jitter.packet(now)
        while (queue.size >= 200) {
            queued -= queue.removeFirst().size - offset
            offset = 0
            dropped++
        }
        queue.addLast(part)
        queued += part.size
        if (waitingSince < 0) waitingSince = now
        lastPacket = now
    }

    // Includes the uncommitted fade-out. Turn markers have no duration.
    val queuedFrames: Int get() = (queued + tail.size) / 2

    fun underrun(now: Long) {
        jitter.starved(now)
        if (idle()) started = false
    }

    fun idle() = queue.isEmpty() && tail.isEmpty()

    fun next(now: Long, volume: Int, bufferedMs: Long? = null, speed: Float = 1f): ByteArray? {
        if (!started) {
            if (queue.isEmpty()) return null
            val wait = now-waitingSince
            val target = jitter.targetMs
            // A lone short packet cannot wait for an adaptive target indefinitely.
            val deadline = if (queue.size == 1) 600 else maxOf(600,target+50)
            if (((target >= 450 && queue.size < 2) || queued < target*48*speed) &&
                wait < deadline && queue.none { it.isEmpty() }) return null
            Diagnostics.log(Event.JITTER,"waitMs=$wait queuedMs=${queuedFrames/24} targetMs=$target speed=$speed")
            started = true
        }
        // Keep 200 whole packets in the queue but apply volume in <=100 ms slices.
        val part = queue.firstOrNull()?.let { packet ->
            val start = offset
            val stop = minOf(start+4800,packet.size)
            offset = stop
            if (stop == packet.size) {
                queue.removeFirst()
                offset = 0
            }
            if (start == 0 && stop == packet.size) packet else packet.copyOfRange(start,stop)
        }
        if (part == null) {
            if (tail.isEmpty()) return null
            // Fade just before the hardware runs dry, even across irregular packet intervals.
            if (bufferedMs != null && bufferedMs > 35 && now-lastPacket < 600) return null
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
            // Re-arm after an actual drain, not just a short gap.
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

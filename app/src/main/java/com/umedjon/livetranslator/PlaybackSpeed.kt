package com.umedjon.livetranslator

import kotlin.math.abs
import kotlin.math.roundToInt

// One controller per AudioTrack. All access is serialized with writes and flushes.
internal class PlaybackSpeed(private val setSpeed: (Float) -> Unit) {
    private var depthMs = 0L
    private var base = 1f
    private var automatic = true
    private var fast = false
    private var catchingUp = false
    private var nextChange = 0L
    private var rejected = false
    private var fallback = false
    var applied = 1f
        private set

    fun reset(baseSpeed: Float, auto: Boolean) {
        base = baseSpeed
        automatic = auto
        fast = false
        catchingUp = false
        rejected = false
        fallback = false
        // Keep the rate limit even across flushes and live settings changes.
    }

    // Backlog is unplayed PCM time, including partial writes and the hardware queue.
    fun update(now: Long, backlogMs: Long, baseSpeed: Float, auto: Boolean) {
        depthMs = backlogMs
        if (baseSpeed != base || auto != automatic) reset(baseSpeed,auto)
        if (backlogMs <= 500) fast = false
        if (backlogMs < 1200) catchingUp = false
        if (now < nextChange) return
        if (fallback) {
            fallback = false
            nextChange = now + HOLD_MS
            trySpeed(1f)
        }
        if (rejected) return
        if (backlogMs >= 1000) fast = true
        if (automatic && backlogMs > 2100) catchingUp = true

        val target = when {
            !fast -> 1f
            !catchingUp -> base
            backlogMs > 2100 -> minOf(2f,base+0.3f)
            // Coast down. A single packet below the entry threshold must
            // never trigger a fresh increase while the queue is shrinking.
            backlogMs < 1450 -> maxOf(base,minOf(applied,base+0.1f))
            backlogMs < 1750 -> maxOf(base,minOf(applied,base+0.2f))
            else -> maxOf(base,applied)
        }
        val next = when {
            target <= 1f -> 1f
            applied > target -> maxOf(target,applied-0.1f)
            applied < target && backlogMs >= 1000 -> minOf(target,applied+0.1f)
            else -> return
        }
        // A new rate must survive the whole hold interval plus a packet gap,
        // even if the network stops just after this write.
        val safe = backlogMs >= next*HOLD_MS + 250
        if (!safe && next > applied) return
        val rate = if (safe) (next*100).roundToInt()/100f else 1f
        if (abs(rate-applied) < 0.01f) return
        nextChange = now + HOLD_MS
        if (!trySpeed(rate)) {
            // Do not retry a rejected rate on every write. A settings change or
            // explicit reset allows a fresh attempt. Keep the last known rate
            // for timing if the device even rejects the fallback.
            rejected = true
            fallback = rate != 1f && applied != 1f
        }
    }

    private companion object { const val HOLD_MS = 600L }

    private fun trySpeed(speed: Float): Boolean = try {
        setSpeed(speed)
        Diagnostics.log(Event.RATE,"setPlaybackParams $applied -> $speed base=$base auto=$automatic backlogMs=$depthMs")
        applied = speed
        true
    } catch (e: RuntimeException) {
        Diagnostics.log(Event.REJECTED,"setPlaybackParams $applied -> $speed base=$base backlogMs=$depthMs rollback=${if (speed == 1f) applied else 1f}",e)
        false
    }

    // Trimming must preserve the same safety margin as a rate increase
    // until the next opportunity to slow down.
    fun protectedFrames(now: Long): Int {
        if (applied <= 1f || now >= nextChange) return 0
        return (((nextChange-now)*applied + 250)*24).roundToInt()
    }

    fun bufferedMs(frames: Long) = (frames.coerceAtLeast(0) / (24.0 * applied)).toLong()
}

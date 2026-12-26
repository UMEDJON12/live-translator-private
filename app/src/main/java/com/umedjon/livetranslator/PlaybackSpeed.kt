package com.umedjon.livetranslator

import kotlin.math.abs

// One controller per AudioTrack. All access is serialized with writes and flushes.
internal class PlaybackSpeed(private val setSpeed: (Float) -> Unit) {
    private var depthMs = 0L
    private var base = 1f
    private var automatic = true
    private var steps = 0
    private var nextChange = 0L
    private var rejected = false
    var applied = 1f
        private set

    fun reset(baseSpeed: Float, auto: Boolean) {
        base = baseSpeed
        automatic = auto
        steps = 0
        nextChange = 0L
        rejected = false
        applySpeed(base)
    }

    // Use unplayed PCM time, independent of rate, so accelerating doesn't itself
    // move the queue below the return threshold. Each step has 300 ms hysteresis.
    fun update(now: Long, backlogMs: Long, baseSpeed: Float, auto: Boolean) {
        depthMs = backlogMs
        if (baseSpeed != base || auto != automatic) {
            reset(baseSpeed,auto)
            nextChange = now + 100
            return
        }
        if (rejected || !automatic || base >= 2f || now < nextChange) return
        val maxSteps = minOf(10, ((2f-base)*20).toInt())
        when {
            steps < maxSteps && backlogMs > 1200 + steps*40 -> steps++
            steps > 0 && backlogMs < 900 + (steps-1)*40 -> steps--
            else -> return
        }
        nextChange = now + 100
        applySpeed(base + steps/20f)
    }

    private fun applySpeed(speed: Float) {
        if (abs(speed-applied) < 0.01f) return
        if (!trySpeed(speed)) {
            // Do not retry a rejected rate on every write. A settings change or
            // explicit reset allows a fresh attempt. Keep the last known rate
            // for timing if the device even rejects the fallback.
            rejected = true
            if (speed != 1f && applied != 1f) trySpeed(1f)
        }
    }

    private fun trySpeed(speed: Float): Boolean = try {
        setSpeed(speed)
        Diagnostics.log(Event.RATE,"setPlaybackParams $applied -> $speed base=$base auto=$automatic backlogMs=$depthMs")
        applied = speed
        true
    } catch (e: RuntimeException) {
        Diagnostics.log(Event.REJECTED,"setPlaybackParams $applied -> $speed base=$base backlogMs=$depthMs rollback=${if (speed == 1f) applied else 1f}",e)
        false
    }

    fun bufferedMs(frames: Long) = (frames.coerceAtLeast(0) / (24.0 * applied)).toLong()
}

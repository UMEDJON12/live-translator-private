package com.umedjon.livetranslator

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.roundToInt

class PlaybackSpeedTest {
    private val calls = mutableListOf<Float>()
    private val speed = PlaybackSpeed { calls.add(it) }

    @Test fun thresholdHysteresisAndTimeLimitAreIndependentOfPumpFrequency() {
        speed.update(0,1200,1f,true)
        assertTrue(calls.isEmpty())
        speed.update(10,1201,1f,true)
        for (now in 11L..109L) speed.update(now,4000,1f,true)
        for (now in 110L..600L) speed.update(now,if (now%2 == 0L) 1210 else 900,1f,true)
        assertEquals(listOf(1.05f),calls)
        speed.update(601,899,1f,true)
        assertEquals(listOf(1.05f,1f),calls)
    }

    @Test fun allBaseSpeedsApplyLiveWithAndWithoutAcceleration() {
        for (base in listOf(1f,1.25f,1.5f,1.75f,2f)) {
            speed.reset(base,true)
            assertEquals(base,speed.applied,0f)
            for (t in 0L..2000L step 100) speed.update(t,5000,base,true)
            assertEquals(minOf(2f,base+0.5f),speed.applied,0f)
            speed.update(2001,5000,base,false)
            assertEquals(base,speed.applied,0f)
            val count = calls.size
            for (t in 2002L..4000L step 10) speed.update(t,5000,base,false)
            assertEquals(count,calls.size)
        }
        speed.update(4010,5000,1.25f,false)
        assertEquals(1.25f,speed.applied,0f)
        speed.update(4020,5000,1.5f,true)
        assertEquals(1.5f,speed.applied,0f)
        speed.update(4120,5000,1.5f,true)
        assertTrue(speed.applied > 1.5f)
        speed.reset(1.5f,true)
        assertEquals(1.5f,speed.applied,0f)
    }

    @Test fun sustainedFastInputStabilizesThenReturnsToNormal() {
        // 150 ms per 100 ms for a minute, followed by normal speech and a pause.
        var queued = 0
        var peak = 0
        for (tick in 0 until 700) {
            queued += if (tick < 600) 150 else if (tick < 650) 100 else 0
            peak = maxOf(peak,queued)
            val previous = speed.applied
            speed.update(tick*100L,queued.toLong(),1f,true)
            assertTrue(kotlin.math.abs(previous-speed.applied) < 0.051f)
            queued = (queued - (100*speed.applied).roundToInt()).coerceAtLeast(0)
            if (tick == 599) assertEquals(1.5f,speed.applied,0f)
            if (tick == 649) assertEquals(1f,speed.applied,0f)
        }
        assertTrue(peak in 1201..1800)
        assertEquals(0,queued)
        assertEquals(1f,speed.applied,0f)
    }

    @Test fun rejectedRateFallsBackWithoutRepeatedAttempts() {
        val device = PlaybackSpeed {
            calls.add(it)
            if (it > 1.25f) throw IllegalArgumentException()
        }
        device.update(0,0,1.25f,true)
        for (t in 100L..1000L step 5) device.update(t,4000,1.25f,true)
        assertEquals(listOf(1.25f,1.30f,1f),calls)
        assertEquals(100L,device.bufferedMs(2400))
        device.update(1001,4000,1.25f,false)
        assertEquals(80L,device.bufferedMs(2400))
        val stopped = PlaybackSpeed { throw IllegalStateException() }
        stopped.update(0,0,2f,false)
        assertEquals(1f,stopped.applied,0f)
    }

    @Test fun fastPlaybackPreservesStartupBufferFadeAndFinalFrame() {
        val stream = Playout()
        val chunk = ByteArray(4800) { 1 }
        speed.update(0,0,2f,false)
        repeat(2) { stream.add(chunk,0) }
        assertNull(stream.next(50,100,speed=speed.applied))
        stream.add(chunk,60)
        assertEquals(7200,stream.queuedFrames)
        var written = 0L
        repeat(3) {
            written += stream.next(60,100,speed=speed.applied)!!.size/2
            assertEquals(7200L,written+stream.queuedFrames)
        }
        assertEquals(120,stream.queuedFrames)
        assertNull(stream.next(120,100,speed.bufferedMs(1248),speed.applied))
        val tail = stream.next(121,100,speed.bufferedMs(1200),speed.applied)!!
        assertEquals(0,tail.last().toInt())
        written += tail.size/2
        assertEquals(7200L,written)
        assertEquals(0,stream.queuedFrames)
        val progress = PlaybackProgress()
        assertEquals(PlaybackProgress.State.BUFFERED,progress.state(false,written-1,written))
        assertEquals(PlaybackProgress.State.DRAINED,progress.state(false,written,written))
    }
}

package com.umedjon.livetranslator

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.roundToInt

class PlaybackSpeedTest {
    private val calls = mutableListOf<Float>()
    private val speed = PlaybackSpeed { calls.add(it) }

    @Test fun thresholdHysteresisAndTimeLimitAreIndependentOfPumpFrequency() {
        speed.update(0,2100,1f,true)
        assertTrue(calls.isEmpty())
        speed.update(10,2101,1f,true)
        for (now in 11L..609L) speed.update(now,4000,1f,true)
        for (now in 610L..1000L) speed.update(now,if (now%2 == 0L) 1900 else 1210,1f,true)
        assertEquals(listOf(1.1f),calls)
        speed.update(1001,1199,1f,true)
        assertEquals(listOf(1.1f,1f),calls)
    }

    @Test fun allBaseSpeedsNeedReserveEvenWithAutoOff() {
        for (base in speechSpeeds) {
            val device = PlaybackSpeed { calls.add(it) }
            device.reset(base,false)
            device.update(0,999,base,false)
            assertEquals(1f,device.applied,0f)
            for (t in 0L..6000L step 600) device.update(t,5000,base,false)
            assertEquals(base,device.applied,0f)
            for (t in 6600L..9600L step 600) device.update(t,5000,base,true)
            assertEquals(minOf(2f,base+0.3f),device.applied,0.001f)
            for (t in 10200L..13200L step 600) device.update(t,5000,base,false)
            assertEquals(base,device.applied,0f)
            device.update(14000,500,base,false)
            assertEquals(1f,device.applied,0f)
            device.update(15000,750,base,false)
            assertEquals(1f,device.applied,0f)
        }
    }

    @Test fun burstCatchesUpThenReturnsToRealTime() {
        var queued = 5500.0
        var lastChange = -600L
        for (now in 0L..30000L step 10) {
            if (now % 250 == 0L) queued += 250
            val previous = speed.applied
            speed.update(now,queued.toLong(),1.5f,true)
            if (speed.applied != previous) {
                assertTrue(now-lastChange >= 600)
                assertTrue(speed.applied-previous <= 0.101f)
                lastChange = now
            }
            queued -= 10*speed.applied
            assertTrue(queued > 0)
        }
        assertTrue(calls.contains(1.5f))
        assertEquals(1f,speed.applied,0f)
        assertTrue(queued < 1000)
    }

    @Test fun rejectedRateFallsBackWithoutRepeatedAttempts() {
        val device = PlaybackSpeed {
            calls.add(it)
            if (it > 1.25f) throw IllegalArgumentException()
        }
        for (t in 0L..5000L step 5) device.update(t,4000,1.25f,true)
        assertEquals(listOf(1.1f,1.2f,1.3f,1f),calls)
        assertEquals(100L,device.bufferedMs(2400))
        for (t in 5001L..7000L step 100) device.update(t,4000,1.25f,false)
        assertEquals(80L,device.bufferedMs(2400))
        val stopped = PlaybackSpeed { throw IllegalStateException() }
        stopped.update(0,4000,2f,false)
        assertEquals(1f,stopped.applied,0f)
    }

    @Test fun continuousGeminiPacketsFor93SecondsWithNetworkJitter() {
        // Virtual hardware consumes PCM every 10 ms. Delay some 250 ms packets
        // by 150 ms, then catch up, without changing the average input rate.
        for (base in listOf(1f,1.5f,2f)) {
            val output = Playout()
            val packet = ByteArray(250*48)
            val device = PlaybackSpeed { fail("unnecessary rate change at base $base") }
            var frames = 0L
            var started = false
            var next = 0
            for (now in 0L until 93000L step 10) {
                if (now == next*250L + if (next%5 == 2) 150 else 0) {
                    output.add(packet,now)
                    next++
                }
                device.update(now,(frames+output.queuedFrames)/24,base,true)
                while (true) {
                    val part = output.next(now,100,device.bufferedMs(frames),device.applied) ?: break
                    frames += part.size/2
                    started = true
                }
                if (now < 250) assertFalse(started) else assertTrue(started)
                if (started) {
                    frames -= (240*device.applied).roundToInt()
                    assertTrue("empty at $now ms",frames > 0)
                }
            }
        }
    }

    @Test fun fastPlaybackPreservesStartupBufferFadeAndFinalFrame() {
        val stream = Playout()
        val chunk = ByteArray(4800) { 1 }
        for (t in 0L..6000L step 600) speed.update(t,5000,2f,false)
        repeat(8) { stream.add(chunk,0) }
        assertNull(stream.next(50,100,speed=speed.applied))
        stream.add(chunk,60)
        var written = 0L
        repeat(9) {
            written += stream.next(60,100,speed=speed.applied)!!.size/2
            assertEquals(21600L,written+stream.queuedFrames)
        }
        assertEquals(120,stream.queuedFrames)
        assertNull(stream.next(120,100,speed.bufferedMs(1728),speed.applied))
        val tail = stream.next(121,100,speed.bufferedMs(1200),speed.applied)!!
        assertEquals(0,tail.last().toInt())
        written += tail.size/2
        assertEquals(21600L,written)
        assertEquals(0,stream.queuedFrames)
        val progress = PlaybackProgress()
        assertEquals(PlaybackProgress.State.BUFFERED,progress.state(false,written-1,written))
        assertEquals(PlaybackProgress.State.DRAINED,progress.state(false,written,written))
    }
}

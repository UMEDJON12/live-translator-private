package com.umedjon.livetranslator

import org.junit.Assert.*
import org.junit.Test

class SilenceTest {
    private fun pcm(ms: Int, value: Int) = ByteArray(ms*48) {
        if (it%2 == 0) value.toByte() else (value shr 8).toByte()
    }

    private fun drain(stream: Playout): ByteArray {
        var audio = ByteArray(0)
        while (!stream.idle()) audio += checkNotNull(stream.next(1000,100))
        return audio
    }

    @Test fun trimsOnlyTheMiddleOfQuietPacketsAndFadesInsideBothGuards() {
        val stream = Playout()
        val first = pcm(200,1200)
        val second = pcm(200,-900)
        stream.add(first,0)
        val quiet = pcm(250,16)
        repeat(6) { stream.add(quiet,0) }
        stream.add(second,0)
        stream.add(ByteArray(0),0)
        assertEquals(1420*24,stream.trimSilence(0,1f))
        assertEquals(480*24,stream.queuedFrames)
        assertEquals(0,stream.trimSilence(0,1f))
        assertEquals(0L,stream.dropped)
        val audio = drain(stream)
        assertEquals(480*48,audio.size)
        assertArrayEquals(first.copyOfRange(240,first.size),audio.copyOfRange(240,200*48))
        assertArrayEquals(second.copyOf(195*48),audio.copyOfRange(280*48,475*48))
        assertArrayEquals(pcm(250,16),quiet)
        for (frame in 0 until 120) {
            val expected = 16*frame/119
            assertEquals(expected,audio[240*48-2-2*frame].toInt())
            assertEquals(expected,audio[240*48+2*frame].toInt())
        }
    }

    @Test fun noTrimmingOfMixedPacketsWeakSpeechShortGapsOrTurnBoundaries() {
        val stream = Playout()
        val peak = pcm(500,0).apply { this[size-2] = 49 }
        val weak = pcm(490,0)+pcm(10,-17)
        for (part in listOf(peak,pcm(60,0),ByteArray(0),pcm(60,0),weak,pcm(55,0),pcm(100,1000)))
            stream.add(part,0)
        assertEquals(0,stream.trimSilence(0,1f))
        assertEquals(1275*48,drain(stream).size)
    }

    @Test fun partiallyReadPacketCountsTailTrackAndPendingExactlyOnce() {
        val stream = Playout()
        stream.add(pcm(800,0),0)
        stream.add(pcm(100,1200),0)
        val pending = stream.next(0,100)!!
        assertEquals(95*48,pending.size)
        assertEquals(805*24,stream.queuedFrames)
        val external = 100L*24 + pending.size/2
        assertEquals(550*24,stream.trimSilence(external,1f))
        assertEquals(450L*24,external+stream.queuedFrames)
        assertEquals(255*48,drain(stream).size)
    }

    @Test fun protectsAdaptiveReserveAtActualPlaybackSpeed() {
        val stream = Playout()
        stream.underrun(0)
        stream.underrun(1000)
        repeat(8) { stream.add(pcm(250,0),1100) }
        assertEquals(300*24,stream.trimSilence(0,2f))
        assertEquals(1700*24,stream.queuedFrames)
        assertEquals(0,stream.trimSilence(0,2f))
        assertEquals(850*24,stream.trimSilence(0,1f))
        assertEquals(850*24,stream.queuedFrames)
    }

    @Test fun trimPreservesTheSpeedControllersHoldInterval() {
        val stream = Playout()
        val device = PlaybackSpeed {}
        device.update(0,2000,1.5f,false)
        assertEquals(1.1f,device.applied,0f)
        stream.add(pcm(2000,0),0)
        assertEquals(1090*24,stream.trimSilence(0,device.applied,device.protectedFrames(0)))
        assertEquals(910*24,stream.queuedFrames)
        assertEquals(0,device.protectedFrames(600))
    }

    @Test fun sixteenMinuteStreamWithRepeatedSilentBurstsAndVariableArrivalTimes() {
        val jitter = JitterBuffer()
        val stream = Playout(jitter)
        val device = PlaybackSpeed { fail("silence should not accelerate speech") }
        val speech = pcm(250,1200)
        val quiet = pcm(250,0)
        val delay = intArrayOf(0,30,80,-20,110)
        var packet = 0
        var hardware = 0L
        var started = false
        var corrections = 0
        for (now in 0L until 960000L step 10) {
            if (now == packet*250L+delay[packet%delay.size]) {
                val burst = packet > 0 && packet%120 == 0
                if (burst) {
                    repeat(if (packet%240 == 0) 4 else 7) { stream.add(quiet,now) }
                } else stream.add(speech,now)
                val removed = stream.trimSilence(hardware,device.applied)
                val depth = (hardware+stream.queuedFrames)/24
                if (burst) {
                    assertTrue(removed > 0)
                    assertEquals(450L,depth)
                    corrections++
                }
                device.update(now,depth,1f,true)
                packet++
            }
            while (true) {
                val part = stream.next(now,100,device.bufferedMs(hardware)) ?: break
                hardware += part.size/2
                started = true
            }
            if (started) {
                hardware -= 240
                assertTrue("underrun at $now ms",hardware > 0)
            }
        }
        assertEquals(31,corrections)
        assertEquals(0L,stream.dropped)
        assertEquals(400,jitter.targetMs)
    }
}

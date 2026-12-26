package com.umedjon.livetranslator

import org.junit.Assert.*
import org.junit.Test

class PlayoutTest {
    private val frame = ByteArray(4800) { if (it%2==0) 0 else 64 }
    private fun sample(pcm: ByteArray, offset: Int) =
        (pcm[offset].toInt() and 255) or (pcm[offset+1].toInt() shl 8)

    @Test fun onlyInitialBufferingWithFadesAndNoSampleLoss() {
        val audio = Playout()
        audio.add(frame,0)
        assertNull(audio.next(90,100))
        repeat(4) { audio.add(frame,100) }
        val first = audio.next(100,100)!!
        assertEquals(0,sample(first,0))
        assertEquals(16384,sample(first,240))
        val second = audio.next(100,100)!!
        assertEquals(16384,sample(second,0))
        repeat(3) { assertEquals(frame.size,audio.next(100,100)!!.size) }
        assertNull(audio.next(190,100))
        audio.add(frame,195)
        val third = audio.next(195,100)!!
        assertEquals(16384,sample(third,0))
        audio.add(ByteArray(0),200)
        val tail = audio.next(200,100)!!
        assertEquals(0,sample(tail,tail.size-2))
        assertEquals(frame.size*3,first.size+second.size+third.size+tail.size)
        assertTrue(audio.idle())
        audio.add(frame,210)
        assertNull(audio.next(210,100))
    }

    @Test fun shortTurnsAndNetworkGaps() {
        val audio = Playout()
        audio.add(frame,0)
        audio.add(ByteArray(0),10)
        assertNotNull(audio.next(10,100))
        assertNotNull(audio.next(10,100))
        audio.add(frame,20)
        assertNull(audio.next(619,100))
        assertNotNull(audio.next(620,100))
        assertNotNull(audio.next(621,100))
        audio.add(frame,680)
        assertNotNull(audio.next(680,100))
        assertNotNull(audio.next(810,100))
        audio.drained()
        audio.add(frame,1000)
        assertNull(audio.next(1000,100))
    }

    @Test fun starvationWithinATurnRearmsTheAdaptiveBuffer() {
        val jitter = JitterBuffer()
        val audio = Playout(jitter)
        val packet = ByteArray(250*48)
        repeat(2) { audio.add(packet,0) }
        repeat(6) { assertNotNull(audio.next(0,100)) }
        assertNotNull(audio.next(500,100,0))
        audio.underrun(500)
        audio.underrun(550)
        assertEquals(650,jitter.targetMs)
        repeat(2) { audio.add(packet,600) }
        assertNull(audio.next(650,100))
        audio.add(packet,850)
        assertNotNull(audio.next(850,100))
    }

    @Test fun repeatedGapsRaiseTargetAndOnlyStableAudioLowersIt() {
        val jitter = JitterBuffer()
        repeat(5) { jitter.packet(it*500L) }
        assertEquals(850,jitter.targetMs)
        jitter.end()
        jitter.packet(60000)
        assertEquals(850,jitter.targetMs)
        repeat(60) { jitter.packet(60250L+it*250) }
        assertEquals(750,jitter.targetMs)
        repeat(180) { jitter.packet(75250L+it*250) }
        assertEquals(450,jitter.targetMs)
        repeat(60) { jitter.packet(120250L+it*250) }
        assertEquals(350,jitter.targetMs)
        repeat(120) { jitter.packet(135250L+it*250) }
        assertEquals(300,jitter.targetMs)
        jitter.packet(165500L)
        assertEquals(450,jitter.targetMs)
        jitter.packet(166000L)
        assertEquals(650,jitter.targetMs)
    }

    @Test fun regularGeminiIntervalsRecoverFromMaximumTarget() {
        val jitter = JitterBuffer()
        jitter.starved(0)
        jitter.starved(1000)
        assertEquals(850,jitter.targetMs)
        var now = 2000L
        jitter.packet(now)
        val gaps = listOf(280,320,375,380,290)
        repeat(900) {
            now += gaps[it%gaps.size]
            jitter.packet(now)
            if (it >= 300) assertEquals(400,jitter.targetMs)
        }
        jitter.packet(now+499)
        assertEquals(400,jitter.targetMs)
        jitter.packet(now+999)
        assertEquals(450,jitter.targetMs)
        repeat(3) { jitter.packet(now+1499+it*500) }
        assertEquals(850,jitter.targetMs)
    }

    @Test fun burstFitsTwoHundredWholePackets() {
        val audio = Playout()
        val packet = ByteArray(250*48)
        repeat(200) { audio.add(packet,0) }
        assertEquals(0L,audio.dropped)
        assertEquals(200*6000,audio.queuedFrames)
        assertNotNull(audio.next(0,100))
        audio.add(packet,10)
        assertEquals(1L,audio.dropped)
        assertEquals(200*6000+120,audio.queuedFrames)
    }

    @Test fun limiterIsSymmetricMonotonicAndSoft() {
        var previous = -1f
        for (i in 0..65536) {
            val output = Playout.limit(i.toFloat())
            assertTrue(output >= previous && output < 32767)
            if (i<=26000) assertEquals(i.toFloat(),output,0f)
            assertEquals(-output,Playout.limit(-i.toFloat()),0f)
            previous = output
        }
        assertTrue(Playout.limit(60000f) > Playout.limit(40000f))
        for (volume in listOf(0,100,200)) {
            val audio = Playout()
            audio.add(frame,0)
            val value = sample(audio.next(600,volume)!!,300)
            when (volume) {
                0 -> assertEquals(0,value)
                100 -> assertEquals(16384,value)
                200 -> assertTrue(value in 26001..32766)
            }
        }
    }
}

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
        audio.add(frame,100)
        val first = audio.next(100,100)!!
        assertEquals(0,sample(first,0))
        assertEquals(16384,sample(first,240))
        val second = audio.next(100,100)!!
        assertEquals(16384,sample(second,0))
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
        assertNull(audio.next(179,100))
        assertNotNull(audio.next(180,100))
        assertNotNull(audio.next(181,100))
        audio.add(frame,280)
        assertNotNull(audio.next(280,100))
        assertNotNull(audio.next(410,100))
        audio.drained()
        audio.add(frame,1000)
        assertNull(audio.next(1000,100))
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
            val value = sample(audio.next(170,volume)!!,300)
            when (volume) {
                0 -> assertEquals(0,value)
                100 -> assertEquals(16384,value)
                200 -> assertTrue(value in 26001..32766)
            }
        }
    }
}

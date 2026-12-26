package com.umedjon.livetranslator

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

internal fun tone(hz: Int, amplitude: Int, rate: Int = 16000, ms: Int = 100): ByteArray {
    val bytes = ByteArray(rate*ms/500)
    for (i in bytes.indices step 2) {
        val x = (amplitude*sin(PI*hz*i/rate)).toInt()
        bytes[i] = x.toByte()
        bytes[i+1] = (x shr 8).toByte()
    }
    return bytes
}

class MovieTest {
    @Test fun humAndIsolatedImpactCountAsMediaButDoNotOpenInput() {
        val gate = VoiceGate()
        val sent = mutableListOf<ByteArray?>()
        val hit = ByteArray(3200).apply { this[41] = 127 }
        for (part in listOf(tone(60,20000),tone(110,18000),hit,tone(0,0))) {
            assertEquals(part.any { it.toInt()!=0 },gate.accept(part) { sent.add(it) })
        }
        assertTrue(sent.isEmpty())
        val speech = tone(700,180)
        gate.accept(speech) { sent.add(it) }
        assertEquals(3,sent.size)
        assertSame(speech,sent.last())
    }

    @Test fun audioFocusFollowsPlaybackNotWritesAndExpiresDuringQuietPackets() {
        val gate = OutputVoiceGate()
        val quiet = tone(500,100,24000)
        val speech = tone(800,1600,24000)
        fun push(bytes: ByteArray) {
            gate.written(bytes,0,82,100)
            gate.written(bytes,82,bytes.size-82,100)
        }
        repeat(5) { push(quiet) }
        push(speech)
        assertFalse(gate.active(0,0,true))
        assertFalse(gate.active(11520,480,true))
        assertTrue(gate.active(12000,500,true))
        assertTrue(gate.active(14400,600,true))
        repeat(10) { push(quiet) }
        push(speech)
        assertTrue(gate.active(24000,1000,true))
        assertTrue(gate.active(26400,1100,true))
        assertTrue(gate.active(31776,1324,true))
        assertFalse(gate.active(31800,1325,true))
        assertTrue(gate.active(38400,1600,true))
        assertFalse(gate.active(38640,1610,false))
        gate.flushed(false)
        assertFalse(gate.active(0,1620,true))
    }

    @Test fun emptyTrackKeepsRealTimeGraceAtDoubleSpeed() {
        val gate = OutputVoiceGate()
        gate.written(tone(900,1200,24000),0,4800,100)
        assertTrue(gate.active(2400,50,true))
        gate.flushed(true)
        assertTrue(gate.active(0,774,true))
        assertFalse(gate.active(0,775,true))
    }

    @Test fun breathsDoNotReleaseFocusJustBeforeSpeechResumes() {
        for (gap in listOf(512,530,555)) {
            val gate = OutputVoiceGate()
            val speech = tone(900,1200,24000)
            gate.written(speech,0,speech.size,100)
            assertTrue(gate.active(2400,100,true))
            gate.flushed(true)
            for (ms in 500 until gap) assertTrue(gate.active(0,100L+ms,true))
            gate.written(speech,0,speech.size,100)
            assertTrue(gate.active(0,100L+gap,true))
            assertTrue(gate.active(2400,200L+gap,true))
            assertFalse(gate.active(2400,925L+gap,true))
        }
    }

    @Test fun stableNetworkStartsEarlyAndStarvationRestoresSafetyMargin() {
        val jitter = JitterBuffer()
        repeat(151) { jitter.packet(it*100L) }
        assertEquals(350,jitter.targetMs)
        repeat(150) { jitter.packet(15100+it*100L) }
        assertEquals(300,jitter.targetMs)
        jitter.end()
        val playout = Playout(jitter)
        playout.add(ByteArray(300*48),40000)
        assertNotNull(playout.next(40000,100))
        jitter.starved(40250)
        assertEquals(650,jitter.targetMs)
        jitter.starved(40300)
        assertEquals(650,jitter.targetMs)
        jitter.starved(41250)
        assertEquals(850,jitter.targetMs)
    }
}

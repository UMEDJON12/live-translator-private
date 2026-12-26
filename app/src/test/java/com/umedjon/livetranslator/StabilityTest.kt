package com.umedjon.livetranslator

import org.junit.Assert.*
import org.junit.Test

class StabilityTest {
    @Test fun recoveryFiresOnceForRevalidationAndNetworkSwitch() {
        val network = NetworkRecovery<String>()
        assertFalse(network.update("wifi",false))
        assertTrue(network.update("wifi",true))
        assertFalse(network.update("wifi",true))
        assertFalse(network.update("wifi",false))
        assertTrue(network.update("wifi",true))
        assertTrue(network.update("mobile",true))
        assertFalse(network.update("wifi",false))
        assertFalse(network.update("mobile",true))
    }

    @Test fun highPingAndShortCongestionKeepSpeechAndEndInOrder() {
        assertEquals(25000,GoogleLive.http.connectTimeoutMillis)
        assertEquals(22000,GoogleLive.http.pingIntervalMillis)
        val pending = Uplink()
        val sent = mutableListOf<String>()
        fun flush(bytes: Long) = pending.flush(1000,{ bytes }) { sent.add(it.text) }
        repeat(8) {
            pending.add(Packet("pcm$it"))
            assertTrue(flush(512L*1024))
        }
        pending.add(Packet(GoogleLive.end))
        assertTrue(flush(100L*1024))
        assertTrue(sent.isEmpty())
        assertTrue(flush(0))
        assertEquals((0..7).map { "pcm$it" } + GoogleLive.end,sent)
        assertEquals(0,pending.size)
    }

    @Test fun sustainedPressureKeepsNewestUnsentSpeechAndRetriesFailedSend() {
        val pending = Uplink()
        val sent = mutableListOf<String>()
        repeat(50) { i ->
            pending.add(Packet(i.toString()))
            assertTrue(pending.flush(i*100L,{ 100L*1024 }) { sent.add(it.text) })
        }
        assertEquals((0..9).map { it.toString() },sent)
        assertTrue(pending.congested)
        assertEquals(20,pending.size)
        assertFalse(pending.flush(5100,{ 0L }) { false })
        assertEquals(20,pending.size)
        pending.reconnect()
        assertTrue(pending.flush(5500,{ 0L }) { sent.add(it.text) })
        assertEquals((30..49).map { it.toString() },sent.takeLast(20))
    }

    @Test fun slowSetupPreservesBoundaryAndLatestSpeech() {
        val pending = Uplink()
        pending.add(Packet(GoogleLive.end))
        repeat(60) { pending.add(Packet(it.toString())) }
        val sent = mutableListOf<String>()
        assertTrue(pending.flush(30000,{ 0L }) { sent.add(it.text) })
        assertEquals(listOf(GoogleLive.end)+(16..59).map { it.toString() },sent)
    }

    @Test fun captureWarningExcludesServerTailSpeakerAndInactiveMedia() {
        val detector = CaptureWarning()
        val turn = LiveTurn()
        turn.input()
        turn.end()
        repeat(120) { assertFalse(detector.update(false,turn.finishing) { true }) }
        turn.complete()
        assertFalse(turn.finishing)
        repeat(120) { assertFalse(detector.update(false,true) { true }) }
        repeat(120) { assertFalse(detector.update(false,false) { false }) }
        repeat(99) { assertFalse(detector.update(false,false) { true }) }
        assertTrue(detector.update(false,false) { true })
        assertFalse(detector.update(true,false) { true })
    }
}

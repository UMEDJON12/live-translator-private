package com.umedjon.livetranslator

import com.umedjon.livetranslator.PlaybackProgress.State.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PauseTest {
    private val turn = LiveTurn()
    private val track = PlaybackProgress()

    @Test fun pauseEndsInputOnceEvenAfterAutomaticEnd() {
        turn.input()
        assertTrue(turn.end())
        assertTrue(JSONObject(GoogleLive.end).getJSONObject("realtimeInput").getBoolean("audioStreamEnd"))
        assertFalse(turn.end())
        assertTrue(turn.waiting)
        turn.complete()
        assertFalse(turn.end())
        assertFalse(turn.waiting)
        turn.input()
        assertTrue(turn.end())
        assertTrue(turn.waiting)
        turn.reset()
        assertFalse(turn.waiting)
    }

    @Test fun lateLastPacketAfterEmptyTrackMustPlayThrough() {
        val output = Playout()
        val frame = ByteArray(4800) { 2 }
        var written = 0L
        fun pump(now: Long) {
            while (true) {
                val part = output.next(now,100) ?: break
                written += part.size / 2
            }
        }
        turn.input()
        turn.audio()
        output.add(frame,0)
        pump(600)
        assertTrue(output.idle())
        assertEquals(2400L,written)
        assertTrue(turn.end())
        val played = written
        pump(2000)
        assertEquals(WAITING_FOR_TURN,track.state(turn.waiting,played,written))
        turn.audio()
        output.add(frame,2100)
        output.add(ByteArray(0),2100)
        turn.complete()
        assertFalse(output.idle())
        pump(2100)
        assertTrue(output.idle())
        assertEquals(4800L,written)
        assertEquals(BUFFERED,track.state(turn.waiting,played,written))
        assertEquals(BUFFERED,track.state(turn.waiting,written-1,written))
        assertEquals(DRAINED,track.state(turn.waiting,written,written))
    }

    @Test fun serverAndTrackCanFinishInEitherOrder() {
        turn.input()
        assertTrue(turn.end())
        assertEquals(BUFFERED,track.state(turn.waiting,1,2))
        assertEquals(WAITING_FOR_TURN,track.state(turn.waiting,2,2))
        turn.complete()
        assertEquals(DRAINED,track.state(turn.waiting,2,2))
        turn.audio()
        assertEquals(WAITING_FOR_TURN,track.state(turn.waiting,2,2))
    }

    @Test fun legacyShortTailCanRestartAfterAnUnderrun() {
        assertEquals(7200,track.padding(0,0,2400,9600))
        assertEquals(0,track.padding(10,0,9600,9600))
        assertEquals(0,track.padding(500,9600,12000,9600))
        assertEquals(0,track.padding(580,9600,12000,9600))
        assertEquals(7200,track.padding(620,9600,12000,9600))
        assertEquals(0,track.padding(700,9600,19200,9600))
        assertEquals(0,track.padding(800,12000,19200,9600))
        assertEquals(0,track.padding(1400,19200,19200,9600))
    }
}

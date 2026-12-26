package com.umedjon.livetranslator

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class DiagnosticsTest {
    @Test fun pressureDropsEventsButNotControlCommands() {
        val queue = LogQueue(8)
        val received = mutableListOf<Int>()
        repeat(4) { i -> assertTrue(queue.offer { received.add(i) }) }
        assertFalse(queue.offer { fail() })
        assertTrue(queue.offer(true) { received.add(4) })
        repeat(5) { queue.take().invoke() }
        assertEquals((0..4).toList(),received)
    }

    @Test fun noRequestOrServerTextInCrashOrEvent() {
        val dir = Files.createTempDirectory("private").toFile()
        try {
            val journal = Journal(dir)
            val payload = "AIza"+"Z".repeat(35)
            val pcm = java.util.Base64.getEncoder().encodeToString(ByteArray(256) { 3 })
            val error = IllegalArgumentException("Authorization: Bearer $payload $pcm",
                IllegalStateException("quota: alice@example.org /sdcard/private"))
            journal.append(123,Event.CRASH,"x-goog-api-key=$payload",error)
            journal.append(124,Event.API,pcm)
            val text = journal.snapshot().single().toString(Charsets.UTF_8)
            for (secret in listOf(payload,pcm,"alice","sdcard","Authorization","x-goog-api-key"))
                assertFalse(text.contains(secret))
            assertTrue(text.contains("quota"))
            assertTrue(text.contains("IllegalArgumentException"))
            assertTrue(text.contains("at com.umedjon"))
            assertTrue(text.contains(".123"))
            assertEquals("[…]",SafeLog.id(payload))
        } finally { dir.deleteRecursively() }
    }

    @Test fun rotatesRestoresLocalizesAndClears() {
        val dir = Files.createTempDirectory("log").toFile()
        try {
            val journal = Journal(dir,2000)
            repeat(200) { journal.append(it.toLong(),if (it%3==0) Event.NETWORK else Event.CONNECT,"n=$it") }
            val stats = journal.stats()
            assertTrue(stats.bytes <= 4000)
            assertEquals(40,stats.recent.size)
            assertEquals("n=199",stats.recent.first().detail)
            val lines = journal.snapshot().flatMap { it.inputStream().bufferedReader().readLines() }
            assertEquals(lines.size,stats.count)
            assertEquals(lines.count { "NETWORK" in it },stats.errors)
            assertEquals(stats,Journal(dir,2000).stats())
            assertTrue(stats.recent.first().render(true).contains("Подключение"))
            assertTrue(stats.recent.first().render(false).contains("Connecting"))
            journal.clear()
            assertEquals(LogStats(0,0,0,emptyList()),Journal(dir).stats())
        } finally { dir.deleteRecursively() }
    }

    @Test fun ttfaExcludesPreRollAndGapNeverSpansTurns() {
        val clock = TurnTiming()
        val events = mutableListOf<Pair<Event,Long>>()
        fun audio(now: Long) = clock.audio(now) { type,ms -> events.add(type to ms) }
        clock.sent(10,false,true)
        clock.sent(20,false)
        clock.sent(30,false)
        clock.sent(40,true)
        clock.sent(100,false)
        audio(120)
        audio(370)
        audio(621)
        clock.complete()
        audio(1000)
        assertEquals(listOf(Event.FIRST to 100L,Event.GAP to 251L,Event.FIRST to 900L),events)
    }

    @Test fun packetOverflowIsCounted() {
        val p = Playout()
        repeat(200) { p.add(ByteArray(4800),0) }
        assertEquals(0L,p.dropped)
        repeat(5) { p.add(ByteArray(4800),0) }
        assertEquals(5L,p.dropped)
        assertEquals(200*2400,p.queuedFrames)
    }
}

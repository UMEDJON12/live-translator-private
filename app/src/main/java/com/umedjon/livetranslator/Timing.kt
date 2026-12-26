package com.umedjon.livetranslator

// A socket has its own clock, including during goAway. The two look-behind
// frames are deliberately excluded. Only successful sends start TTFA.
internal class TurnTiming {
    private val starts = ArrayDeque<Long>()
    private var sending = false
    private var previous = -1L
    fun sent(now: Long, end: Boolean, preRoll: Boolean = false) {
        if (end) { sending = false; return }
        if (preRoll || sending) return
        sending = true
        if (starts.size == 32) starts.removeFirst()
        starts.addLast(now)
    }
    fun audio(now: Long, report: (Event,Long)->Unit) {
        if (previous < 0) starts.firstOrNull()?.let { report(Event.FIRST,now-it) }
        else if (now-previous > 250) report(Event.GAP,now-previous)
        previous = now
    }
    fun complete() {
        starts.removeFirstOrNull()
        if (starts.isEmpty()) sending = false
        previous = -1L
    }
}

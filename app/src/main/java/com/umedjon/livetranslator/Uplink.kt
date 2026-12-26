package com.umedjon.livetranslator

internal class Packet(val text: String, val preRoll: Boolean = false) {
    val end get() = text == GoogleLive.end
}

// OkHttp owns messages once send() accepts them. Keep enough audio on our side
// to ride out a short stall and discard only the oldest unsent audio on overflow.
internal class Uplink {
    private val queue = ArrayDeque<Packet>()
    private var highSince = -1L
    var congested = false
        private set
    val size get() = queue.size

    fun clear() {
        queue.clear()
        reconnect()
    }

    fun reconnect() {
        congested = false
        highSince = -1L
    }

    fun add(packet: Packet) {
        queue.addLast(packet)
        trim()
    }

    private fun trim() {
        val limit = if (congested) 20 else 45
        var dropped = 0
        while (size > limit) {
            // Preserve the boundary of a turn already sent, coalescing empty turns.
            val index = if (queue.first().end) 1 else 0
            if (!queue.removeAt(index).end) dropped++
        }
        if (dropped > 0) Diagnostics.log(Event.BACKLOG,"backpressure=$congested pending=$size dropped=$dropped")
    }

    // 512 KiB is the hard high-water mark. Throttle earlier for sustained
    // congestion so that seconds of stale speech don't accumulate inside OkHttp.
    private fun writable(bytes: Long, now: Long): Boolean {
        if (bytes < 96*1024) highSince = -1
        else if (highSince < 0) highSince = now
        val pressure = when {
            bytes >= 512*1024 -> true
            congested -> bytes > 64*1024
            else -> highSince >= 0 && now-highSince >= 1000
        }
        if (pressure != congested) {
            congested = pressure
            Diagnostics.log(Event.BACKLOG,"backpressure=$pressure queueSize=$bytes pending=$size")
            trim()
        }
        return !congested
    }

    // False means an actual send failure. Congestion leaves the socket open.
    fun flush(now: Long, bytes: () -> Long, send: (Packet) -> Boolean): Boolean {
        while (queue.isNotEmpty() && writable(bytes(),now)) {
            if (!send(queue.first())) return false
            queue.removeFirst()
        }
        return true
    }
}

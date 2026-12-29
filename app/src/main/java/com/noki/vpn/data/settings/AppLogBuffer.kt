package com.noki.vpn.data

/** A bounded staging queue: logging callers must not touch disk or AndroidKeyStore. */
internal class AppLogBuffer(private val capacity: Int = 512) {
    private val pending = ArrayDeque<AppLogEntry>()
    private var generation = 0L

    @Synchronized fun generation(): Long = generation

    /** Returns true when the caller must schedule the next background flush. */
    @Synchronized fun enqueue(entry: AppLogEntry, expectedGeneration: Long = generation): Boolean {
        if (generation != expectedGeneration) return false
        val schedule = pending.isEmpty()
        if (pending.size >= capacity) pending.removeFirst()
        pending.addLast(entry)
        return schedule
    }

    @Synchronized fun drain(expected: Long): List<AppLogEntry> {
        if (generation != expected) return emptyList()
        return pending.toList().also { pending.clear() }
    }

    @Synchronized fun invalidate() {
        generation++
        pending.clear()
    }
}

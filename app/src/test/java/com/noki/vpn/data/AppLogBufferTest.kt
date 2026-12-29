package com.noki.vpn.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLogBufferTest {
    @Test fun queueIsBoundedAndAnOldFlushCannotDrainNewOwnerEvents() {
        val buffer = AppLogBuffer(capacity = 2)
        fun event(value: String) = AppLogEntry("2026-01-01T00:00:00Z", "info", "test", value)
        assertTrue(buffer.enqueue(event("first")))
        buffer.enqueue(event("second"))
        buffer.enqueue(event("third"))
        val old = buffer.generation()
        assertEquals(listOf("second", "third"), buffer.drain(old).map { it.message })
        buffer.enqueue(event("stale"))
        buffer.invalidate()
        assertTrue(!buffer.enqueue(event("late-refresh-error"), old))
        buffer.enqueue(event("new"))
        assertTrue(!buffer.enqueue(event("late-upload-error"), old))
        assertTrue(buffer.drain(old).isEmpty())
        assertEquals(listOf("new"), buffer.drain(buffer.generation()).map { it.message })
    }
}

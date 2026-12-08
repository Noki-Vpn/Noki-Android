package com.noki.vpn.vpn

import android.os.Handler
import android.os.SystemClock
import java.util.IdentityHashMap

internal interface DelayedTaskScheduler {
    fun schedule(owner: Any, delayMillis: Long, task: () -> Unit)

    fun cancel(owner: Any)

    fun runDue(owner: Any) = Unit
}

internal class HandlerDelayedTaskScheduler(
    private val postDelayed: (Runnable, Long) -> Boolean,
    private val removeCallbacks: (Runnable) -> Unit,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : DelayedTaskScheduler {
    private val tasks = IdentityHashMap<Any, ScheduledTask>()

    internal constructor(handler: Handler) : this(handler::postDelayed, handler::removeCallbacks, SystemClock::elapsedRealtime)

    override fun schedule(owner: Any, delayMillis: Long, task: () -> Unit) {
        cancel(owner)
        lateinit var runnable: Runnable
        lateinit var scheduledTask: ScheduledTask
        runnable = Runnable {
            val shouldRun = synchronized(tasks) {
                if (tasks[owner] === scheduledTask) {
                    tasks.remove(owner)
                    true
                } else {
                    false
                }
            }
            if (shouldRun) task()
        }
        synchronized(tasks) {
            scheduledTask = ScheduledTask(runnable, nowMillis() + delayMillis)
            tasks[owner] = scheduledTask
            if (!postDelayed(runnable, delayMillis)) {
                if (tasks[owner] === scheduledTask) tasks.remove(owner)
            }
        }
    }

    override fun cancel(owner: Any) {
        val cancelledTask = synchronized(tasks) { tasks.remove(owner) }
        cancelledTask?.let { task -> removeCallbacks(task.runnable) }
    }

    override fun runDue(owner: Any) {
        val due = synchronized(tasks) { tasks[owner]?.takeIf { it.dueAt <= nowMillis() } } ?: return
        removeCallbacks(due.runnable)
        due.runnable.run()
    }

    private class ScheduledTask(val runnable: Runnable, val dueAt: Long)
}

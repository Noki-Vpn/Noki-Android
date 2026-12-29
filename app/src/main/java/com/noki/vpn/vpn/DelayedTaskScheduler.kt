package com.noki.vpn.vpn

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.util.IdentityHashMap
import java.util.UUID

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

internal class VpnWakeupAlarm<Key : Any>(private val context: Context, private val purpose: String) {
    private data class Registration<Key>(
        val key: Key,
        val operation: PendingIntent,
        val receiver: BroadcastReceiver,
    )

    private var registration: Registration<Key>? = null

    @Synchronized
    fun schedule(key: Key, triggerAt: Long, onDue: () -> Unit) {
        if (registration?.key == key) return
        cancel()
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        val action = "${context.packageName}.$purpose.${UUID.randomUUID()}"
        val operation = PendingIntent.getBroadcast(
            context, 0, Intent(action).setPackage(context.packageName), PendingIntent.FLAG_IMMUTABLE,
        )
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != action) return
                synchronized(this@VpnWakeupAlarm) {
                    if (registration?.receiver !== this) return
                    cancel()
                }
                onDue()
            }
        }
        runCatching {
            ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
            registration = Registration(key, operation, receiver)
            manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, operation)
        }.onFailure { error ->
            cancel()
            operation.cancel()
            SafeLog.w("AppVpnService", "Could not schedule VPN alarm $purpose", error)
        }
    }

    @Synchronized
    fun cancel() {
        val active = registration ?: return
        registration = null
        runCatching { context.getSystemService(AlarmManager::class.java)?.cancel(active.operation) }
        active.operation.cancel()
        runCatching { context.unregisterReceiver(active.receiver) }
    }
}

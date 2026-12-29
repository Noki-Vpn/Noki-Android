package com.noki.vpn.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.noki.vpn.MainActivity
import com.noki.vpn.MainViewModel
import com.noki.vpn.data.VpnConnectionState
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VpnForegroundResyncInstrumentedTest {
    @Test
    fun notificationStopThenForegroundResyncReportsDisconnected() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val states = LinkedBlockingQueue<String>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                states.offer(intent?.getStringExtra(AppVpnService.EXTRA_STATE).orEmpty())
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(AppVpnService.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val model = ViewModelProvider(activity)[MainViewModel::class.java]
                    assertEquals(VpnConnectionState.DISCONNECTED, model.uiState.connectionState)
                    states.clear()
                    activity.startService(VpnServiceCommands.stopIntent(activity))
                }
                assertEquals(VpnConnectionState.DISCONNECTED.name, states.awaitState())

                scenario.moveToState(Lifecycle.State.CREATED)
                // Simulate stale UI while the activity's receiver is unregistered.
                // onStart reads the live service snapshot directly on return.
                scenario.onActivity { activity ->
                    val model = ViewModelProvider(activity)[MainViewModel::class.java]
                    model.updateConnectionState(
                        state = VpnConnectionState.CONNECTING,
                        isSnapshot = true,
                        publicationRevision = AppVpnService.liveRuntimeState().revision,
                    )
                    assertEquals(VpnConnectionState.CONNECTING, model.uiState.connectionState)
                }
                scenario.moveToState(Lifecycle.State.RESUMED)
                scenario.onActivity { activity ->
                    val model = ViewModelProvider(activity)[MainViewModel::class.java]
                    assertEquals(VpnConnectionState.DISCONNECTED, model.uiState.connectionState)
                }
            }
        } finally {
            context.unregisterReceiver(receiver)
        }
    }

    private fun LinkedBlockingQueue<String>.awaitState(): String? =
        poll(10, TimeUnit.SECONDS)
}

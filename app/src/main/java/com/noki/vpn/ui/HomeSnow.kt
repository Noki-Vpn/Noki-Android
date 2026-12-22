package com.noki.vpn.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.toSize
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.delay
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

internal fun snowSeason(date: LocalDate): Boolean =
    (date.monthValue == 12 && date.dayOfMonth >= 25) || (date.monthValue == 1 && date.dayOfMonth <= 3)

@Composable
internal fun rememberHomeSnow(visible: Boolean): HomeSnow? {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    if (!visible || !lifecycle.isAtLeast(Lifecycle.State.RESUMED)) return null
    val context = LocalContext.current
    var season by remember { mutableStateOf(snowSeason(LocalDate.now())) }
    DisposableEffect(context) {
        val dates = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                season = snowSeason(LocalDate.now())
            }
        }
        val filter = IntentFilter(Intent.ACTION_DATE_CHANGED).apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(context, dates, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(dates) }
    }
    if (!season) return null
    val density = LocalDensity.current.density
    return remember(density) { HomeSnow(density) }
}

// Simulation runs in dp. All particles, the bank and the path are reused across frames.
internal class HomeSnow(private val scale: Float, private val random: Random = Random.Default) {
    private class Flake {
        var x = 0f
        var y = 0f
        var r = 0f
        var vx = 0f
        var vy = 0f
        var thrown = false
    }

    private val flakes = Array(112) { Flake() }
    private var count = 0
    private var viewport = Size.Zero
    private var time = 0f
    private val caps = FloatArray(44)
    private val bank = Path()
    private var origin = Offset.Zero
    private var plate = Rect.Zero
    private val white = Color(0xFFF0FAFF)
    private var lastShake = -1f
    private var lastPeak = -1f
    val depth get() = caps.max()

    fun anchor(modifier: Modifier) = modifier.onGloballyPositioned {
        anchor(Rect(it.positionInRoot(), it.size.toSize()))
    }

    fun anchor(bounds: Rect) { plate = bounds }

    private val left get() = (plate.left - origin.x) / scale + 17f
    private val width get() = plate.width / scale - 34f
    private val top get() = (plate.top - origin.y) / scale
    private fun reset(f: Flake, initial: Boolean = false) {
        f.x = random.nextFloat() * viewport.width
        f.y = if (initial) random.nextFloat() * viewport.height else -4f
        f.r = .65f + random.nextFloat() * 1.65f
        f.vy = 24f + 19f * f.r + random.nextFloat() * 20f
        f.vx = random.nextFloat() * 10f - 3f
        f.thrown = false
    }

    fun step(seconds: Float, pixels: Size) {
        val next = Size(pixels.width / scale, pixels.height / scale)
        if (next != viewport) {
            viewport = next
            count = (next.width * next.height / 5000f).toInt().coerceIn(36, flakes.size)
            repeat(count) { reset(flakes[it], initial = true) }
        }
        val dt = seconds.coerceIn(0f, .06f)
        time += dt
        for (i in 0 until count) {
            val f = flakes[i]
            val previous = f.y + f.r
            if (f.thrown) f.vy += 500f * dt
            f.x += (f.vx + 12f * sin(time * 1.5f + i)) * dt
            f.y += f.vy * dt
            if (f.y > viewport.height + 5 || f.x !in -6f..(viewport.width + 6f)) {
                reset(f)
                continue
            }
            if (f.thrown || width <= 0f || f.x < left || f.x >= left + width) continue
            val cell = (((f.x - left) / width) * caps.size).toInt().coerceIn(caps.indices)
            val surface = top - caps[cell]
            if (previous <= surface && f.y + f.r >= surface) {
                for (j in maxOf(1, cell - 3)..minOf(caps.lastIndex - 1, cell + 3)) {
                    val amount = (4 - abs(j - cell)) * .34f * f.r
                    caps[j] = min(7f + 1.2f * sin(j * .66f), caps[j] + amount)
                }
                reset(f)
            }
        }
    }

    fun shake() {
        if (width <= 0f || depth == 0f || time - lastShake < .6f) return
        lastShake = time
        var i = 0
        for (j in caps.indices) {
            if (caps[j] > 0f && i < count) {
                val f = flakes[i++]
                f.x = left + width * j / caps.lastIndex
                f.y = top - caps[j]
                f.vx = random.nextFloat() * 200f - 100f
                f.vy = -65f - 115f * random.nextFloat()
                f.thrown = true
            }
        }
        caps.fill(0f)
    }

    fun acceleration(x: Float, y: Float, z: Float) {
        if (x * x + y * y + z * z < 19f * 19f) return
        if (time - lastPeak in 0.085f..0.52f) shake()
        if (time - lastPeak >= .085f) lastPeak = time
    }

    fun swipe(modifier: Modifier) = modifier.pointerInput(this) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val point = event.changes.firstOrNull { it.id == down.id } ?: break
                val delta = point.position - down.position
                if (abs(delta.x) > 72f * scale && abs(delta.y) < abs(delta.x) * .55f) {
                    shake()
                    break
                }
            } while (point.pressed)
        }
    }

    private fun DrawScope.drawBank() {
        if (width <= 0 || depth == 0f) return
        bank.reset()
        bank.moveTo(left * scale, (top + 1f) * scale)
        val dx = width / caps.lastIndex
        for (i in 0 until caps.lastIndex) {
            val x = left + i * dx
            bank.quadraticTo(x * scale, (top - caps[i]) * scale, (x + .5f * dx) * scale,
                (top - (caps[i] + caps[i + 1]) * .5f) * scale)
        }
        bank.lineTo((left + width) * scale, (top + 1f) * scale)
        bank.close()
        drawPath(bank, white, alpha = .92f)
    }

    @Composable
    fun Layer() {
        val context = LocalContext.current
        DisposableEffect(context) {
            val manager = context.getSystemService(SensorManager::class.java)
            val listener = object : SensorEventListener {
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
                override fun onSensorChanged(event: SensorEvent) {
                    acceleration(event.values[0], event.values[1], event.values[2])
                }
            }
            val sensor = manager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (sensor != null) manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
            onDispose { manager?.unregisterListener(listener) }
        }
        var tick by remember { mutableLongStateOf(0L) }
        var pixels by remember { mutableStateOf(Size.Zero) }
        LaunchedEffect(this@HomeSnow) {
            var previous = withFrameNanos { it }
            while (true) {
                delay(25L)
                withFrameNanos {
                    if (pixels != Size.Zero) {
                        step((it - previous) / 1_000_000_000f, pixels)
                        previous = it
                        tick = it
                    }
                }
            }
        }
        Canvas(Modifier.fillMaxSize().graphicsLayer().onSizeChanged { pixels = it.toSize() }
            .onGloballyPositioned { origin = it.positionInRoot() }) {
            if (tick == 0L) return@Canvas
            for (i in 0 until count) {
                val f = flakes[i]
                drawCircle(white, f.r * scale, Offset(f.x * scale, f.y * scale), alpha = f.r * .36f)
            }
            drawBank()
        }
    }
}

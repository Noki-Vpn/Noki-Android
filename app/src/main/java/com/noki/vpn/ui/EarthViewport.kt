package com.noki.vpn.ui

import android.app.ActivityManager
import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.GLES20.*
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.TextureView
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import org.json.JSONObject
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.*

internal data class EarthView(val country: String?, val entry: String?, val wide: Boolean, val animate: Boolean) {
    // Surface creation, restoration and a new viewport size must start at their final pose.
    fun shouldFlyFrom(previous: EarthView?): Boolean =
        animate && previous != null && previous.wide == wide &&
            (previous.country != country || previous.entry != entry)
}

@Composable
internal fun EarthViewport(view: EarthView, frosted: Boolean) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    if (!lifecycle.isAtLeast(Lifecycle.State.RESUMED)) return
    val legacy = frosted && Build.VERSION.SDK_INT < 31
    val frost = remember { mutableStateOf<ImageBitmap?>(null) }
    AndroidView(
        factory = { EarthSurface(it) { image -> frost.value = image } },
        modifier = Modifier.fillMaxSize(),
        update = { it.show(view, legacy) },
        onRelease = { it.stop() },
    )
    if (legacy) frost.value?.let {
        Image(it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
    }
}

// Match a full HD landscape panel without allocating a 4K swap chain on UHD televisions.
internal fun earthRenderScale(width: Int, height: Int, lowMemory: Boolean): Float {
    val longest = max(width, height).coerceAtLeast(1)
    if (lowMemory || width <= height) return min(1f, (if (lowMemory) 896f else 1440f) / longest)
    return min(1f, sqrt((1920f * 1080f) / (width.toFloat() * height)))
}

// A TextureView keeps the terrain inside the same composited scene as the glass controls.
private class EarthSurface(
    context: Context,
    private val setFrost: (ImageBitmap?) -> Unit,
) : TextureView(context), TextureView.SurfaceTextureListener {
    private var view = EarthView(null, null, false, false)
    private var worker: EarthWorker? = null
    private val lowMemory = context.getSystemService(ActivityManager::class.java)?.isLowRamDevice == true

    init {
        isOpaque = true
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        surfaceTextureListener = this
    }

    // Pre-31 has no RenderEffect. Filter a tiny sample of the settled GL frame once,
    // never a full screen bitmap or a readback for every frame of the flight.
    private var frosted = false
    private var sampledAt = 0L
    private val sample = Runnable {
        if (!frosted || !isAvailable || width == 0 || height == 0) return@Runnable
        val divisor = max(6f * resources.displayMetrics.density, max(width, height) / 160f)
        val w = max(1, (width / divisor).roundToInt() / 4)
        val h = max(1, (height / divisor).roundToInt() / 4)
        val source = getBitmap(w * 4, h * 4) ?: return@Runnable
        val half = Bitmap.createScaledBitmap(source, w * 2, h * 2, true)
        val result = Bitmap.createScaledBitmap(half, w, h, true)
        source.recycle()
        half.recycle()
        sampledAt = surfaceTexture?.timestamp ?: 0L
        setFrost(result.asImageBitmap())
    }

    fun show(next: EarthView, legacyFrost: Boolean) {
        if (frosted != legacyFrost) {
            frosted = legacyFrost
            removeCallbacks(sample)
            if (frosted) post(sample) else setFrost(null)
        }
        if (view == next) return
        view = next
        worker?.target(next)
    }

    fun stop() {
        removeCallbacks(sample)
        sampledAt = 0L
        setFrost(null)
        worker?.close()
        worker = null
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        stop()
        worker = EarthWorker(context.applicationContext.assets, texture, lowMemory)
        onSurfaceTextureSizeChanged(texture, width, height)
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
        val scale = earthRenderScale(width, height, lowMemory)
        worker?.resize(max(1, (width * scale).roundToInt()), max(1, (height * scale).roundToInt()),
            resources.displayMetrics.density * scale, view)
    }

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        stop()
        return true
    }

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
        if (!frosted || sampledAt == texture.timestamp) return
        removeCallbacks(sample)
        postDelayed(sample, 120L)
    }
}

private class EarthWorker(
    private val assets: AssetManager,
    private val texture: SurfaceTexture,
    private val lowMemory: Boolean,
) {
    private val thread = HandlerThread("Noki Earth").apply { start() }
    private val handler = Handler(thread.looper)
    private var scene: EarthScene? = null
    private var display = EGL14.EGL_NO_DISPLAY
    private var context = EGL14.EGL_NO_CONTEXT
    private var surface = EGL14.EGL_NO_SURFACE
    @Volatile private var closed = false

    private fun open(): EarthScene {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(EGL14.eglInitialize(display, null, 0, null, 0))
        val attributes = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, IntArray(1), 0))
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        surface = EGL14.eglCreateWindowSurface(display, configs[0], texture, intArrayOf(EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, surface, surface, context))
        return EarthScene(assets, lowMemory)
    }

    // Keep the EGL context, atlas and geography while the window changes size.
    fun resize(width: Int, height: Int, density: Float, view: EarthView) = update(view) {
        texture.setDefaultBufferSize(width, height)
        val active = scene ?: open().also { scene = it }
        active.resize(width, height, density)
    }

    private val frame = object : Runnable {
        override fun run() {
            if (closed) return
            val active = scene ?: return
            val moving = active.draw()
            if (!closed && EGL14.eglSwapBuffers(display, surface) && moving) {
                handler.postDelayed(this, if (lowMemory) 32L else 16L)
            }
        }
    }

    fun target(view: EarthView) = update(view) {}

    private fun update(view: EarthView, prepare: () -> Unit) {
        if (closed) return
        handler.post {
            if (closed) return@post
            try {
                prepare()
                if (closed) return@post
                val active = scene ?: return@post
                active.target(view)
                handler.removeCallbacks(frame)
                frame.run()
            } catch (e: Exception) {
                if (!closed) Log.w("NokiEarth", "Unable to draw relief", e)
                close()
            }
        }
    }

    @Synchronized fun close() {
        if (closed) return
        closed = true
        handler.removeCallbacksAndMessages(null)
        handler.post {
            scene = null
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglReleaseThread()
                EGL14.eglTerminate(display)
            }
            thread.quitSafely()
        }
    }
}

private fun floats(size: Int): FloatBuffer =
    ByteBuffer.allocateDirect(size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer()

private class EarthProgram(vertex: String, fragment: String) {
    private val program = glCreateProgram()
    private val uniforms = mutableMapOf<String, Int>()

    init {
        fun attach(type: Int, source: String) {
            val shader = glCreateShader(type)
            glShaderSource(shader, source)
            glCompileShader(shader)
            val ok = IntArray(1)
            glGetShaderiv(shader, GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { glGetShaderInfoLog(shader) }
            glAttachShader(program, shader)
            glDeleteShader(shader)
        }
        attach(GL_VERTEX_SHADER, vertex)
        attach(GL_FRAGMENT_SHADER, fragment)
        glBindAttribLocation(program, 0, "position")
        glLinkProgram(program)
        val ok = IntArray(1)
        glGetProgramiv(program, GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { glGetProgramInfoLog(program) }
    }

    fun use() = glUseProgram(program)
    fun uniform(name: String) = uniforms.getOrPut(name) { glGetUniformLocation(program, name) }
    fun vector(name: String, value: FloatArray) = glUniform3fv(uniform(name), 1, value, 0)
}

private fun EarthCountryPoint.writeTo(buffer: FloatBuffer) {
    buffer.put(radius * cos(latitude) * cos(longitude))
        .put(radius * cos(latitude) * sin(longitude)).put(radius * sin(latitude))
}

// Stream only the active countries from the PC's packed geography. Skip all other polygons.
private class EarthGeography(private val assets: AssetManager) {
    val markers = mutableMapOf<String, EarthCountryPoint>()
    private var codes = emptySet<String>()
    private var lines = emptyList<FloatBuffer>()

    init {
        read { data ->
            repeat(data.readInt()) { markers[data.readUTF()] = data.point() }
        }
    }

    private fun DataInputStream.point() = EarthCountryPoint(readFloat(), readFloat(), readFloat())

    private fun read(block: (DataInputStream) -> Unit) {
        DataInputStream(assets.open("earth/countries.bin", AssetManager.ACCESS_STREAMING).buffered()).use {
            check(it.readInt() == 1)
            block(it)
        }
    }

    fun outlines(next: Set<String>): List<FloatBuffer> {
        if (codes == next) return lines
        val results = ArrayList<FloatBuffer>()
        if (next.isNotEmpty()) read { data ->
            repeat(data.readInt()) { data.readUTF(); data.skipBytes(12) }
            repeat(data.readInt()) {
                val selected = data.readUTF() in next
                repeat(data.readInt()) {
                    val count = data.readInt()
                    if (selected) {
                        val ring = floats(count * 3)
                        repeat(count) { data.point().writeTo(ring) }
                        ring.rewind()
                        results.add(ring)
                    } else check(data.skipBytes(count * 12) == count * 12)
                }
            }
        }
        codes = next
        lines = results
        return results
    }
}

private class EarthScene(
    private val assets: AssetManager, lowMemory: Boolean,
) {
    private fun asset(name: String) = assets.open("earth/$name").bufferedReader().use { it.readText() }
    private val terrain = EarthProgram(
        "attribute vec2 position; void main(){ gl_Position = vec4(position, 0., 1.); }",
        asset("earth.frag"),
    )
    private val geography = EarthGeography(assets)
    private val overlay = EarthProgram(
        """
        attribute vec3 position;
        uniform vec3 forward, right, up;
        uniform vec2 shift;
        uniform float aspect, lens, distanceToCenter;
        uniform mediump float diameter;
        varying mediump float facing;
        void main() {
            float depth = distanceToCenter + dot(position, forward);
            vec2 plane = vec2(dot(position, right), dot(position, up)) / (depth * lens) - 2. * shift;
            gl_Position = vec4(plane.x / aspect, plane.y, 0., 1.);
            gl_PointSize = diameter;
            facing = -dot(normalize(position), forward) * distanceToCenter;
        }
        """.trimIndent(),
        """
        precision mediump float;
        varying mediump float facing;
        uniform bool marker;
        uniform mediump float diameter;
        uniform float lineOpacity;
        uniform vec3 accent;
        void main() {
            if (facing < 1.016) discard;
            float alpha = lineOpacity;
            if (marker) {
                float edge = (0.5 - length(gl_PointCoord - 0.5)) * diameter;
                alpha = smoothstep(0., 1., edge);
            }
            gl_FragColor = vec4(accent, alpha);
        }
        """.trimIndent(),
    )
    private val quad = floats(8).apply { put(floatArrayOf(-1f,-1f, 1f,-1f, -1f,1f, 1f,1f)); rewind() }
    private val info = JSONObject(asset("manifest.json"))
    private val reference = info.getJSONObject("cameras").getJSONObject("overview")
    private val lens = tan(reference.getDouble("fovY") / 2).toFloat()
    private val overview = EarthCamera.fromManifest(reference).copy(distance = EarthCamera.OVERVIEW_DISTANCE)
    private val flight = EarthFlight(overview)
    private var lastView: EarthView? = null
    private val key = info.getJSONArray("keyDirection")
    private val light = listOf("right", "up", "forward").map { axis ->
        (0..2).sumOf { key.getDouble(it) * reference.getJSONArray(axis).getDouble(it) }.toFloat()
    }
    private var aspect = 1f
    private var pixel = 1f
    private var outlines = emptyList<FloatBuffer>()
    private val points = floats(6)
    private val route = floats(65 * 3)

    init {
        glEnableVertexAttribArray(0)
        terrain.use()
        val maxTexture = IntArray(1).also { glGetIntegerv(GL_MAX_TEXTURE_SIZE, it, 0) }[0]
        val options = BitmapFactory.Options().apply {
            inSampleSize = if (lowMemory || maxTexture < info.getJSONObject("atlas").getInt("width")) 2 else 1
        }
        val bitmap = assets.open("earth/relief-4k.png").use {
            checkNotNull(BitmapFactory.decodeStream(it, null, options))
        }
        try {
            glBindTexture(GL_TEXTURE_2D, IntArray(1).also { glGenTextures(1, it, 0) }[0])
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_REPEAT)
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
            uploadRelief(bitmap)
            glUniform2f(terrain.uniform("atlasSize"), bitmap.width.toFloat(), bitmap.height.toFloat())
        } finally {
            bitmap.recycle()
        }
        glUniform1f(terrain.uniform("heightRange"), info.getJSONObject("atlas").getDouble("heightRange").toFloat())
        glUniform3f(terrain.uniform("space"), NokiBgBase.red, NokiBgBase.green, NokiBgBase.blue)
        glUniform3f(terrain.uniform("atmosphere"), NokiAccentPrimary.red, NokiAccentPrimary.green, NokiAccentPrimary.blue)
        for (name in listOf("landLinear", "oceanLinear", "roughness", "rimIor")) {
            glUniform1f(terrain.uniform(name), info.getJSONObject("material").getDouble(name).toFloat())
        }
        overlay.use()
        glUniform3f(overlay.uniform("accent"), NokiAccentPrimary.red, NokiAccentPrimary.green, NokiAccentPrimary.blue)
        glEnable(GL_BLEND)
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA)
        check(glGetError() == GL_NO_ERROR)
    }

    // Pack the 16-bit height into R5:G6 and coverage into B5. An 11-bit height
    // step is smaller than the ray hit tolerance. Upload in strips, with no second atlas.
    private fun uploadRelief(bitmap: Bitmap) {
        val width = bitmap.width
        val rows = 32
        val colors = IntArray(width * rows)
        val packed = ByteBuffer.allocateDirect(colors.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGB, width, bitmap.height, 0, GL_RGB, GL_UNSIGNED_SHORT_5_6_5, null)
        for (y in 0 until bitmap.height step rows) {
            val height = min(rows, bitmap.height - y)
            bitmap.getPixels(colors, 0, width, 0, y, width, height)
            packed.clear()
            for (i in 0 until width * height) {
                val rgb = colors[i]
                packed.put((((rgb ushr 8) and 0xffe0) or ((rgb ushr 3) and 31)).toShort())
            }
            packed.flip()
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, y, width, height, GL_RGB, GL_UNSIGNED_SHORT_5_6_5, packed)
        }
    }

    fun resize(width: Int, height: Int, dp: Float) {
        aspect = width.toFloat() / height
        pixel = 1f / height
        glViewport(0, 0, width, height)
        terrain.use()
        glUniform2f(terrain.uniform("viewport"), width.toFloat(), height.toFloat())
        overlay.use()
        glUniform1f(overlay.uniform("aspect"), aspect)
        glUniform1f(overlay.uniform("diameter"), 8f * dp)
        glLineWidth(max(1f, 1.2f * dp))
    }

    fun target(view: EarthView) {
        val end = view.country?.let(geography.markers::get)
        val start = view.entry?.let(geography.markers::get)?.takeIf { it != end }
        val arc = if (start != null && end != null) start.routeTo(end) else emptyList()
        route.clear()
        arc.forEach { it.writeTo(route) }
        route.flip()
        points.clear()
        start?.writeTo(points)
        end?.writeTo(points)
        points.flip()
        outlines = geography.outlines(setOfNotNull(view.country, view.entry))
        val target = if (!view.wide && end == null && start == null) {
            EarthCamera.fromManifest(info.getJSONObject("cameras").getJSONObject("close")).copy(
                shift = androidx.compose.ui.geometry.Offset(-.19f, .52f),
            )
        } else earthCamera(overview, aspect, end ?: start, arc, lens, view.wide)
        flight.retarget(target, System.nanoTime(), immediate = !view.shouldFlyFrom(lastView))
        lastView = view
    }

    fun draw(): Boolean {
        val camera = flight.camera(System.nanoTime())
        val lon = camera.longitude
        val lat = camera.latitude
        val forward = floatArrayOf(-cos(lat) * cos(lon), -cos(lat) * sin(lon), -sin(lat))
        val right = floatArrayOf(-sin(lon), cos(lon), 0f)
        val up = floatArrayOf(-sin(lat) * cos(lon), -sin(lat) * sin(lon), cos(lat))
        fun EarthProgram.bindCamera() {
            use()
            vector("forward", forward)
            vector("right", right)
            vector("up", up)
            glUniform2f(uniform("shift"), camera.shift.x, camera.shift.y)
            glUniform1f(uniform("lens"), lens)
        }
        terrain.bindCamera()
        terrain.vector("eye", FloatArray(3) { -forward[it] * camera.distance })
        terrain.vector("light", FloatArray(3) { right[it] * light[0] + up[it] * light[1] + forward[it] * light[2] })
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, quad)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        overlay.bindCamera()
        glUniform1f(overlay.uniform("distanceToCenter"), camera.distance)
        glUniform1i(overlay.uniform("marker"), 0)
        fun drawLine(data: FloatBuffer, mode: Int) {
            if (!data.hasRemaining()) return
            glVertexAttribPointer(0, 3, GL_FLOAT, false, 0, data)
            glDrawArrays(mode, 0, data.limit() / 3)
        }
        if (outlines.isNotEmpty() || route.hasRemaining()) {
            // Jitter only the settled vector overlay. No extra terrain passes or multisample buffers.
            fun stroke(dx: Float, dy: Float) {
                glUniform2f(overlay.uniform("shift"), camera.shift.x + dx * pixel, camera.shift.y + dy * pixel)
                outlines.forEach { drawLine(it, GL_LINE_STRIP) }
                drawLine(route, GL_LINE_STRIP)
            }
            if (flight.moving) {
                glUniform1f(overlay.uniform("lineOpacity"), .84f)
                stroke(0f, 0f)
            } else {
                // Four rotated subpixel positions, composited to the same 84% opacity.
                glUniform1f(overlay.uniform("lineOpacity"), .36754447f)
                stroke(-.375f, .125f)
                stroke(-.125f, -.375f)
                stroke(.125f, .375f)
                stroke(.375f, -.125f)
                glUniform2f(overlay.uniform("shift"), camera.shift.x, camera.shift.y)
            }
        }
        glUniform1i(overlay.uniform("marker"), 1)
        drawLine(points, GL_POINTS)
        return flight.moving
    }
}

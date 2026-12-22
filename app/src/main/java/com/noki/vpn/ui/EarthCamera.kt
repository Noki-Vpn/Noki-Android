package com.noki.vpn.ui

import androidx.compose.ui.geometry.Offset
import org.json.JSONObject
import kotlin.math.*

internal data class EarthCamera(
    val longitude: Float,
    val latitude: Float,
    val distance: Float,
    val shift: Offset,
) {
    companion object {
        const val OVERVIEW_DISTANCE = 5.6f
        const val CLOSE_DISTANCE = 2.2f
        fun fromManifest(view: JSONObject): EarthCamera {
            val eye = view.getJSONArray("position")
            val x = eye.getDouble(0); val y = eye.getDouble(1); val z = eye.getDouble(2)
            val distance = sqrt(x * x + y * y + z * z)
            return EarthCamera(atan2(y, x).toFloat(), asin(z / distance).toFloat(), distance.toFloat(),
                Offset(view.getJSONArray("shift").getDouble(0).toFloat(), view.getJSONArray("shift").getDouble(1).toFloat()))
        }
    }
}

private data class EarthVector(val x: Double, val y: Double, val z: Double) {
    operator fun plus(b: EarthVector) = EarthVector(x + b.x, y + b.y, z + b.z)
    operator fun times(s: Double) = EarthVector(x * s, y * s, z * s)
    fun cross(b: EarthVector) = EarthVector(y * b.z - z * b.y, z * b.x - x * b.z, x * b.y - y * b.x)
    val length get() = sqrt(x * x + y * y + z * z)
}

private data class EarthRotation(val w: Double, val v: EarthVector) {
    operator fun times(b: EarthRotation) = EarthRotation(w * b.w - (v.x * b.v.x + v.y * b.v.y + v.z * b.v.z), b.v * w + v * b.w + v.cross(b.v))
    fun inverse() = EarthRotation(w, v * -1.0)
    fun log(): EarthVector {
        val sign = if (w < 0) -1.0 else 1.0
        return if (v.length < 1e-10) v * (2 * sign) else v * (2 * atan2(v.length, w * sign) / v.length * sign)
    }
    fun radial(): EarthVector = EarthVector(0.0, 0.0, 1.0).let { it + v.cross(it) * (2 * w) + v.cross(v.cross(it)) * 2.0 }
    companion object {
        fun exp(v: EarthVector): EarthRotation {
            val a = v.length
            return EarthRotation(cos(a / 2), v * if (a < 1e-10) .5 else sin(a / 2) / a)
        }
        fun camera(p: EarthCamera) = exp(EarthVector(0.0, 0.0, p.longitude.toDouble())) * exp(EarthVector(0.0, PI / 2 - p.latitude, 0.0))
    }
}

/** One elapsed-time flight. Analytic velocities survive retargeting; north-up is enforced at projection. */
internal class EarthFlight(initial: EarthCamera) {
    companion object { const val DURATION_NANOS = 1_500_000_000L }
    private data class Sample(val camera: EarthCamera, val angular: EarthVector, val distanceSpeed: Double, val shiftSpeed: Offset)
    private var rest = Sample(initial, EarthVector(0.0, 0.0, 0.0), 0.0, Offset.Zero)
    private var from = rest
    private var start = 0L
    private var rotation = EarthRotation.camera(initial)
    private var delta = EarthVector(0.0, 0.0, 0.0)
    var target = initial
        private set
    var moving = false
        private set

    fun retarget(next: EarthCamera, now: Long, immediate: Boolean = false) {
        if (next == target && !immediate) return
        from = sample(now)
        target = next
        start = now
        rotation = EarthRotation.camera(from.camera)
        delta = (EarthRotation.camera(next) * rotation.inverse()).log()
        moving = !immediate && from.camera != next
        if (!moving) rest = Sample(next, EarthVector(0.0, 0.0, 0.0), 0.0, Offset.Zero)
    }

    fun camera(now: Long): EarthCamera = sample(now).camera

    private fun sample(now: Long): Sample {
        if (!moving) return rest
        val elapsed = (now - start).coerceAtLeast(0) / 1e9
        if (now - start >= DURATION_NANOS) {
            moving = false
            rest = Sample(target, EarthVector(0.0, 0.0, 0.0), 0.0, Offset.Zero)
            return rest
        }
        fun hermite(a: Double, b: Double, velocity: Double, duration: Double = 1.5): Pair<Double, Double> {
            val t = (elapsed / duration).coerceIn(0.0, 1.0); val t2 = t * t; val t3 = t2 * t
            return ((2 * t3 - 3 * t2 + 1) * a + (t3 - 2 * t2 + t) * velocity * duration + (-2 * t3 + 3 * t2) * b) to
                (((6 * t2 - 6 * t) * a + (3 * t2 - 4 * t + 1) * velocity * duration + (-6 * t2 + 6 * t) * b) / duration)
        }
        val x = hermite(0.0, delta.x, from.angular.x); val y = hermite(0.0, delta.y, from.angular.y); val z = hermite(0.0, delta.z, from.angular.z)
        val rv = EarthVector(x.first, y.first, z.first); val speed = EarthVector(x.second, y.second, z.second)
        val angle = rv.length
        // SO(3) left Jacobian: true angular velocity, independent of the previous frame schedule.
        val omega = if (angle < 1e-6) speed + rv.cross(speed) * .5 + rv.cross(rv.cross(speed)) * (1.0 / 6) else
            speed + rv.cross(speed) * ((1 - cos(angle)) / (angle * angle)) + rv.cross(rv.cross(speed)) * ((angle - sin(angle)) / (angle * angle * angle))
        val radial = (EarthRotation.exp(rv) * rotation).radial()
        val radialSpeed = omega.cross(radial)
        val lon = atan2(radial.y, radial.x); val lat = asin(radial.z.coerceIn(-1.0, 1.0))
        val cosLat = cos(lat).coerceAtLeast(1e-8)
        val lonSpeed = (radial.x * radialSpeed.y - radial.y * radialSpeed.x) / (cosLat * cosLat)
        val latSpeed = radialSpeed.z / cosLat
        val difference = target.distance - from.camera.distance
        // Settle a zoom early when necessary to preserve velocity without crossing its framing bounds.
        val margin = if (from.distanceSpeed < 0) from.camera.distance - EarthCamera.CLOSE_DISTANCE else
            maxOf(EarthCamera.OVERVIEW_DISTANCE, from.camera.distance, target.distance) - from.camera.distance
        val distanceDuration = when {
            difference * from.distanceSpeed > 0 -> minOf(1.5, 3 * abs(difference / from.distanceSpeed))
            from.distanceSpeed != 0.0 -> minOf(1.5, 6 * margin.coerceAtLeast(0f) / abs(from.distanceSpeed))
            else -> 1.5
        }
        val distance = hermite(from.camera.distance.toDouble(), target.distance.toDouble(), from.distanceSpeed, distanceDuration.coerceAtLeast(1e-8))
        val sx = hermite(from.camera.shift.x.toDouble(), target.shift.x.toDouble(), from.shiftSpeed.x.toDouble())
        val sy = hermite(from.camera.shift.y.toDouble(), target.shift.y.toDouble(), from.shiftSpeed.y.toDouble())
        return Sample(EarthCamera(lon.toFloat(), lat.toFloat(), distance.first.toFloat(), Offset(sx.first.toFloat(), sy.first.toFloat())),
            EarthVector(latSpeed * sin(lon), -latSpeed * cos(lon), lonSpeed), distance.second, Offset(sx.second.toFloat(), sy.second.toFloat()))
    }
}

internal data class EarthCountryPoint(val longitude: Float, val latitude: Float, val radius: Float) {
    private fun radial() = EarthVector(cos(latitude.toDouble()) * cos(longitude.toDouble()), cos(latitude.toDouble()) * sin(longitude.toDouble()), sin(latitude.toDouble()))

    fun routeTo(exit: EarthCountryPoint): List<EarthCountryPoint> {
        val a = radial(); val b = exit.radial()
        val dot = (a.x * b.x + a.y * b.y + a.z * b.z).coerceIn(-1.0, 1.0)
        val angle = acos(dot)
        val tangent = (b + a * -dot).let {
            if (it.length > 1e-7) it * (1 / it.length) else
                a.cross(if (abs(a.z) < .9) EarthVector(0.0, 0.0, 1.0) else EarthVector(1.0, 0.0, 0.0)).let { v -> v * (1 / v.length) }
        }
        return (0..64).map { step ->
            when (step) {
                0 -> this
                64 -> exit
                else -> {
                    val t = step / 64.0
                    val p = a * cos(angle * t) + tangent * sin(angle * t)
                    EarthCountryPoint(atan2(p.y, p.x).toFloat(), asin(p.z.coerceIn(-1.0, 1.0)).toFloat(),
                        (radius * (1 - t) + exit.radius * t + .016 * sin(PI * t)).toFloat())
                }
            }
        }
    }

    fun camera(overview: EarthCamera, route: List<EarthCountryPoint> = emptyList(), tanLimit: Float = .296f): EarthCamera {
        if (route.isEmpty()) return overview.copy(longitude = longitude, latitude = latitude, distance = EarthCamera.CLOSE_DISTANCE)
        val center = route[route.size / 2]
        val a = radial(); val b = center.radial()
        val facing = (a.x * b.x + a.y * b.y + a.z * b.z).coerceIn(0.0, 1.0)
        val distance = maxOf(EarthCamera.CLOSE_DISTANCE.toDouble(),
            1.016 * (facing + sqrt(1 - facing * facing) / tanLimit.coerceAtLeast(.02f)), 1.016 / facing.coerceAtLeast(.1) + .05)
        return overview.copy(longitude = center.longitude, latitude = center.latitude, distance = distance.toFloat())
    }


}

// In landscape, keep the same horizon when automatic selection resolves to a country.
private fun wideGlobeCamera(
    overview: EarthCamera, aspect: Float, focusPoint: EarthCountryPoint?, lens: Float, center: Offset,
): EarthCamera? {
    // Measure the radius in screen heights. The limb starts at 52.5% across and 6% down.
    val radius = (.17f + .25f * aspect).coerceIn(.50f, .64f)
    val tangent = 2f * lens * radius
    val distance = sqrt(1f + 1f / (tangent * tangent))
    val shift = Offset(-.025f * aspect - radius, radius - .44f)
    if (focusPoint == null) return overview.copy(distance = distance, shift = shift)

    // Intersect the ray at (75.5%, 48%) with the marker sphere, then turn the
    // globe under that point. A fixed longitude offset would drift at high latitudes.
    val ray = (shift - center) * (2f * lens)
    val d = distance / focusPoint.radius
    val slopeSquared = ray.getDistanceSquared()
    val discriminant = 1f - slopeSquared * (d * d - 1f)
    if (discriminant <= 0f) return null
    val depth = (d - sqrt(discriminant)) / (1f + slopeSquared)
    // At a pole the requested offset may be impossible with north up. Fit the full globe instead.
    val parallel = cos(focusPoint.latitude)
    if (abs(ray.x * depth) >= parallel) return null
    val yaw = asin(-ray.x * depth / parallel)
    val latitude = atan2(sin(focusPoint.latitude), parallel * cos(yaw)) - atan2(ray.y * depth, d - depth)
    if (abs(latitude) > 1.52f) return null
    return EarthCamera(focusPoint.longitude + yaw, latitude, distance, shift)
}

// Fit the route to the space left by the controls, in normalised coordinates.
internal fun earthCamera(
    overview: EarthCamera, aspect: Float, focusPoint: EarthCountryPoint?,
    route: List<EarthCountryPoint>, lens: Float, wide: Boolean,
): EarthCamera {
    val center = if (wide) Offset(-.255f * aspect, -.02f) else Offset(0f, -.04f)
    if (wide && route.isEmpty()) {
        wideGlobeCamera(overview, aspect, focusPoint, lens, center)?.let { return it }
    }
    val free = if (wide) minOf(.80f, aspect * .43f) else minOf(.40f, aspect * .86f)
    val limit = (lens * free).coerceAtLeast(.02f)
    val pose = focusPoint?.camera(overview, route, limit) ?: overview
    if (wide || focusPoint == null) {
        // Even a short MultiHop arc must keep the globe out of the left column.
        return pose.copy(
            distance = maxOf(pose.distance, 1.016f * sqrt(1f + 1f / (limit * limit))),
            shift = center,
        )
    }
    if (route.isNotEmpty()) return pose.copy(shift = center)
    // A steeper angle leaves the top of a portrait viewport clear for the live metrics.
    val lon = pose.longitude + Math.toRadians(21.0).toFloat()
    val lat = (pose.latitude - Math.toRadians(27.0).toFloat()).coerceIn(-1.52f, 1.52f)
    val facing = cos(pose.latitude) * cos(lat) * cos(pose.longitude - lon) + sin(pose.latitude) * sin(lat)
    val zoom = focusPoint.radius / (2 * lens * (pose.distance - focusPoint.radius * facing))
    val x = cos(pose.latitude) * sin(pose.longitude - lon)
    val y = cos(lat) * sin(pose.latitude) - sin(lat) * cos(pose.latitude) * cos(pose.longitude - lon)
    return pose.copy(longitude = lon, latitude = lat, shift = Offset(0f, .025f) + Offset(x, y) * zoom)
}

package org.cue.nashikbus.logic

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Pure-Kotlin geodesy helpers (no Android dependency, so they are unit-testable). */
object GeoMath {
    private const val EARTH_RADIUS_M = 6_371_000.0

    /** Haversine great-circle distance in metres. */
    fun distance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
        return EARTH_RADIUS_M * 2 * atan2(sqrt(a.coerceIn(0.0, 1.0)), sqrt((1 - a).coerceIn(0.0, 1.0)))
    }

    /** Cheap equirectangular distance, accurate to well under 1% at city scale. Used only for pre-filtering. */
    fun approxDistance(lat1: Double, lon1: Double, lat2: Double, lon2: Double, cosLat: Double): Double {
        val x = Math.toRadians(lon2 - lon1) * cosLat
        val y = Math.toRadians(lat2 - lat1)
        return EARTH_RADIUS_M * sqrt(x * x + y * y)
    }

    /** Initial bearing from point 1 to point 2, 0..360 degrees clockwise from north. */
    fun bearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dl = Math.toRadians(lon2 - lon1)
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    /** Signed smallest difference a - b in degrees, in -180..180. */
    fun angleDiff(a: Double, b: Double): Double = ((a - b + 540.0) % 360.0) - 180.0

    fun absAngleDiff(a: Double, b: Double): Double = abs(angleDiff(a, b))
}


package org.cue.nashikbus.logic

import org.cue.nashikbus.data.BusStop
import kotlin.math.roundToInt

object NearestFinder {
    fun find(stops: List<BusStop>, lat: Double, lon: Double): NearestStop? {
        var best: BusStop? = null
        var bestDistance = Double.MAX_VALUE
        for (s in stops) {
            val d = GeoMath.distance(lat, lon, s.lat, s.lon)
            if (d < bestDistance) { bestDistance = d; best = s }
        }
        val stop = best ?: return null
        return NearestStop(stop, (bestDistance / 10.0).roundToInt() * 10, GeoMath.bearing(lat, lon, stop.lat, stop.lon))
    }
}


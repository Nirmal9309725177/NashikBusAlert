package org.cue.nashikbus.logic

import org.cue.nashikbus.data.BusStop
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt

data class Fix(
    val lat: Double,
    val lon: Double,
    val accuracy: Float? = null,
    val speedMps: Float? = null,
    val bearingDeg: Float? = null
)

enum class Stage { APPROACHING, ARRIVING, PASSED }

data class Alert(val stop: BusStop, val stage: Stage, val distanceMeters: Int)

/**
 * Decides when to announce a bus stop. Pure logic, driven by GPS fixes.
 *
 *  - APPROACHING alert once a stop is within [earlyMeters] (300 m) and still ahead of the travel direction.
 *  - ARRIVING alert once it is within [finalMeters] (150 m).
 *  - PASSED alert once a fully announced stop is behind the traveller: more than [passedMeters]
 *    (120 m) past it, still moving, so the traveller hears the stop they have just gone by.
 *  - A stop that was announced is not announced again until the traveller has gone more than
 *    [resetMeters] away AND [repeatCooldownMs] has passed.
 *  - Stops behind the direction of travel, or whose distance is growing, are not announced
 *    (the PASSED alert is the one exception, by design).
 *  - Same-named stops within 150 m (opposite sides of a road) are treated as one stop.
 */
class StopDetector(
    private val earlyMeters: Double = 300.0,
    private val finalMeters: Double = 150.0,
    private val aheadToleranceDeg: Double = 75.0,
    private val resetMeters: Double = 450.0,
    private val repeatCooldownMs: Long = 5 * 60_000L,
    private val minGapMs: Long = 5_000L,
    private val maxAccuracyMeters: Float = 80f,
    private val passedMeters: Double = 120.0
) {
    private class Track(val stop: BusStop, var level: Int, var lastDistance: Double, var alertedAt: Long)

    private class Candidate(val stop: BusStop, val stage: Stage, val distance: Double)

    private val tracks = HashMap<String, Track>()
    private var heading: Double? = null
    private var headingAnchor: Pair<Double, Double>? = null
    private var lastAlertAt = -1L

    /** Approximate distance to the closest stop at the last accepted fix (used to save battery). */
    var nearestMeters: Double = Double.MAX_VALUE
        private set

    fun reset() {
        tracks.clear()
        heading = null
        headingAnchor = null
        lastAlertAt = -1L
        nearestMeters = Double.MAX_VALUE
    }

    fun update(stops: List<BusStop>, fix: Fix, nowMs: Long): Alert? {
        if (fix.accuracy != null && fix.accuracy > maxAccuracyMeters) return null
        updateHeading(fix)

        val cosLat = cos(Math.toRadians(fix.lat))
        var nearest = Double.MAX_VALUE
        var best: Candidate? = null

        for (s in stops) {
            val approx = GeoMath.approxDistance(fix.lat, fix.lon, s.lat, s.lon, cosLat)
            if (approx < nearest) nearest = approx
            if (approx > PREFILTER_METERS) continue

            val d = GeoMath.distance(fix.lat, fix.lon, s.lat, s.lon)
            val track = tracks[s.id]
            val previousDistance = track?.lastDistance
            track?.lastDistance = d
            if (d > earlyMeters) continue

            val t = track ?: Track(s, 0, d, -1L).also { tracks[s.id] = it }
            val stage = if (d <= finalMeters) Stage.ARRIVING else Stage.APPROACHING
            val neededLevel = if (stage == Stage.ARRIVING) 2 else 1
            if (t.level >= neededLevel) continue
            if (!isAhead(fix, s, d)) continue
            if (stage == Stage.APPROACHING && previousDistance != null && d > previousDistance + 10.0) continue

            val current = best
            val better = current == null ||
                (stage == Stage.ARRIVING && current.stage == Stage.APPROACHING) ||
                (stage == current.stage && d < current.distance)
            if (better) best = Candidate(s, stage, d)
        }
        nearestMeters = nearest

        pruneTracks(fix, nowMs)

        val passed = findPassed(stops, fix, nowMs)
        val chosen = best ?: passed ?: return null
        if (lastAlertAt >= 0 && nowMs - lastAlertAt < minGapMs) return null

        val alert = chosen as? Alert
        if (alert != null) {
            val level = if (alert.stage == Stage.ARRIVING) 2 else 1
            markAnnounced(stops, alert.stop, level, nowMs)
            lastAlertAt = nowMs
            return alert
        }
        // PASSED: mark it announced so it never fires again, then announce it.
        markAnnounced(stops, (chosen as Alert).stop, 2, nowMs)
        lastAlertAt = nowMs
        return chosen as Alert
    }

    /**
     * The third announcement: a stop already announced as ARRIVING that the traveller has now gone
     * more than [passedMeters] past (and is still moving away from it). Returns null unless exactly
     * one such stop exists and no APPROACHING/ARRIVING alert is pending.
     */
    private fun findPassed(stops: List<BusStop>, fix: Fix, nowMs: Long): Alert? {
        val moving = (fix.speedMps ?: 0f) >= 1.0f
        if (!moving) return null
        var candidate: BusStop? = null
        var candidateDistance = 0.0
        var count = 0
        for (s in stops) {
            val t = tracks[s.id] ?: continue
            if (t.level < 2) continue // only fully announced (arriving) stops can be "passed"
            val d = GeoMath.distance(fix.lat, fix.lon, s.lat, s.lon)
            if (d <= passedMeters) continue
            val behind = if (heading != null) {
                val toStop = GeoMath.bearing(fix.lat, fix.lon, s.lat, s.lon)
                GeoMath.absAngleDiff(toStop, heading!!) > aheadToleranceDeg
            } else {
                // No heading known: the traveller moved away from the stop since it was announced.
                d > t.lastDistance
            }
            if (!behind) continue
            count++
            if (candidate == null || d > candidateDistance) {
                candidate = s
                candidateDistance = d
            }
        }
        val stop = candidate ?: return null
        if (count > 1) return null // ambiguous: two announced stops behind at once, skip
        return Alert(stop, Stage.PASSED, roundDistance(candidateDistance))
    }

    private fun roundDistance(d: Double): Int = max(10, (d / 10.0).roundToInt() * 10)

    private fun markAnnounced(stops: List<BusStop>, announced: BusStop, level: Int, nowMs: Long) {
        fun mark(s: BusStop) {
            val t = tracks.getOrPut(s.id) { Track(s, 0, Double.MAX_VALUE, -1L) }
            if (t.level < level) t.level = level
            t.alertedAt = nowMs
        }
        mark(announced)
        val key = announced.name.trim().lowercase()
        if (key.isEmpty()) return
        for (s in stops) {
            if (s.id == announced.id || s.name.trim().lowercase() != key) continue
            if (GeoMath.distance(announced.lat, announced.lon, s.lat, s.lon) <= 150.0) mark(s)
        }
    }

    private fun pruneTracks(fix: Fix, nowMs: Long) {
        val iterator = tracks.values.iterator()
        while (iterator.hasNext()) {
            val t = iterator.next()
            val d = GeoMath.distance(fix.lat, fix.lon, t.stop.lat, t.stop.lon)
            if (d > resetMeters && (t.level == 0 || nowMs - t.alertedAt >= repeatCooldownMs)) iterator.remove()
        }
    }

    private fun isAhead(fix: Fix, stop: BusStop, distance: Double): Boolean {
        if (distance <= 40.0) return true
        val h = heading ?: return true
        val toStop = GeoMath.bearing(fix.lat, fix.lon, stop.lat, stop.lon)
        return GeoMath.absAngleDiff(toStop, h) <= aheadToleranceDeg
    }

    private fun updateHeading(fix: Fix) {
        val speed = fix.speedMps
        val bearing = fix.bearingDeg
        if (bearing != null && speed != null && speed >= 1.5f) {
            heading = bearing.toDouble()
            headingAnchor = fix.lat to fix.lon
            return
        }
        val anchor = headingAnchor
        if (anchor == null) {
            headingAnchor = fix.lat to fix.lon
            return
        }
        if (GeoMath.distance(anchor.first, anchor.second, fix.lat, fix.lon) >= 25.0) {
            heading = GeoMath.bearing(anchor.first, anchor.second, fix.lat, fix.lon)
            headingAnchor = fix.lat to fix.lon
        }
    }

    private companion object {
        const val PREFILTER_METERS = 700.0
    }
}


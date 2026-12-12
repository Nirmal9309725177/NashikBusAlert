package org.cue.nashikbus.logic

import org.cue.nashikbus.data.BusStop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Test stops are placed on a synthetic road only inside these tests; the app itself ships no stop data. */
class StopDetectorTest {
    private val stop = BusStop(id = "node/1", name = "Test Stop", lat = 20.0, lon = 73.8)

    // 0.001 degrees of latitude is about 111 m.
    private fun northbound(lat: Double) = Fix(lat, 73.8, accuracy = 8f, speedMps = 10f, bearingDeg = 0f)

    @Test fun announcesApproachingThenArrivingThenPassed() {
        val d = StopDetector()
        val stops = listOf(stop)
        assertNull(d.update(stops, northbound(19.9960), 0))            // ~445 m: too far

        val approaching = d.update(stops, northbound(19.9975), 10_000)  // ~278 m
        assertNotNull(approaching)
        assertEquals(Stage.APPROACHING, approaching!!.stage)

        assertNull(d.update(stops, northbound(19.9980), 20_000))        // ~222 m: already announced

        val arriving = d.update(stops, northbound(19.9990), 30_000)     // ~111 m
        assertNotNull(arriving)
        assertEquals(Stage.ARRIVING, arriving!!.stage)

        assertNull(d.update(stops, northbound(19.9995), 40_000))        // no repeat

        // Third announcement: more than 120 m past the arriving stop, still moving.
        val passedFar = d.update(stops, northbound(20.0015), 60_000)    // ~167 m past
        assertNotNull(passedFar)
        assertEquals(Stage.PASSED, passedFar!!.stage)

        assertNull(d.update(stops, northbound(20.0025), 70_000))        // passed announced only once
    }

    @Test fun passedIsNotAnnouncedWhenStopped() {
        val d = StopDetector()
        d.update(listOf(stop), northbound(19.9990), 0)                  // arriving
        // Standing still (no speed) at a fix that is also the first fix for the heading: no PASSED alert.
        val still = Fix(20.0015, 73.8, accuracy = 8f)
        assertNull(d.update(listOf(stop), still, 10_000))
    }

    @Test fun ignoresStopBehindTheDirectionOfTravel() {
        val d = StopDetector()
        // Stop is ~278 m south while travelling north.
        assertNull(d.update(listOf(stop), northbound(20.0025), 0))
        assertNull(d.update(listOf(stop), northbound(20.0030), 10_000))
    }

    @Test fun ignoresVeryInaccurateFixes() {
        val d = StopDetector()
        val bad = Fix(19.9990, 73.8, accuracy = 200f, speedMps = 10f, bearingDeg = 0f)
        assertNull(d.update(listOf(stop), bad, 0))
    }

    @Test fun jumpingStraightInsideAnnouncesArrival() {
        val d = StopDetector()
        val alert = d.update(listOf(stop), northbound(19.9990), 0)
        assertEquals(Stage.ARRIVING, alert!!.stage)
    }

    @Test fun oppositeSideStopWithSameNameIsNotAnnouncedTwice() {
        val d = StopDetector()
        val twin = stop.copy(id = "node/2", lat = 20.0, lon = 73.80025) // about 26 m away
        val stops = listOf(stop, twin)
        assertNotNull(d.update(stops, northbound(19.9975), 0))
        assertNull(d.update(stops, northbound(19.9978), 10_000))
    }

    @Test fun tracksNearestDistanceForPowerSaving() {
        val d = StopDetector()
        d.update(listOf(stop), northbound(19.9900), 0)
        assertEquals(1_112.0, d.nearestMeters, 20.0)
    }
}


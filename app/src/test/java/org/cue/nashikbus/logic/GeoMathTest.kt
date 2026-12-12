package org.cue.nashikbus.logic

import org.junit.Assert.assertEquals
import org.junit.Test

class GeoMathTest {
 @Test fun distanceOfOneMillidegreeLatitudeIsAbout111Metres() {
 assertEquals(111.2, GeoMath.distance(20.0, 73.8, 20.001, 73.8), 0.5)
 }

 @Test fun bearingsPointTheRightWay() {
 assertEquals(0.0, GeoMath.bearing(20.0, 73.8, 20.01, 73.8), 0.5)
 assertEquals(90.0, GeoMath.bearing(20.0, 73.8, 20.0, 73.81), 0.5)
 assertEquals(180.0, GeoMath.bearing(20.01, 73.8, 20.0, 73.8), 0.5)
 }

 @Test fun angleDiffWrapsAround() {
 assertEquals(20.0, GeoMath.angleDiff(10.0, 350.0), 0.001)
 assertEquals(-20.0, GeoMath.angleDiff(350.0, 10.0), 0.001)
 }
}

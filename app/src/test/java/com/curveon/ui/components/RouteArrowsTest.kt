package com.curveon.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Where the route line is ridden both ways, for its two rows of direction arrows. */
class RouteArrowsTest {
    // About 1 m in degrees at 60° N.
    private val mLat = 1 / 110_540.0
    private val mLon = 1 / (111_320.0 * 0.5)

    private fun line(vararg pts: Pair<Double, Double>) = Pair(
        DoubleArray(pts.size) { 60.0 + pts[it].second * mLat },
        DoubleArray(pts.size) { 5.0 + pts[it].first * mLon }
    )

    @Test
    fun `a straight line is ridden one way`() {
        val (lat, lon) = line(0.0 to 0.0, 0.0 to 200.0, 0.0 to 400.0)
        assertTrue(bothWaysSegments(lat, lon).none { it })
    }

    @Test
    fun `out to a turning place and back along the same road is ridden both ways`() {
        // North 300 m, round a small turning loop, and back south 300 m along the same road, then on east.
        val (lat, lon) = line(
            0.0 to 0.0, 0.0 to 100.0, 0.0 to 300.0, 6.0 to 310.0, 0.0 to 320.0, -6.0 to 310.0,
            0.0 to 300.0, 0.0 to 100.0, 0.0 to 0.0, 200.0 to 0.0
        )
        val both = bothWaysSegments(lat, lon)
        assertEquals(lat.size - 1, both.size)
        assertTrue("in", both[1])
        assertTrue("back", both[6])
        assertFalse("on east, after the stretch ridden twice", both[8])
    }

    @Test
    fun `a road crossed, or a loop ridden round, is not ridden both ways`() {
        // A square loop that ends where it began, crossing its own start at right angles.
        val (lat, lon) = line(0.0 to -50.0, 0.0 to 200.0, 200.0 to 200.0, 200.0 to 0.0, -50.0 to 0.0)
        assertTrue(bothWaysSegments(lat, lon).none { it })
    }

    @Test
    fun `two lanes of a road a little apart still count`() {
        // Back along the other carriageway 5 m to the side.
        val (lat, lon) = line(0.0 to 0.0, 0.0 to 300.0, 5.0 to 305.0, 5.0 to 0.0)
        val both = bothWaysSegments(lat, lon)
        assertTrue(both[0] && both[2])
    }

    @Test
    fun `eastern longitudes do not distort north-south lanes`() {
        // At lon=30°E (e.g. Kirkenes/Finland), absolute lon*cos(lat) sheared north-south roads by ~24°.
        val mLon70 = 1 / (111_320.0 * kotlin.math.cos(Math.toRadians(70.0)))
        val pts = listOf(0.0 to 0.0, 0.0 to 300.0, 5.0 to 305.0, 5.0 to 0.0)
        val lat = DoubleArray(pts.size) { 70.0 + pts[it].second * mLat }
        val lon = DoubleArray(pts.size) { 30.0 + pts[it].first * mLon70 }
        val both = bothWaysSegments(lat, lon)
        assertTrue(both[0] && both[2])
    }

    @Test
    fun `out-and-back highlights outbound pass first and flips to return after turnaround`() {
        // Out north 300 m, small turning loop (~46 m), back south 300 m, then east 200 m.
        val (lat, lon) = line(
            0.0 to 0.0, 0.0 to 100.0, 0.0 to 300.0, 6.0 to 310.0, 0.0 to 320.0, -6.0 to 310.0,
            0.0 to 300.0, 0.0 to 100.0, 0.0 to 0.0, 200.0 to 0.0
        )
        val layout = analyzeBothWays(lat, lon)
        val twoWay = layout.stretches.filter { it.isBoth }
        assertEquals("outbound and return stretches", 2, twoWay.size)
        val outbound = twoWay[0]
        val ret = twoWay[1]
        assertTrue("paired with each other", ret.runId in outbound.partnerIds && outbound.runId in ret.partnerIds)

        // Preview (0 m) and mid-outbound (150 m): outbound is primary, return is secondary.
        assertEquals(setOf(outbound.runId), layout.primaryRunIds(0.0))
        assertEquals(setOf(outbound.runId), layout.primaryRunIds(150.0))
        assertEquals(setOf(outbound.runId), layout.primaryRunIds(outbound.endAlong - 1.0))

        // Past turnaround: return flips to primary while outbound becomes secondary.
        assertEquals(setOf(ret.runId), layout.primaryRunIds(outbound.endAlong + 1.0))
        assertEquals(setOf(ret.runId), layout.primaryRunIds(ret.startAlong + 100.0))

        // After leaving the two-way stretch: return stays primary so nothing flips behind the rider.
        assertEquals(setOf(ret.runId), layout.primaryRunIds(ret.endAlong + 100.0))
    }

    @Test
    fun `two separate out-and-back spurs flip independently`() {
        // Spur 1 at x=0 (north 200 m and back), east 300 m, Spur 2 at x=300 (north 200 m and back), east 200 m.
        val (lat, lon) = line(
            0.0 to 0.0, 0.0 to 200.0, 6.0 to 210.0, 0.0 to 220.0, -6.0 to 210.0, 0.0 to 200.0, 0.0 to 0.0,
            300.0 to 0.0,
            300.0 to 200.0, 306.0 to 210.0, 300.0 to 220.0, 294.0 to 210.0, 300.0 to 200.0, 300.0 to 0.0,
            500.0 to 0.0
        )
        val layout = analyzeBothWays(lat, lon)
        val twoWay = layout.stretches.filter { it.isBoth }
        assertEquals(4, twoWay.size)
        val (s1Out, s1Back, s2Out, s2Back) = twoWay

        // Before Spur 1 turnaround: both outbound passes are primary.
        assertEquals(setOf(s1Out.runId, s2Out.runId), layout.primaryRunIds(0.0))
        // After Spur 1 turnaround, before Spur 2 turnaround: Spur 1 flipped, Spur 2 still outbound.
        assertEquals(setOf(s1Back.runId, s2Out.runId), layout.primaryRunIds(s1Out.endAlong + 20.0))
        // After Spur 2 turnaround: both flipped to return.
        assertEquals(setOf(s1Back.runId, s2Back.runId), layout.primaryRunIds(s2Out.endAlong + 20.0))
    }

    @Test
    fun `three passes on the same road highlight first, second, then third in order`() {
        // Out north 250 m, loop, back south 250 m, loop, out north 250 m again.
        val (lat, lon) = line(
            0.0 to 0.0, 0.0 to 250.0, 6.0 to 260.0, 0.0 to 270.0, -6.0 to 260.0, 0.0 to 250.0,
            0.0 to 0.0, -6.0 to -10.0, 0.0 to -20.0, 6.0 to -10.0, 0.0 to 0.0,
            0.0 to 250.0
        )
        val layout = analyzeBothWays(lat, lon)
        val twoWay = layout.stretches.filter { it.isBoth }
        assertEquals(3, twoWay.size)
        val (p1, p2, p3) = twoWay

        assertEquals(setOf(p1.runId), layout.primaryRunIds(0.0))
        assertEquals(setOf(p2.runId), layout.primaryRunIds(p1.endAlong + 10.0))
        assertEquals(setOf(p3.runId), layout.primaryRunIds(p2.endAlong + 10.0))
    }

    @Test
    fun `routeArrowFeatures tags single, primary, and secondary roles`() {
        val (lat, lon) = line(
            0.0 to 0.0, 0.0 to 300.0, 6.0 to 310.0, 0.0 to 320.0, -6.0 to 310.0,
            0.0 to 300.0, 0.0 to 0.0, 200.0 to 0.0
        )
        val pts = lat.indices.map { com.curveon.data.model.GeoPoint(lat[it], lon[it]) }
        val analysis = analyzeRouteArrows(pts)

        val outboundRoles = analysis.toFeatureCollection(analysis.primaryRunIds(0.0)).features()!!.map { it.getStringProperty("role") }
        assertEquals(1, outboundRoles.count { it == ROLE_PRIMARY })
        assertEquals(1, outboundRoles.count { it == ROLE_SECONDARY })
        assertTrue(ROLE_SINGLE in outboundRoles)
        assertTrue("primary comes before secondary in preview", outboundRoles.indexOf(ROLE_PRIMARY) < outboundRoles.indexOf(ROLE_SECONDARY))

        val returnRoles = analysis.toFeatureCollection(analysis.primaryRunIds(320.0)).features()!!.map { it.getStringProperty("role") }
        assertTrue("after turnaround, return (second two-way stretch) is primary", returnRoles.indexOf(ROLE_SECONDARY) < returnRoles.indexOf(ROLE_PRIMARY))
    }
}

package com.curveon.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import com.curveon.data.model.GeoPoint
import com.curveon.ui.theme.*
import kotlinx.coroutines.flow.first
import org.maplibre.android.style.expressions.Expression as E
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point

internal const val ROLE_SINGLE = "single"
internal const val ROLE_PRIMARY = "primary"
internal const val ROLE_SECONDARY = "secondary"

/**
 * One contiguous stretch of the route line: either ridden one way ([runId] < 0) or one pass of a stretch ridden both
 * ways ([runId] >= 0, paired with every opposite-direction pass in [partnerIds]).
 */
internal data class ArrowStretch(
    val startIndex: Int,
    val endIndex: Int,
    val runId: Int,
    val startAlong: Double,
    val endAlong: Double,
    val partnerIds: Set<Int> = emptySet(),
) {
    val isBoth get() = runId >= 0
}

/**
 * Where a route doubles back on itself, grouped into paired passes so the pass the rider is currently following (or
 * reaches first) can be shown prominently while the opposite pass stays visible as a quieter two-way marker.
 */
internal class BothWaysLayout(
    val both: BooleanArray,
    val stretches: List<ArrowStretch>,
) {
    /**
     * Which two-way passes should be drawn as primary when the rider is [riderAlong] metres into the route (0 in
     * preview). For each overlapping group, the earliest pass not yet finished wins; once all passes in a group are
     * behind the rider, the last pass stays primary so nothing flips behind their back.
     */
    fun primaryRunIds(riderAlong: Double): Set<Int> {
        val byId = stretches.filter { it.isBoth }.associateBy { it.runId }
        if (byId.isEmpty()) return emptySet()
        val out = HashSet<Int>()
        for ((id, stretch) in byId) {
            val group = ArrayList<ArrowStretch>(stretch.partnerIds.size + 1)
            group += stretch
            for (p in stretch.partnerIds) byId[p]?.let { group += it }
            val winner = group.filter { it.endAlong >= riderAlong }.minByOrNull { it.startAlong }
                ?: group.maxByOrNull { it.endAlong }
            if (winner?.runId == id) out += id
        }
        return out
    }
}

/** Pre-computed route arrow layout and GeoJSON line strings; flipping primary/secondary only re-tags [geometries]. */
internal class RouteArrowAnalysis(
    val layout: BothWaysLayout,
    private val geometries: List<LineString>,
) {
    val both: BooleanArray get() = layout.both

    fun primaryRunIds(riderAlong: Double): Set<Int> = layout.primaryRunIds(riderAlong)

    fun toFeatureCollection(primaryRuns: Set<Int>): FeatureCollection {
        val out = ArrayList<Feature>(layout.stretches.size)
        for (i in layout.stretches.indices) {
            val s = layout.stretches[i]
            val role = when {
                !s.isBoth -> ROLE_SINGLE
                s.runId in primaryRuns -> ROLE_PRIMARY
                else -> ROLE_SECONDARY
            }
            out += Feature.fromGeometry(geometries[i]).also {
                it.addBooleanProperty("both", s.isBoth)
                it.addStringProperty("role", role)
            }
        }
        return FeatureCollection.fromFeatures(out)
    }

    companion object {
        val EMPTY = RouteArrowAnalysis(BothWaysLayout(BooleanArray(0), emptyList()), emptyList())
    }
}

/**
 * Analyses [lat]/[lon] into single-way and paired two-way stretches. A stretch counts as two-way where samples every
 * few metres along it have another part of the line within [BOTH_NEAR_M] heading the opposite way, for at least
 * [MIN_BOTH_M] (so a crossed road or touching bend is ignored).
 */
internal fun analyzeBothWays(lat: DoubleArray, lon: DoubleArray): BothWaysLayout {
    val n = lat.size
    if (n < 2) return BothWaysLayout(BooleanArray(0), emptyList())
    val alongAt = DoubleArray(n)
    for (i in 0 until n - 1) {
        alongAt[i + 1] = alongAt[i] + com.curveon.routing.Geo.distance(lat[i], lon[i], lat[i + 1], lon[i + 1])
    }
    if (n < 3) {
        return BothWaysLayout(
            BooleanArray(n - 1),
            listOf(ArrowStretch(0, n - 1, -1, 0.0, alongAt[n - 1]))
        )
    }
    // Metres in a local tangent plane around the route's middle latitude (avoids longitude-dependent shear at high longitudes).
    val lat0 = (lat.min() + lat.max()) / 2.0
    val lon0 = lon[0]
    val xScale = 111_320.0 * kotlin.math.cos(Math.toRadians(lat0))
    val x = DoubleArray(n) { (lon[it] - lon0) * xScale }
    val y = DoubleArray(n) { (lat[it] - lat0) * 110_540.0 }
    // Samples every STEP_M along the line: where, exact haversine distance along, heading (unit vector), which segment.
    val sx = ArrayList<Double>(); val sy = ArrayList<Double>(); val sd = ArrayList<Double>()
    val hx = ArrayList<Double>(); val hy = ArrayList<Double>(); val seg = ArrayList<Int>()
    for (i in 0 until n - 1) {
        val dx = x[i + 1] - x[i]; val dy = y[i + 1] - y[i]
        val len = kotlin.math.hypot(dx, dy)
        if (len < 0.01) continue
        val geoLen = alongAt[i + 1] - alongAt[i]
        var t = 0.0
        while (t < len) {
            sx += x[i] + dx * t / len; sy += y[i] + dy * t / len; sd += alongAt[i] + geoLen * (t / len)
            hx += dx / len; hy += dy / len; seg += i
            t += BOTH_STEP_M
        }
    }
    val cell = BOTH_NEAR_M
    fun key(cx: Long, cy: Long) = (cx shl 32) xor (cy and 0xffffffffL)
    val grid = HashMap<Long, MutableList<Int>>()
    for (k in sx.indices) grid.getOrPut(key(kotlin.math.floor(sx[k] / cell).toLong(), kotlin.math.floor(sy[k] / cell).toLong())) { ArrayList(2) } += k
    val hit = BooleanArray(sx.size)
    val nearestPartnerSd = DoubleArray(sx.size) { Double.NaN }
    for (k in sx.indices) {
        val cx = kotlin.math.floor(sx[k] / cell).toLong(); val cy = kotlin.math.floor(sy[k] / cell).toLong()
        var bestDist = BOTH_NEAR_M + 1.0
        var bestSd = Double.NaN
        for (ox in -1L..1L) for (oy in -1L..1L) {
            for (o in grid[key(cx + ox, cy + oy)] ?: continue) {
                if (kotlin.math.abs(sd[o] - sd[k]) < BOTH_APART_M) continue
                // Heading the other way: within about 35° of straight back.
                if (hx[k] * hx[o] + hy[k] * hy[o] > -0.82) continue
                val d = kotlin.math.hypot(sx[o] - sx[k], sy[o] - sy[k])
                if (d <= BOTH_NEAR_M && d < bestDist) { bestDist = d; bestSd = sd[o] }
            }
        }
        if (!bestSd.isNaN()) { hit[k] = true; nearestPartnerSd[k] = bestSd }
    }
    // Contiguous runs of hits along the line, split if the matched opposite pass jumps (partial overlaps), kept when long enough.
    val sampleRun = IntArray(sx.size) { -1 }
    var nextRunId = 0
    var k = 0
    while (k < sx.size) {
        if (!hit[k]) { k++; continue }
        var e = k
        while (e + 1 < sx.size && hit[e + 1] && kotlin.math.abs(nearestPartnerSd[e + 1] - nearestPartnerSd[e]) <= RUN_SPLIT_JUMP_M) e++
        if (sd[e] - sd[k] >= MIN_BOTH_M) {
            val id = nextRunId++
            for (s in k..e) sampleRun[s] = id
        }
        k = e + 1
    }
    // Pair every kept run with all opposite-direction kept runs it meets.
    val partners = Array(nextRunId) { HashSet<Int>() }
    for (idx in sx.indices) {
        val r = sampleRun[idx]
        if (r < 0) continue
        val cx = kotlin.math.floor(sx[idx] / cell).toLong(); val cy = kotlin.math.floor(sy[idx] / cell).toLong()
        for (ox in -1L..1L) for (oy in -1L..1L) {
            for (o in grid[key(cx + ox, cy + oy)] ?: continue) {
                val ro = sampleRun[o]
                if (ro < 0 || ro == r) continue
                if (kotlin.math.abs(sd[o] - sd[idx]) < BOTH_APART_M) continue
                if (hx[idx] * hx[o] + hy[idx] * hy[o] > -0.82) continue
                if (kotlin.math.hypot(sx[o] - sx[idx], sy[o] - sy[idx]) <= BOTH_NEAR_M) {
                    partners[r] += ro
                    partners[ro] += r
                }
            }
        }
    }
    val segRun = IntArray(n - 1) { -1 }
    for (idx in sx.indices) {
        val r = sampleRun[idx]
        if (r >= 0 && partners[r].isNotEmpty()) segRun[seg[idx]] = r
    }
    val keptIds = segRun.filter { it >= 0 }.toSet()
    // Drop any run whose opposite partner lost all its segments (e.g. a borderline-short edge case).
    for (i in segRun.indices) {
        val r = segRun[i]
        if (r >= 0 && partners[r].none { it in keptIds }) segRun[i] = -1
    }
    val finalIds = segRun.filter { it >= 0 }.toSet()
    val both = BooleanArray(n - 1) { segRun[it] >= 0 }
    val stretches = ArrayList<ArrowStretch>()
    var i = 0
    while (i < n - 1) {
        val r = segRun[i]
        var j = i + 1
        while (j < n - 1 && segRun[j] == r) j++
        val p = if (r >= 0) partners[r].filterTo(HashSet()) { it in finalIds } else emptySet()
        stretches += ArrowStretch(i, j, r, alongAt[i], alongAt[j], p)
        i = j
    }
    return BothWaysLayout(both, stretches)
}

/**
 * For each segment of the line through [lat]/[lon] (segment i runs from point i to i + 1): whether the line also runs
 * along it the other way elsewhere, as out to a turning place and back.
 */
internal fun bothWaysSegments(lat: DoubleArray, lon: DoubleArray): BooleanArray = analyzeBothWays(lat, lon).both

private const val BOTH_STEP_M = 4.0
/** Two parts of the line this close count as the same road (the line is drawn along the road's middle both ways). */
private const val BOTH_NEAR_M = 8.0
/** Not the same stretch of the line: points this far apart along it. */
private const val BOTH_APART_M = 40.0
/** Split a two-way run if the opposite pass it matches jumps further than this along the route (partial overlaps). */
private const val RUN_SPLIT_JUMP_M = 200.0
internal const val MIN_BOTH_M = 25.0

/** Pre-computes the route's direction-arrow stretches and geometries once per route change. */
internal fun analyzeRouteArrows(pts: List<GeoPoint>): RouteArrowAnalysis {
    if (pts.size < 2) return RouteArrowAnalysis.EMPTY
    val layout = analyzeBothWays(DoubleArray(pts.size) { pts[it].latitude }, DoubleArray(pts.size) { pts[it].longitude })
    val geometries = layout.stretches.map { s ->
        LineString.fromLngLats(pts.subList(s.startIndex, s.endIndex + 1).map { Point.fromLngLat(it.longitude, it.latitude) })
    }
    return RouteArrowAnalysis(layout, geometries)
}

/** The route line in runs for its direction arrows, with active/first pass marked primary at [riderAlong]. */
internal fun routeArrowFeatures(pts: List<GeoPoint>, riderAlong: Double = 0.0): FeatureCollection {
    val analysis = analyzeRouteArrows(pts)
    return analysis.toFeatureCollection(analysis.primaryRunIds(riderAlong))
}

/** The unpaved stretches of [route], one line per run of the same kind (and two-way state so gravel widens cleanly too). */
internal fun surfaceRuns(route: MapRoute?, both: BooleanArray? = null): FeatureCollection {
    val kinds = route?.surfaces ?: return FeatureCollection.fromFeatures(emptyList())
    val pts = route.points
    val out = ArrayList<Feature>()
    var i = 0
    while (i < pts.size - 1) {
        val kind = kinds.getOrElse(i + 1) { SURFACE_PAVED }
        val twoWay = both != null && i < both.size && both[i]
        var j = i + 1
        while (j < pts.size - 1 && kinds.getOrElse(j + 1) { SURFACE_PAVED } == kind && (both != null && j < both.size && both[j]) == twoWay) j++
        if (kind != SURFACE_PAVED) out += Feature.fromGeometry(LineString.fromLngLats(pts.subList(i, j + 1).map { Point.fromLngLat(it.longitude, it.latitude) }))
            .also {
                it.addNumberProperty("kind", kind)
                it.addBooleanProperty("both", twoWay)
            }
        i = j
    }
    return FeatureCollection.fromFeatures(out)
}

internal fun lineFeatures(lines: List<List<GeoPoint>>): FeatureCollection =
    FeatureCollection.fromFeatures(lines.filter { it.size >= 2 }.map { pts ->
        Feature.fromGeometry(LineString.fromLngLats(pts.map { Point.fromLngLat(it.longitude, it.latitude) }))
    })

/** Number, class and name of the road among [features] (the first with a number, else the first). */
internal fun mapRoad(features: List<Feature>): com.curveon.data.road.MapRoad? {
    val f = features.firstOrNull { !it.getStringProperty("ref").isNullOrBlank() } ?: features.firstOrNull() ?: return null
    val name = features.firstNotNullOfOrNull { it.getStringProperty("name")?.takeIf { n -> n.isNotBlank() } }
    return com.curveon.data.road.MapRoad(f.getStringProperty("ref")?.takeIf { it.isNotBlank() }, f.getStringProperty("kind_detail"), name,
        f.getStringProperty("name")?.takeIf { it.isNotBlank() })
}

/**
 * "Fv63 Storgata" style label from Protomaps road features: route number first, as that is what
 * is on the signs, then the street name. Norwegian OSM tags county/national roads with bare
 * numbers, so add the prefix the signs use (E-roads already carry theirs).
 */
internal fun roadLabel(features: List<Feature>): String? {
    val withRef = features.firstOrNull { f -> !f.getStringProperty("ref").isNullOrBlank() }
    val ref = withRef?.let { f ->
        val raw = f.getStringProperty("ref").split(';').first().trim()
        if (raw.all { it.isDigit() }) {
            val detail = f.getStringProperty("kind_detail") ?: ""
            (if (detail == "trunk" || detail == "primary" || detail == "motorway") "Rv" else "Fv") + raw
        } else raw.replace("E ", "E")
    }
    val name = features.firstNotNullOfOrNull { f -> f.getStringProperty("name")?.takeIf { it.isNotBlank() } }
    return listOfNotNull(ref, name?.takeIf { it != ref }).joinToString(" ").ifEmpty { null }
}

/**
 * How close to follow the rider. Like the usual car navigators (Google Maps, Mapbox's navigation
 * camera): in close when slow and twisty, out on fast roads so what's ahead stays in view, and in
 * again approaching a turn so the junction is big enough to read. Smooth in speed, so riding
 * around a threshold doesn't pump the zoom.
 */
internal fun followZoom(speedKmh: Float, toTurnMeters: Int?, threeD: Boolean): Double {
    val bySpeed = when {
        speedKmh < 8f -> 16.5 // standing still: a bit of overview
        else -> 17.2 - ((speedKmh - 20f) / 70f).coerceIn(0f, 1f) * 1.6 // 17.2 at 20 km/h → 15.6 at 90
    }
    val nearTurn = toTurnMeters != null && toTurnMeters in 1..300 && speedKmh >= 8f
    val zoom = if (nearTurn) maxOf(bySpeed, 16.8) else bySpeed
    // Tilted, the road ahead runs off into the distance: a touch closer keeps the rider's
    // surroundings at about the same scale as the flat view. All of it one step (one press on -)
    // further out than it used to be: the rider asked to see more around the bike.
    return zoom - 1.0 + if (threeD) 0.3 else 0.0
}

/** Moves [from] towards [to], [tau] seconds being roughly how long it takes to get two thirds there. */
internal fun ease(from: Double, to: Double, dt: Double, tau: Double) = from + (to - from) * (1 - kotlin.math.exp(-dt / tau))

internal fun haversine(a: GeoPoint, b: GeoPoint): Double =
    com.curveon.routing.Geo.distance(a.latitude, a.longitude, b.latitude, b.longitude)

/** Waits while the screen is out of sight, so a looping effect doesn't run in the background. */
internal suspend fun Lifecycle.untilStarted() {
    currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) }
}

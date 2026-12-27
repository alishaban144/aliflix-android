package com.aliflix.tvlink.livetv

import android.content.Context
import org.json.JSONObject
import java.io.InputStream
import java.util.Locale
import kotlin.math.*

/**
 * Precomputed unit-sphere vertex ring for zero-trig orthographic globe rendering.
 * Each vertex i stores (ux, uy, uz) at indices (i*3, i*3+1, i*3+2) in right-handed space:
 *   ux = cos(lat) * sin(lon)   (east)
 *   uy = sin(lat)              (north)
 *   uz = cos(lat) * cos(lon)   (toward viewer at lon=0, lat=0)
 */
class GlobeRing(
    val countryCode: String,
    val unitCoords: FloatArray,
    val latLon: FloatArray,
) {
    val vertexCount: Int get() = unitCoords.size / 3
}

class GlobeAtlas(
    val centroids: Map<String, Pair<Double, Double>>,
    val rings: List<GlobeRing>,
    val ringsByCountry: Map<String, List<GlobeRing>>,
) {
    fun centroidFor(code: String): Pair<Double, Double>? {
        val upper = code.uppercase(Locale.ROOT)
        return centroids[upper]
            ?: if (upper == "UK") centroids["GB"] else if (upper == "GB") centroids["UK"] else null
    }

    companion object {
        private const val ASSET_NAME = "world_globe_v1.json"

        @Volatile private var cached: GlobeAtlas? = null

        fun load(context: Context): GlobeAtlas {
            cached?.let { return it }
            return synchronized(this) {
                cached ?: runCatching {
                    context.assets.open(ASSET_NAME).use(::parse)
                }.getOrElse {
                    GlobeAtlas(emptyMap(), emptyList(), emptyMap())
                }.also { cached = it }
            }
        }

        fun parse(stream: InputStream): GlobeAtlas =
            parse(stream.bufferedReader(Charsets.UTF_8).use { it.readText() })

        fun parse(rawJson: String): GlobeAtlas {
            val root = JSONObject(rawJson)
            val centroids = HashMap<String, Pair<Double, Double>>()
            root.optJSONObject("c")?.let { cObj ->
                val keys = cObj.keys()
                while (keys.hasNext()) {
                    val code = keys.next().uppercase(Locale.ROOT)
                    val arr = cObj.optJSONArray(code) ?: continue
                    if (arr.length() >= 2) {
                        centroids[code] = arr.optDouble(0, 0.0) to arr.optDouble(1, 0.0)
                    }
                }
            }
            val rings = ArrayList<GlobeRing>(512)
            val byCountry = HashMap<String, MutableList<GlobeRing>>(200)
            root.optJSONObject("p")?.let { pObj ->
                val keys = pObj.keys()
                while (keys.hasNext()) {
                    val code = keys.next().uppercase(Locale.ROOT)
                    val polyArr = pObj.optJSONArray(code) ?: continue
                    for (i in 0 until polyArr.length()) {
                        val flat = polyArr.optJSONArray(i) ?: continue
                        val count = flat.length() / 2
                        if (count < 3) continue
                        val unit = FloatArray(count * 3)
                        val ll = FloatArray(count * 2)
                        for (v in 0 until count) {
                            val lon = flat.optDouble(v * 2, 0.0)
                            val lat = flat.optDouble(v * 2 + 1, 0.0)
                            val latRad = Math.toRadians(lat)
                            val lonRad = Math.toRadians(lon)
                            val cosLat = cos(latRad)
                            unit[v * 3] = (cosLat * sin(lonRad)).toFloat()
                            unit[v * 3 + 1] = sin(latRad).toFloat()
                            unit[v * 3 + 2] = (cosLat * cos(lonRad)).toFloat()
                            ll[v * 2] = lat.toFloat()
                            ll[v * 2 + 1] = lon.toFloat()
                        }
                        val ring = GlobeRing(code, unit, ll)
                        rings.add(ring)
                        byCountry.getOrPut(code) { ArrayList(4) }.add(ring)
                    }
                }
            }
            return GlobeAtlas(centroids, rings, byCountry)
        }
    }
}

/**
 * Pure orthographic 3D projection, horizon clipping, inverse hit-testing,
 * shortest-arc rotation, and spherical cardinal neighbor math.
 */
object GlobeMath {
    data class RotationMatrix(
        val cosYaw: Float,
        val sinYaw: Float,
        val cosPitch: Float,
        val sinPitch: Float,
    )

    fun rotation(yawDeg: Float, pitchDeg: Float): RotationMatrix {
        val yawRad = Math.toRadians(yawDeg.toDouble())
        val pitchRad = Math.toRadians(pitchDeg.toDouble())
        return RotationMatrix(
            cosYaw = cos(yawRad).toFloat(),
            sinYaw = sin(yawRad).toFloat(),
            cosPitch = cos(pitchRad).toFloat(),
            sinPitch = sin(pitchRad).toFloat(),
        )
    }

    /**
     * Rotates unit-sphere point (ux, uy, uz) so that (lat = pitchDeg, lon = yawDeg) faces straight
     * at the camera (+Z). Output is written into [out] as (x, y, z) in unit-sphere coords.
     * Screen coords are: screenX = cx + out[0] * radius, screenY = cy - out[1] * radius.
     */
    fun rotateUnit(ux: Float, uy: Float, uz: Float, rot: RotationMatrix, out: FloatArray) {
        // Yaw by -yawDeg around Y axis
        val x1 = ux * rot.cosYaw - uz * rot.sinYaw
        val z1 = ux * rot.sinYaw + uz * rot.cosYaw
        // Pitch by -pitchDeg around X axis
        val y2 = uy * rot.cosPitch - z1 * rot.sinPitch
        val z2 = uy * rot.sinPitch + z1 * rot.cosPitch
        out[0] = x1
        out[1] = y2
        out[2] = z2
    }

    fun latLonToUnit(latDeg: Double, lonDeg: Double, out: FloatArray) {
        val latRad = Math.toRadians(latDeg)
        val lonRad = Math.toRadians(lonDeg)
        val cosLat = cos(latRad)
        out[0] = (cosLat * sin(lonRad)).toFloat()
        out[1] = sin(latRad).toFloat()
        out[2] = (cosLat * cos(lonRad)).toFloat()
    }

    /** Normalizes longitude to [-180, 180]. */
    fun normalizeLon(deg: Float): Float {
        var x = deg % 360f
        if (x > 180f) x -= 360f
        if (x < -180f) x += 360f
        return x
    }

    /** Returns shortest signed delta in [-180, 180] from [fromDeg] to [toDeg]. */
    fun shortestYawDelta(fromDeg: Float, toDeg: Float): Float =
        normalizeLon(toDeg - fromDeg)

    fun clampPitch(latDeg: Float): Float = latDeg.coerceIn(-72f, 72f)

    /**
     * Inverse orthographic projection: converts canvas offset (dx, dy) relative to globe center
     * into (latDeg, lonDeg), or null if the touch landed outside the sphere disc.
     */
    fun unproject(dx: Float, dy: Float, radius: Float, yawDeg: Float, pitchDeg: Float): Pair<Double, Double>? {
        if (radius <= 0f) return null
        val x = (dx / radius).toDouble()
        val y = (-dy / radius).toDouble()
        val r2 = x * x + y * y
        if (r2 > 1.0) return null
        val z = sqrt((1.0 - r2).coerceAtLeast(0.0))

        val pitchRad = Math.toRadians(pitchDeg.toDouble())
        val yawRad = Math.toRadians(yawDeg.toDouble())
        val cosP = cos(pitchRad)
        val sinP = sin(pitchRad)
        val cosY = cos(yawRad)
        val sinY = sin(yawRad)

        // Inverse pitch (+pitchDeg around X)
        val y1 = y * cosP + z * sinP
        val z1 = -y * sinP + z * cosP
        // Inverse yaw (+yawDeg around Y)
        val x2 = x * cosY + z1 * sinY
        val z2 = -x * sinY + z1 * cosY

        val lat = Math.toDegrees(asin(y1.coerceIn(-1.0, 1.0)))
        val lon = Math.toDegrees(atan2(x2, z2))
        return lat to lon
    }

    /** Finds the country matching a touch/click point on the globe (polygon hit first, centroid fallback). */
    fun hitTestCountry(
        lat: Double,
        lon: Double,
        atlas: GlobeAtlas,
        countries: List<LiveTvCountry>,
        maxAngularDeg: Double = 14.0,
    ): LiveTvCountry? {
        if (countries.isEmpty()) return null
        val byCode = countries.associateBy { it.normalizedCode }

        // 1. Exact polygon ray-cast check
        for (ring in atlas.rings) {
            val country = byCode[ring.countryCode]
                ?: (if (ring.countryCode == "GB") byCode["UK"] else null)
                ?: continue
            if (pointInRing(lat, lon, ring.latLon)) {
                return country
            }
        }

        // 2. Fallback to nearest country centroid within angular tolerance (great for small islands / Europe!)
        var best: LiveTvCountry? = null
        var bestDist = maxAngularDeg
        for (country in countries) {
            val d = angularDistanceDeg(lat, lon, country.lat, country.lon)
            if (d < bestDist) {
                bestDist = d
                best = country
            }
        }
        return best
    }

    private fun pointInRing(lat: Double, lon: Double, latLon: FloatArray): Boolean {
        val count = latLon.size / 2
        if (count < 3) return false
        var inside = false
        var j = count - 1
        for (i in 0 until count) {
            val yi = latLon[i * 2].toDouble()
            val xi = latLon[i * 2 + 1].toDouble()
            val yj = latLon[j * 2].toDouble()
            val xj = latLon[j * 2 + 1].toDouble()
            if (abs(xi - xj) <= 180.0) {
                val intersect = ((yi > lat) != (yj > lat)) &&
                    (lon < (xj - xi) * (lat - yi) / ((yj - yi).takeIf { abs(it) > 1e-9 } ?: 1e-9) + xi)
                if (intersect) inside = !inside
            }
            j = i
        }
        return inside
    }

    /** Great-circle angular distance in degrees. */
    fun angularDistanceDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dp = Math.toRadians(lat2 - lat1)
        val dl = Math.toRadians(lon2 - lon1)
        val a = sin(dp / 2).pow(2) + cos(p1) * cos(p2) * sin(dl / 2).pow(2)
        return Math.toDegrees(2.0 * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0))))
    }

    /**
     * Finds the nearest neighboring country in screen-space compass direction (dirX, dirY)
     * when the globe is centered on [from]. Used for intuitive Android TV D-pad navigation.
     * dirX: +1 Right (East), -1 Left (West); dirY: +1 Down (South), -1 Up (North).
     */
    fun findCardinalNeighbor(
        from: LiveTvCountry,
        candidates: List<LiveTvCountry>,
        dirX: Float,
        dirY: Float,
    ): LiveTvCountry? {
        if (candidates.size <= 1) return null
        val rot = rotation(from.lon.toFloat(), from.lat.toFloat())
        val pt = FloatArray(3)
        var best: LiveTvCountry? = null
        var bestScore = Double.MAX_VALUE
        for (c in candidates) {
            if (c.normalizedCode == from.normalizedCode) continue
            latLonToUnit(c.lat, c.lon, pt)
            rotateUnit(pt[0], pt[1], pt[2], rot, pt)
            // Screen-space delta: +dx is right, +dy is down
            val dx = pt[0].toDouble()
            val dy = -pt[1].toDouble()
            val dot = dx * dirX + dy * dirY
            if (dot <= 0.04) continue
            val angular = angularDistanceDeg(from.lat, from.lon, c.lat, c.lon)
            if (angular < 0.4) continue
            // Favor aligned compass angle + close great-circle distance (ignore far back hemisphere unless nothing else)
            val cosAngle = dot / sqrt(dx * dx + dy * dy).coerceAtLeast(1e-6)
            if (cosAngle < 0.42) continue
            val hemispherePenalty = if (pt[2] < 0f) 45.0 else 0.0
            val score = angular / (cosAngle * cosAngle) + hemispherePenalty
            if (score < bestScore) {
                bestScore = score
                best = c
            }
        }
        return best
    }
}

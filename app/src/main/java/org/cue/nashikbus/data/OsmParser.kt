package org.cue.nashikbus.data

import org.cue.nashikbus.logic.GeoMath
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** A bus-route relation: gives operator metadata and route numbers to the stops it contains. */
data class RouteRelation(val ref: String, val agency: Agency, val operatorName: String, val memberIds: List<String>)

/**
 * Turns raw OpenStreetMap elements into accepted bus stops.
 *
 * A pin is accepted when it is a real, active bus stop in the city — even
 * when OSM has no name for it. Nameless stops get a clean fallback name from
 * their street/suburb tags or from their coordinates, so valid stops are
 * never dropped.
 */
object OsmParser {
    // Nashik city bounding box (Nashik, Nashik Road, Deolali, Ambad, Satpur, Gangapur, Adgaon, Bhagir).
    const val SOUTH = 19.84
    const val NORTH = 20.12
    const val WEST = 73.66
    const val EAST = 73.96

    private val citilincWords = listOf(
        "citilinc", "citylinc", "city linc", "city link", "citilink", "citylink", "nmpml",
        "nashik mahanagar"
    )
    private val msrtcWords = listOf(
        "msrtc", "m.s.r.t.c", "maharashtra state road transport", "maharashtra state transport",
        "mahamandal"
    )
    private val nmcWords = listOf(
        "nashik municipal", "nashik mahanagar palika"
    )
    private val tokenSt = Regex("(^|[^a-z])st([^a-z]|$)")
    private val tokenNmc = Regex("(^|[^a-z])nmc([^a-z]|$)")

    private val genericNames = setOf(
        "bus stop", "busstop", "bus", "stop", "bus stand", "unnamed", "no name", "noname", "unknown", "name"
    )

    fun rank(agency: Agency): Int = when (agency) {
        Agency.CITILINC -> 5
        Agency.MSRTC -> 4
        Agency.NMC -> 3
        Agency.OTHER -> 2
        Agency.UNKNOWN -> 0
    }

    /** Agency from operator / network / brand tags only (names are too unreliable). */
    fun classify(tags: JSONObject): Pair<Agency, String> {
        val keys = listOf("operator", "operator:en", "operator:mr", "network", "network:en", "network:mr", "brand", "brand:mr")
        val texts = keys.map { tags.optString(it).trim() }.filter { it.isNotBlank() }
        if (texts.isEmpty()) return Agency.UNKNOWN to ""
        val hay = texts.joinToString(" | ").lowercase(Locale.ROOT)
        val first = texts.first()
        return when {
            citilincWords.any { hay.contains(it) } -> Agency.CITILINC to first
            msrtcWords.any { hay.contains(it) } || tokenSt.containsMatchIn(hay) -> Agency.MSRTC to first
            nmcWords.any { hay.contains(it) } || tokenNmc.containsMatchIn(hay) -> Agency.NMC to first
            else -> Agency.OTHER to first
        }
    }

    private fun isInactive(tags: JSONObject): Boolean {
        val keys = tags.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k.startsWith("disused") || k.startsWith("abandoned") || k.startsWith("was:") || k.startsWith("removed:")) return true
        }
        if (tags.optString("bus") == "no") return true
        if (tags.optString("access") in setOf("private", "no")) return true
        if (tags.optString("railway").isNotBlank() && tags.optString("highway") != "bus_stop") return true
        return false
    }

    private fun normalize(name: String) = name.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")

    private fun isGenuineName(name: String): Boolean {
        val n = normalize(name)
        if (n.length < 3) return false
        if (n in genericNames) return false
        if (n.all { it.isDigit() || it == ' ' || it == '-' }) return false
        return true
    }

    private fun coordinates(e: JSONObject): Pair<Double, Double>? {
        val center = e.optJSONObject("center")
        val lat = e.optDouble("lat", center?.optDouble("lat", Double.NaN) ?: Double.NaN)
        val lon = e.optDouble("lon", center?.optDouble("lon", Double.NaN) ?: Double.NaN)
        if (!lat.isFinite() || !lon.isFinite()) return null
        if (lat !in SOUTH..NORTH || lon !in WEST..EAST) return null
        return lat to lon
    }

    /**
     * A clean fallback name for a stop OSM has no name for:
     * "Nashik Bus Stop (<road or suburb>, 19.997, 73.789)".
     */
    private fun fallbackName(tags: JSONObject, lat: Double, lon: Double): String {
        val place = listOf("addr:street", "addr:place", "suburb", "neighbourhood", "village", "hamlet")
            .map { tags.optString(it).trim() }
            .firstOrNull { it.isNotBlank() } ?: ""
        val coords = String.format(Locale.US, "%.3f, %.3f", lat, lon)
        return if (place.isNotBlank()) "Nashik Bus Stop ($place, $coords)"
        else "Nashik Bus Stop ($coords)"
    }

    /** Active, in-city bus stops — named or unnamed (nameless get a fallback). No de-dup yet (see [dedupe]). */
    fun parseStops(elements: JSONArray): List<BusStop> {
        val out = ArrayList<BusStop>()
        for (i in 0 until elements.length()) {
            val e = elements.optJSONObject(i) ?: continue
            val tags = e.optJSONObject("tags") ?: continue
            val (lat, lon) = coordinates(e) ?: continue
            if (isInactive(tags)) continue
            val isStation = tags.optString("amenity") == "bus_station"
            val isStop = tags.optString("highway") == "bus_stop" ||
                (tags.optString("public_transport") == "platform" && tags.optString("bus") == "yes")
            if (!isStop && !isStation) continue

            val name = listOf("name", "name:en", "name:mr", "name:hi")
                .map { tags.optString(it).trim() }.firstOrNull { it.isNotBlank() }.orElseEmpty()
            // Never drop a valid stop for lack of a name: generate a clean fallback.
            val finalName = if (isGenuineName(name)) name else fallbackName(tags, lat, lon)

            val (agency, op) = classify(tags)
            out += BusStop(
                id = "${e.optString("type", "node")}/${e.optLong("id")}",
                name = finalName,
                nameMr = tags.optString("name:mr").trim(),
                nameHi = tags.optString("name:hi").trim(),
                lat = lat, lon = lon,
                agency = agency, operatorName = op, isStation = isStation,
                routes = emptyList(),
                verified = agency != Agency.UNKNOWN
            )
        }
        return out
    }

    fun parseRelations(elements: JSONArray): List<RouteRelation> {
        val out = ArrayList<RouteRelation>()
        for (i in 0 until elements.length()) {
            val rel = elements.optJSONObject(i) ?: continue
            if (rel.optString("type") != "relation") continue
            val tags = rel.optJSONObject("tags") ?: continue
            var (agency, op) = classify(tags)
            if (agency == Agency.UNKNOWN) {
                val hay = listOf("name", "name:mr", "name:en").joinToString(" ") { tags.optString(it) }.lowercase(Locale.ROOT)
                if (citilincWords.any { hay.contains(it) }) agency = Agency.CITILINC
            }
            val ref = tags.optString("ref").trim()
            val members = rel.optJSONArray("members") ?: continue
            val ids = ArrayList<String>()
            for (m in 0 until members.length()) {
                val member = members.optJSONObject(m) ?: continue
                val type = member.optString("type")
                if (type != "node" && type != "way") continue
                ids += "$type/${member.optLong("ref")}"
            }
            out += RouteRelation(ref, agency, op, ids)
        }
        return out
    }

    /** Adds agency, route numbers and the verified flag from bus-route relations. */
    fun applyRelations(stops: List<BusStop>, relations: Collection<RouteRelation>): List<BusStop> {
        val routes = HashMap<String, MutableSet<String>>()
        val agencies = HashMap<String, Agency>()
        val operators = HashMap<String, String>()
        for (r in relations) for (id in r.memberIds) {
            if (r.ref.isNotBlank()) routes.getOrPut(id) { sortedSetOf() }.add(r.ref)
            else routes.getOrPut(id) { sortedSetOf() }
            if (rank(r.agency) > rank(agencies[id] ?: Agency.UNKNOWN)) {
                agencies[id] = r.agency
                if (r.operatorName.isNotBlank()) operators[id] = r.operatorName
            }
        }
        return stops.map { s ->
            val inRelation = routes.containsKey(s.id)
            val relAgency = agencies[s.id] ?: Agency.UNKNOWN
            val useRel = rank(relAgency) > rank(s.agency)
            s.copy(
                agency = if (useRel) relAgency else s.agency,
                operatorName = if (s.operatorName.isBlank()) operators[s.id].orElseEmpty() else s.operatorName,
                routes = routes[s.id]?.filter { it.isNotBlank() }?.take(10) ?: emptyList(),
                verified = s.verified || inRelation
            )
        }
    }

    /** Drops duplicate pins: same name within 40 m. The pin with most metadata is kept. */
    fun dedupe(stops: List<BusStop>): List<BusStop> {
        val sorted = stops.sortedWith(
            compareByDescending<BusStop> { it.verified }
                .thenByDescending { rank(it.agency) }
                .thenByDescending { it.routes.size }
                .thenBy { it.id }
        )
        val kept = ArrayList<BusStop>()
        val byName = HashMap<String, MutableList<BusStop>>()
        for (s in sorted) {
            val key = normalize(s.name)
            val same = byName.getOrPut(key) { ArrayList() }
            if (same.any { GeoMath.distance(it.lat, it.lon, s.lat, s.lon) <= 40.0 }) continue
            same.add(s)
            kept.add(s)
        }
        return kept
    }

}

private fun String?.orElseEmpty(): String = this?.trim() ?: ""
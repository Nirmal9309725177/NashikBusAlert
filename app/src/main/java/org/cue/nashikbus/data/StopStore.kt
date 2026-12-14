package org.cue.nashikbus.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Offline store of the bus stops.
 *
 * Stops come from two places, merged into this one store:
 *  - a bundled baseline dataset (assets/nashik_bus_stops.json), loaded
 *    automatically on first launch when local storage is empty, and
 *  - online downloads from OpenStreetMap (see [StopSync]).
 *
 * Saves go through explicit JSONObject/JSONArray serialization and are
 * verified with a read-back check immediately after writing; a failed save
 * never leaves the store empty.
 */
object StopStore {
    private const val FILE = "nashik_stops_v3.json"
    private const val BUNDLE = "nashik_bus_stops.json"

    @Volatile private var cached: StopSnapshot? = null
    private val updatesFlow = MutableStateFlow(0L)

    /** Emits a new value whenever the saved list changes. */
    val updates: StateFlow<Long> get() = updatesFlow

    fun load(context: Context): StopSnapshot {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val file = File(context.applicationContext.filesDir, FILE)
            val snapshot = if (file.exists()) {
                runCatching { parse(file.readText(Charsets.UTF_8)) }.getOrNull() ?: StopSnapshot.EMPTY
            } else StopSnapshot.EMPTY
            cached = snapshot
            return snapshot
        }
    }

    /**
     * Loads the bundled offline baseline into the store when local storage
     * is empty (first launch). Existing saved stops are never overwritten.
     */
    fun ensureBundled(context: Context) {
        if (!load(context).stops.isEmpty()) return
        val bundled = runCatching {
            val json = context.applicationContext.assets.open(BUNDLE)
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            parse(json)
        }.getOrNull() ?: return
        if (bundled.stops.isEmpty()) return
        save(context, bundled)
    }

    fun save(context: Context, snapshot: StopSnapshot) {
        synchronized(this) {
            val dir = context.applicationContext.filesDir
            val tmp = File(dir, "$FILE.tmp")
            tmp.writeText(serialize(snapshot), Charsets.UTF_8)
            val target = File(dir, FILE)
            if (!tmp.renameTo(target)) {
                target.delete()
                tmp.renameTo(target)
            }
            // Read-back check: the file must parse back to the same stop count.
            val readBack = runCatching { parse(target.readText(Charsets.UTF_8)) }.getOrNull()
            if (readBack == null || readBack.stops.size != snapshot.stops.size) {
                // Keep the previous good data rather than persisting an empty list.
                cached = load(context)
                return
            }
            cached = readBack
        }
        updatesFlow.value = System.currentTimeMillis()
    }

    private fun serialize(s: StopSnapshot): String = JSONObject().apply {
        put("updatedAt", s.updatedAt)
        put("complete", s.complete)
        put("stops", JSONArray().apply {
            s.stops.forEach { b ->
                put(JSONObject().apply {
                    put("id", b.id); put("n", b.name); put("mr", b.nameMr); put("hi", b.nameHi)
                    put("lat", b.lat); put("lon", b.lon); put("ag", b.agency.name)
                    put("op", b.operatorName); put("st", b.isStation); put("vf", b.verified)
                    put("rt", JSONArray(b.routes))
                })
            }
        })
    }.toString()

    private fun parse(json: String): StopSnapshot {
        val root = JSONObject(json)
        val array = root.optJSONArray("stops") ?: JSONArray()
        val stops = ArrayList<BusStop>(array.length())
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val lat = o.optDouble("lat", Double.NaN)
            val lon = o.optDouble("lon", Double.NaN)
            val id = o.optString("id")
            if (id.isBlank() || !lat.isFinite() || !lon.isFinite()) continue
            val routesArray = o.optJSONArray("rt")
            val routes = ArrayList<String>()
            if (routesArray != null) for (r in 0 until routesArray.length()) routes.add(routesArray.optString(r))
            val agency = runCatching { Agency.valueOf(o.optString("ag")) }.getOrDefault(Agency.UNKNOWN)
            stops.add(
                BusStop(
                    id, o.optString("n"), o.optString("mr"), o.optString("hi"), lat, lon, agency,
                    o.optString("op"), o.optBoolean("st"), routes, o.optBoolean("vf")
                )
            )
        }
        return StopSnapshot(stops, root.optLong("updatedAt"), root.optBoolean("complete"))
    }
}

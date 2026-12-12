package org.cue.nashikbus.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Offline backup of the bus stops that were downloaded from the internet.
 * Nothing is bundled with the app: the file only exists after a successful download.
 */
object StopStore {
    private const val FILE = "nashik_stops_v2.json"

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
            cached = snapshot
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


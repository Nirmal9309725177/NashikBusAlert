package org.cue.nashikbus.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Dedicated persistent store for stops added or edited by the user.
 * Separate from the bundled/online StopStore: refreshing OSM data or tapping
 * "Update bus stop list" never writes here, so manual entries survive sync.
 * Every save uses explicit JSONObject/JSONArray serialization and is verified
 * by read-back before the cache is updated; a failed save keeps old data.
 */
object ManualStopStore {
    private const val FILE = "manual_bus_stops.json"
    private val mutex = Mutex()
    @Volatile private var cached: ManualSnapshot? = null

    data class ManualEntry(
        val id: String,
        val name: String,
        val nameMr: String,
        val lat: Double,
        val lon: Double,
        val routes: List<String>,
        val accuracyMeters: Float? = null,
        val updatedAt: Long = System.currentTimeMillis(),
    ) {
        fun toBusStop(): BusStop = BusStop(
            id = id,
            name = name,
            nameMr = nameMr.ifBlank { name },
            lat = lat,
            lon = lon,
            agency = Agency.OTHER,
            operatorName = "Manual",
            isStation = false,
            routes = routes,
            verified = false,
        )
    }

    data class ManualSnapshot(
        val entries: List<ManualEntry>,
        val updatedAt: Long,
    ) {
        fun asBusStops(): List<BusStop> = entries.map { it.toBusStop() }
    }

    private val updatesFlow = MutableStateFlow(0L)
    val updates: StateFlow<Long> get() = updatesFlow

    fun load(context: Context): ManualSnapshot {
        cached?.let { return it }
        return synchronized(this) {
            cached?.let { return@synchronized it }
            val snapshot = loadFromDisk(File(context.applicationContext.filesDir, FILE))
            cached = snapshot
            snapshot
        }
    }

    fun busStops(context: Context): List<BusStop> = load(context).asBusStops()

    suspend fun save(context: Context, entries: List<ManualEntry>): Boolean = mutex.withLock {
        val dir = context.applicationContext.filesDir
        val tmp = File(dir, "$FILE.tmp")
        val target = File(dir, FILE)
        val snapshot = ManualSnapshot(entries, System.currentTimeMillis())
        try {
            tmp.writeText(serialize(snapshot), StandardCharsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.delete()
                tmp.renameTo(target)
            }
            val readBack = runCatching { parse(target.readText(StandardCharsets.UTF_8)) }.getOrNull()
            if (readBack == null || readBack.entries.size != entries.size) {
                cached = loadFromDisk(target)
                false
            } else {
                cached = readBack
                updatesFlow.value = readBack.updatedAt
                true
            }
        } catch (t: Throwable) {
            cached = loadFromDisk(target)
            false
        }
    }

    suspend fun upsert(context: Context, entry: ManualEntry): Boolean {
        val current = load(context).entries.toMutableList()
        val index = current.indexOfFirst { it.id == entry.id }
        if (index >= 0) current[index] = entry else current.add(entry)
        return save(context, current)
    }

    suspend fun delete(context: Context, id: String): Boolean =
        save(context, load(context).entries.filterNot { it.id == id })

    fun newId(): String = "manual-" + System.currentTimeMillis() + "-" +
        java.util.UUID.randomUUID().toString().take(8)

    fun parseRoutes(raw: String): List<String> {
        val seen = LinkedHashSet<String>()
        raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { seen.add(it) }
        return seen.toList()
    }

    private fun loadFromDisk(file: File): ManualSnapshot =
        if (file.exists()) runCatching { parse(file.readText(StandardCharsets.UTF_8)) }.getOrNull()
            ?: ManualSnapshot(emptyList(), 0L) else ManualSnapshot(emptyList(), 0L)

    private fun serialize(s: ManualSnapshot): String = JSONObject().apply {
        put("updatedAt", s.updatedAt)
        put("entries", JSONArray().apply {
            s.entries.forEach { e ->
                put(JSONObject().apply {
                    put("id", e.id)
                    put("n", e.name)
                    put("mr", e.nameMr)
                    put("lat", e.lat)
                    put("lon", e.lon)
                    put("acc", e.accuracyMeters?.toDouble() ?: JSONObject.NULL)
                    put("updatedAt", e.updatedAt)
                    put("rt", JSONArray(e.routes))
                })
            }
        })
    }.toString()

    private fun parse(json: String): ManualSnapshot {
        val root = JSONObject(json)
        val arr = root.optJSONArray("entries") ?: JSONArray()
        val entries = ArrayList<ManualEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")?.takeIf { it.isNotBlank() } ?: continue
            val name = o.optString("n")?.trim().orEmpty()
            if (name.isEmpty()) continue
            val lat = o.optDouble("lat", Double.NaN)
            val lon = o.optDouble("lon", Double.NaN)
            if (!lat.isFinite() || !lon.isFinite()) continue
            val routesArr = o.optJSONArray("rt")
            val routes = ArrayList<String>()
            if (routesArr != null) for (r in 0 until routesArr.length()) {
                routesArr.optString(r)?.takeIf { it.isNotBlank() }?.let { routes.add(it) }
            }
            val accVal = o.opt("acc")
            val acc = if (accVal == null || accVal === JSONObject.NULL) null else o.optDouble("acc", Double.NaN).takeIf { it.isFinite() }?.toFloat()
            entries.add(ManualEntry(id, name, o.optString("mr").orEmpty(), lat, lon, routes, acc, o.optLong("updatedAt", 0L)))
        }
        return ManualSnapshot(entries, root.optLong("updatedAt", 0L))
    }
}

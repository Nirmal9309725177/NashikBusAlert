package org.cue.nashikbus.data

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale

enum class SyncResult { NONE, OK, PARTIAL, FAILED }

data class SyncProgress(
    val running: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
    val result: SyncResult = SyncResult.NONE,
    val count: Int = 0,
    /** Exact diagnostic when the sync fails (HTTP status, timeout, parse error). */
    val error: String = ""
)

object SyncState {
    private val flow = MutableStateFlow(SyncProgress())
    val progress: StateFlow<SyncProgress> get() = flow
    internal fun set(value: SyncProgress) { flow.value = value }
}

/**
 * Downloads bus stops inside the Nashik bounding box from OpenStreetMap.
 *
 * The whole city is fetched in ONE clean Overpass query (no operator/network
 * filters, which return empty on OSM) split into at most two halves with a
 * pause between them, each mirrored across overpass-api.de and
 * overpass.kumi.systems. A sync that ends with 0 stops never restarts
 * itself; it reports the exact error and keeps every stop saved so far.
 */
object StopSync {
    // Two halves of the box, queried with a 1.5 s pause between them.
    private val SPLITS = 2
    private var mutex = Mutex()

    /** @return the saved snapshot, or null if another sync is already running. */
    suspend fun run(context: Context): StopSnapshot? {
        if (!mutex.tryLock()) return null
        val app = context.applicationContext
        try {
            return withContext(Dispatchers.IO) { download(app) }
        } finally {
            mutex.unlock()
        }
    }

    private fun box(south: Double, west: Double, north: Double, east: Double) =
        String.format(Locale.US, "%.5f,%.5f,%.5f,%.5f", south, west, north, east)

    private suspend fun download(context: Context): StopSnapshot {
        // Seed the store from the bundled offline dataset on first launch.
        StopStore.ensureBundled(context)
        val total = SPLITS
        SyncState.set(SyncProgress(running = true, done = 0, total = total))

        val rawStops = LinkedHashMap<String, BusStop>()
        val relations = LinkedHashMap<String, RouteRelation>()
        var failedTiles = 0
        var failedRelationTiles = 0
        var firstError: String? = null
        var done = 0

        val latSpan = (OsmParser.NORTH - OsmParser.SOUTH) / SPLITS
        val lonSpan = (OsmParser.EAST - OsmParser.WEST) / SPLITS
        for (i in 0 until SPLITS) {
            val s = OsmParser.SOUTH + latSpan * i
            val n = OsmParser.SOUTH + latSpan * (i + 1)
            val b = box(s, OsmParser.WEST, n, OsmParser.EAST)

            // One clean query: every bus stop in the half-box, no operator filters.
            val ql = """
                [out:json][timeout:90];
                (
                  node["highway"="bus_stop"]($b);
                  node["public_transport"="platform"]["bus"="yes"]($b);
                  node["amenity"="bus_station"]($b);
                  way["amenity"="bus_station"]($b);
                );
                out center tags;
            """.trimIndent()
            try {
                val elements = OverpassClient.query(ql)
                for (stop in OsmParser.parseStops(elements)) rawStops[stop.id] = stop
            } catch (c: CancellationException) {
                SyncState.set(SyncProgress(result = SyncResult.NONE))
                throw c
            } catch (e: Exception) {
                failedTiles++
                if (firstError == null) firstError = e.message ?: e.javaClass.simpleName
            }
            delay(1_500)

            // Bus-route relations give agency and route numbers; optional, never fatal.
            try {
                val rel = OverpassClient.query(
                    """[out:json][timeout:60];relation["type"="route"]["route"="bus"]($b);out body;"""
                )
                for (r in OsmParser.parseRelations(rel)) {
                    relations["${r.ref}|${r.memberIds.firstOrNull()}|${r.memberIds.size}"] = r
                }
            } catch (c: CancellationException) {
                SyncState.set(SyncProgress(result = SyncResult.NONE))
                throw c
            } catch (e: Exception) {
                failedRelationTiles++
            }
            delay(1_500)

            done++
            SyncState.set(SyncProgress(running = true, done = done, total = total))
        }

        val previous = StopStore.load(context)
        if (rawStops.isEmpty()) {
            // Never wipe saved stops and never restart: report the exact error.
            SyncState.set(
                SyncProgress(
                    result = SyncResult.FAILED,
                    count = previous.stops.size,
                    error = firstError ?: "Overpass returned 0 bus stops for the Nashik box"
                )
            )
            return StopSnapshot(previous.stops, previous.updatedAt, false)
        }

        var stops = OsmParser.applyRelations(rawStops.values.toList(), relations.values)

        if (failedTiles > 0 || failedRelationTiles > 0) {
            // Never lose stops that were saved earlier just because one tile failed.
            val have = stops.map { it.id }.toHashSet()
            val previousById = previous.stops.associateBy { it.id }
            stops = stops.map { s ->
                val old = previousById[s.id]
                if (old != null && failedRelationTiles > 0 && s.routes.isEmpty() && !s.verified) {
                    s.copy(agency = old.agency, operatorName = old.operatorName, routes = old.routes, verified = old.verified)
                } else s
            } + previous.stops.filter { it.id !in have }
        }

        val finalStops = OsmParser.dedupe(stops)
        val complete = failedTiles == 0 && failedRelationTiles == 0
        val snapshot = StopSnapshot(finalStops, System.currentTimeMillis(), complete)
        StopStore.save(context, snapshot)
        SyncState.set(
            SyncProgress(
                result = if (complete) SyncResult.OK else SyncResult.PARTIAL,
                count = finalStops.size
            )
        )
        return snapshot
    }
}

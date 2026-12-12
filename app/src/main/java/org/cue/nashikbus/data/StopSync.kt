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
    val count: Int = 0
)

object SyncState {
    private val flow = MutableStateFlow(SyncProgress())
    val progress: StateFlow<SyncProgress> get() = flow
    internal fun set(value: SyncProgress) { flow.value = value }
}

/** Downloads every bus stop inside Nashik's bounding box from OpenStreetMap and saves the accepted ones. */
object StopSync {
    private const val ROWS = 3
    private const val COLS = 3
    private val mutex = Mutex()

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

    private suspend fun download(context: Context): StopSnapshot {
        val total = ROWS * COLS
        SyncState.set(SyncProgress(running = true, done = 0, total = total))

        val rawStops = LinkedHashMap<String, BusStop>()
        val relations = LinkedHashMap<String, RouteRelation>()
        var failedTiles = 0
        var failedRelationTiles = 0
        var done = 0

        for (row in 0 until ROWS) for (col in 0 until COLS) {
            val s = OsmParser.SOUTH + (OsmParser.NORTH - OsmParser.SOUTH) * row / ROWS
            val n = OsmParser.SOUTH + (OsmParser.NORTH - OsmParser.SOUTH) * (row + 1) / ROWS
            val w = OsmParser.WEST + (OsmParser.EAST - OsmParser.WEST) * col / COLS
            val e = OsmParser.WEST + (OsmParser.EAST - OsmParser.WEST) * (col + 1) / COLS
            val box = String.format(Locale.US, "%.5f,%.5f,%.5f,%.5f", s, w, n, e)

            try {
                val elements = OverpassClient.query(
                    """
                    [out:json][timeout:60];
                    (
                      node["highway"="bus_stop"]($box);
                      node["public_transport"="platform"]["bus"="yes"]($box);
                      node["amenity"="bus_station"]($box);
                      way["amenity"="bus_station"]($box);
                    );
                    out center tags;
                    """.trimIndent()
                )
                for (stop in OsmParser.parseStops(elements)) rawStops[stop.id] = stop
            } catch (c: CancellationException) {
                SyncState.set(SyncProgress(result = SyncResult.NONE))
                throw c
            } catch (ex: Exception) {
                failedTiles++
            }
            delay(1_000)

            try {
                val rel = OverpassClient.query("""[out:json][timeout:60];rel["type"="route"]["route"="bus"]($box);out body;""")
                for (r in OsmParser.parseRelations(rel)) {
                    relations["${r.ref}|${r.memberIds.firstOrNull()}|${r.memberIds.size}"] = r
                }
            } catch (c: CancellationException) {
                SyncState.set(SyncProgress(result = SyncResult.NONE))
                throw c
            } catch (ex: Exception) {
                failedRelationTiles++
            }
            delay(1_000)

            done++
            SyncState.set(SyncProgress(running = true, done = done, total = total))
        }

        val previous = StopStore.load(context)
        if (rawStops.isEmpty()) {
            SyncState.set(SyncProgress(result = SyncResult.FAILED, count = previous.stops.size))
            throw IOException("No bus stops could be downloaded")
        }

        var stops = OsmParser.applyRelations(rawStops.values.toList(), relations.values)

        if (failedTiles > 0 || failedRelationTiles > 0) {
            // Never lose stops that were saved earlier just because one tile failed this time.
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


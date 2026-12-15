package org.cue.nashikbus.data

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Identify the app to the free OpenStreetMap services (required by their usage policies). */
internal const val USER_AGENT = "NashikBusAlert/3.0 (Android; contact: your-email@example.com)"

/** OpenStreetMap Overpass API client with fail-over between public mirrors. */
object OverpassClient {
    // Public Overpass mirrors go up and down weekly, so the list is long and every
    // one is tried in turn. The order is only a preference.
    private val endpoints = listOf(
        "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
        "https://overpass-api.de/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter",
        "https://overpass.private.coffee/api/interpreter",
        "https://overpass.osm.ch/api/interpreter",
        "https://overpass.osm.jp/api/interpreter",
        "https://overpass.openstreetmap.ru/api/interpreter"
    )

    /**
     * Runs one Overpass query and returns its "elements" array.
     *
     * A mirror can answer HTTP 200 with an XML/HTML page (rate limit, timeout, or a
     * load-balancer error page). That used to crash the whole sync with
     * "Value <?xml of type java.lang.String cannot be converted to JSONObject";
     * now any answer that is not a JSON object is skipped and the next mirror is
     * tried instead.
     *
     * Blocking; call from a background dispatcher. Throws [IOException] when every
     * mirror failed.
     */
    fun query(ql: String): JSONArray {
        var lastError: Exception? = null
        for (endpoint in endpoints) {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 12_000
                    readTimeout = 90_000
                    useCaches = false
                    doOutput = true
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
                    setRequestProperty("User-Agent", USER_AGENT)
                }
                val payload = "data=${URLEncoder.encode(ql, "UTF-8")}".toByteArray(Charsets.UTF_8)
                connection.outputStream.use { it.write(payload) }

                val status = connection.responseCode
                if (status != 200) {
                    runCatching { connection.errorStream?.close() }
                    lastError = IOException("Overpass HTTP $status")
                    continue
                }

                val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val trimmed = body.trimStart('﻿', ' ', '\n', '\r', '\t')

                // 200 + XML/HTML = the mirror is busy, timed out, or refused the query.
                // Skip it cleanly instead of throwing a JSON exception.
                if (trimmed.isEmpty()) {
                    lastError = IOException("Empty answer from Overpass mirror")
                    continue
                }
                if (trimmed.startsWith("<")) {
                    lastError = IOException("Map server sent an error page instead of data")
                    continue
                }
                if (!trimmed.startsWith("{")) {
                    lastError = IOException("Unexpected answer from Overpass mirror")
                    continue
                }

                val json = try {
                    JSONObject(trimmed)
                } catch (e: JSONException) {
                    lastError = IOException("Unreadable answer from Overpass mirror")
                    continue
                }

                // Overpass answers 200 with a "remark" when a query ran out of time or memory.
                val remark = json.optString("remark")
                if (remark.contains("error", ignoreCase = true) || remark.contains("timed out", ignoreCase = true)) {
                    lastError = IOException(remark)
                    continue
                }

                val elements = json.optJSONArray("elements") ?: JSONArray()
                // A mirror that answers 200 with no elements may simply be missing
                // this part of the world, so try the next one before believing it.
                // Only the last mirror's empty answer is accepted as a real zero.
                if (elements.length() == 0 && endpoint != endpoints.last()) {
                    lastError = IOException("No data from mirror")
                    continue
                }
                return elements
            } catch (e: Exception) {
                lastError = e
            } finally {
                connection?.disconnect()
            }
        }
        throw IOException("Map servers unavailable: ${lastError?.message ?: "no answer"}", lastError)
    }
}

/** Reverse geocoding (road / area / city) through OpenStreetMap Nominatim. */
object GeocodeClient {
    /** Blocking; returns null when offline or when nothing was found. */
    fun reverse(lat: Double, lon: Double, languageTag: String): Address? {
        var connection: HttpURLConnection? = null
        return try {
            val url = URL(
                "https://nominatim.openstreetmap.org/reverse?format=jsonv2&zoom=18&addressdetails=1" +
                    "&lat=${"%.6f".format(java.util.Locale.US, lat)}&lon=${"%.6f".format(java.util.Locale.US, lon)}" +
                    "&accept-language=$languageTag,en"
            )
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 10_000
                useCaches = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", USER_AGENT)
            }
            if (connection.responseCode != 200) return null
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val trimmed = body.trimStart('﻿', ' ', '\n', '\r', '\t')
            if (!trimmed.startsWith("{")) return null
            val json = JSONObject(trimmed)
            val a = json.optJSONObject("address") ?: return null
            fun pick(vararg keys: String) = keys.map { a.optString(it).trim() }.firstOrNull { it.isNotBlank() }.orEmpty()
            val result = Address(
                road = pick("road", "pedestrian", "footway", "path", "residential"),
                area = pick("neighbourhood", "suburb", "city_district", "quarter", "hamlet"),
                city = pick("city", "town", "village", "municipality", "county"),
                placeName = json.optString("name").trim()
            )
            if (result.road.isBlank() && result.area.isBlank() && result.city.isBlank()) null else result
        } catch (e: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }
}

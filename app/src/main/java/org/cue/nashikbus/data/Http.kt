package org.cue.nashikbus.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Identify the app to the free OpenStreetMap services (required by their usage policies).
 * Put a real contact e-mail here before publishing the app.
 */
internal const val USER_AGENT = "NashikBusAlert/2.0 (Android; contact: your-email@example.com)"

/** OpenStreetMap Overpass API client with fail-over between public mirrors. */
object OverpassClient {
    private val endpoints = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter",
        "https://overpass.private.coffee/api/interpreter"
    )

    /** Blocking; call from a background dispatcher. Throws [IOException] when every mirror failed. */
    fun query(ql: String): JSONArray {
        var lastError: Exception? = null
        for (endpoint in endpoints) {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 12_000
                    readTimeout = 70_000
                    useCaches = false
                    doOutput = true
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
                    setRequestProperty("User-Agent", USER_AGENT)
                }
                val payload = "data=${URLEncoder.encode(ql, "UTF-8")}".toByteArray(Charsets.UTF_8)
                connection.outputStream.use { it.write(payload) }
                val status = connection.responseCode
                if (status !in 200..299) {
                    lastError = IOException("Overpass HTTP $status")
                    continue
                }
                val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val json = JSONObject(body)
                val elements = json.optJSONArray("elements") ?: JSONArray()
                // Overpass answers 200 with a "remark" when a query ran out of time or memory.
                if (json.optString("remark").contains("error", ignoreCase = true)) {
                    lastError = IOException(json.optString("remark"))
                    continue
                }
                return elements
            } catch (e: Exception) {
                lastError = e
            } finally {
                connection?.disconnect()
            }
        }
        throw IOException("Map servers unavailable: ${lastError?.message}", lastError)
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
            if (connection.responseCode !in 200..299) return null
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(body)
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


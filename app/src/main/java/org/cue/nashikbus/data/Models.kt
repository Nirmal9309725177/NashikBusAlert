package org.cue.nashikbus.data

import org.cue.nashikbus.logic.AppLanguage

enum class Agency { CITILINC, NMC, MSRTC, OTHER, UNKNOWN }

/** A bus stop downloaded from OpenStreetMap. Never constructed from hardcoded data. */
data class BusStop(
    val id: String,
    val name: String,
    val nameMr: String = "",
    val nameHi: String = "",
    val lat: Double,
    val lon: Double,
    val agency: Agency = Agency.UNKNOWN,
    val operatorName: String = "",
    val isStation: Boolean = false,
    val routes: List<String> = emptyList(),
    /** True when OSM carries operator/network data or the stop belongs to a bus-route relation. */
    val verified: Boolean = false
) {
    fun nameFor(lang: AppLanguage): String {
        val localized = when (lang) {
            AppLanguage.MR -> nameMr
            AppLanguage.HI -> nameHi
            AppLanguage.EN -> name
        }
        return localized.ifBlank { name }.ifBlank { nameMr }.ifBlank { nameHi }
    }
}

data class Address(val road: String, val area: String, val city: String, val placeName: String = "") {
    /** Key that changes when the person enters a new locality. */
    fun localityKey(): String = area.ifBlank { road }.trim().lowercase()
}

data class StopSnapshot(val stops: List<BusStop>, val updatedAt: Long, val complete: Boolean) {
    companion object { val EMPTY = StopSnapshot(emptyList(), 0L, false) }
}


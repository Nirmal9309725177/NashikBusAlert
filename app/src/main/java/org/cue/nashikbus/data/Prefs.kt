package org.cue.nashikbus.data

import android.content.Context
import org.cue.nashikbus.logic.AppLanguage

class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("nashik_bus_prefs", Context.MODE_PRIVATE)

    var language: AppLanguage
        get() = AppLanguage.fromTag(sp.getString("language", null)) ?: AppLanguage.defaultForDevice()
        set(value) = sp.edit().putString("language", value.tag).apply()

    var announceLocality: Boolean
        get() = sp.getBoolean("announce_locality", true)
        set(value) = sp.edit().putBoolean("announce_locality", value).apply()

    /** When true only stops with operator/network data or a bus-route relation are announced. */
    var verifiedOnly: Boolean
        get() = sp.getBoolean("verified_only", false)
        set(value) = sp.edit().putBoolean("verified_only", value).apply()

    var askedBackgroundLocation: Boolean
        get() = sp.getBoolean("asked_background", false)
        set(value) = sp.edit().putBoolean("asked_background", value).apply()

    /** Used to restart tracking if Android recreates the service. */
    var trackingWanted: Boolean
        get() = sp.getBoolean("tracking_wanted", false)
        set(value) = sp.edit().putBoolean("tracking_wanted", value).apply()
}


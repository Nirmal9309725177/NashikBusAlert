package org.cue.nashikbus.logic

import org.cue.nashikbus.data.Address
import org.cue.nashikbus.data.Agency
import org.cue.nashikbus.data.BusStop
import org.cue.nashikbus.logic.AppLanguage.EN
import org.cue.nashikbus.logic.AppLanguage.HI
import org.cue.nashikbus.logic.AppLanguage.MR

data class NearestStop(val stop: BusStop, val meters: Int, val bearingDeg: Double)

/** All spoken sentences, in English, Marathi and Hindi. */
object Messages {

    private fun agencyPrefix(stop: BusStop, lang: AppLanguage): String = when (stop.agency) {
        Agency.CITILINC -> if (lang == EN) "Citilinc " else "सिटीलिंक "
        Agency.MSRTC -> when (lang) { EN -> "MSRTC "; MR -> "एस्टी "; HI -> "एस्टी " }
        Agency.NMC -> when (lang) { EN -> "N M C "; MR -> "मनपा "; HI -> "मनपा " }
        else -> ""
    }

    private fun routesPhrase(stop: BusStop, lang: AppLanguage): String {
        if (stop.routes.isEmpty()) return ""
        val list = stop.routes.take(4).joinToString(", ")
        return when (lang) { EN -> " Routes $list."; MR -> " मार्ग $list."; HI -> " रूट $list।" }
    }

    fun approaching(stop: BusStop, meters: Int, lang: AppLanguage): String {
        val name = stop.nameFor(lang).trim()
        val prefix = agencyPrefix(stop, lang)
        val routes = routesPhrase(stop, lang)
        return when (lang) {
            EN -> if (name.isEmpty()) "Bus stop ahead in about $meters metres.$routes"
                  else "$prefix$name bus stop ahead in about $meters metres.$routes"
            MR -> if (name.isEmpty()) "पुढे सुमारे $meters मीटरवर बस थांबा आहे.$routes"
                  else "$prefix$name बस थांबा पुढे सुमारे $meters मीटरवर आहे.$routes"
            HI -> if (name.isEmpty()) "आगे लगभग $meters मीटर पर बस स्टॉप है।$routes"
                  else "$prefix$name बस स्टॉप आगे लगभग $meters मीटर पर है।$routes"
        }
    }

    fun arriving(stop: BusStop, lang: AppLanguage): String {
        val name = stop.nameFor(lang).trim()
        val prefix = agencyPrefix(stop, lang)
        return when (lang) {
            EN -> if (name.isEmpty()) "Arriving at a bus stop." else "Arriving at $prefix$name bus stop."
            MR -> if (name.isEmpty()) "बस थांबा आला." else "$prefix$name बस थांबा आला."
            HI -> if (name.isEmpty()) "बस स्टॉप आ गया।" else "$prefix$name बस स्टॉप आ गया।"
        }
    }

    fun passed(stop: BusStop, lang: AppLanguage): String {
        val name = stop.nameFor(lang).trim()
        val prefix = agencyPrefix(stop, lang)
        return when (lang) {
            EN -> if (name.isEmpty()) "You have passed the bus stop." else "You have passed $prefix$name bus stop."
            MR -> if (name.isEmpty()) "तुम्ही बस थांबा मागे टाकला आहே." else "$prefix$name बस थांबा मागे टाकला आहே."
            HI -> if (name.isEmpty()) "आप बस स्टॉप से आगे निकल गए हैं।" else "$prefix$name बस स्टॉप से आप आगे निकल गए हैं।"
        }
    }

    fun alert(alert: Alert, lang: AppLanguage): String = when (alert.stage) {
        Stage.APPROACHING -> approaching(alert.stop, alert.distanceMeters, lang)
        Stage.ARRIVING -> arriving(alert.stop, lang)
        Stage.PASSED -> passed(alert.stop, lang)
    }

    fun locality(address: Address, lang: AppLanguage, includeCity: Boolean): String {
        val place = listOf(address.road, address.area, if (includeCity) address.city else "")
            .filter { it.isNotBlank() }.distinct().joinToString(", ")
        if (place.isEmpty()) return ""
        return when (lang) {
            EN -> "You are at $place."
            MR -> "तुम्ही $place येथे आहात."
            HI -> "आप $place पर हैं।"
        }
    }

    private fun cardinal(bearing: Double, lang: AppLanguage): String {
        val index = (((bearing + 22.5) % 360.0) / 45.0).toInt().coerceIn(0, 7)
        val names = when (lang) {
            EN -> listOf("north", "north-east", "east", "south-east", "south", "south-west", "west", "north-west")
            MR -> listOf("उत्तर", "ईशान्य", "पूर्व", "आग्नेय", "दक्षिण", "नैऋत्य", "पश्चिम", "वायव्य")
            HI -> listOf("उत्तर", "उत्तर-पूर्व", "पूर्व", "दक्षिण-पूर्व", "दक्षिण", "दक्षिण-पश्चिम", "पश्चिम", "उत्तर-पश्चिम")
        }
        return names[index]
    }

    fun nearestStop(n: NearestStop, lang: AppLanguage): String {
        val name = n.stop.nameFor(lang).trim()
        val dir = cardinal(n.bearingDeg, lang)
        val prefix = agencyPrefix(n.stop, lang)
        return when (lang) {
            EN -> "Nearest bus stop: $prefix$name, ${n.meters} metres to the $dir."
            MR -> "सर्वात जवळचा बस थांबा $prefix$name, $dir दिशेला ${n.meters} मीटर."
            HI -> "सबसे नजदीकी बस स्टॉप $prefix$name, $dir दिशा में ${n.meters} मीटर।"
        }
    }

    fun whereAmI(address: Address?, nearest: NearestStop?, lang: AppLanguage): String {
        val parts = ArrayList<String>()
        val place = address?.let { locality(it, lang, includeCity = true) }.orEmpty()
        parts += place.ifEmpty { addressUnavailable(lang) }
        parts += if (nearest != null) nearestStop(nearest, lang) else noStops(lang)
        return parts.joinToString(" ")
    }

    fun addressUnavailable(lang: AppLanguage) = when (lang) {
        EN -> "Street name is unavailable right now."
        MR -> "रस्त्याचे नाव सध्या उपलब्ध नाही."
        HI -> "सड़क का नाम अभी उपलब्ध नहीं है।"
    }

    fun noStops(lang: AppLanguage) = when (lang) {
        EN -> "No bus stops are saved yet. Connect to the internet to download them."
        MR -> "अजून बस थांबे सेव्ह नाहीत. ते डाउनलोड करण्यासाठी इंटरनेट जोडा."
        HI -> "अभी कोई बस स्टॉप सेव नहीं है। डाउनलोड करने के लिए इंटरनेट जोड़ें।"
    }

    fun noLocation(lang: AppLanguage) = when (lang) {
        EN -> "Could not get your location. Please try again outdoors."
        MR -> "तुमचे लोकेशन मिळाले नाही. कृपया मोकळ्या जागा पुन्हा प्रयत्न करा."
        HI -> "आपकी लोकेशन नहीं मिली। कृपया खुली जगह में फिर कोशिश करें।"
    }

    fun trackingOn(lang: AppLanguage) = when (lang) {
        EN -> "Bus stop alerts are on. I will announce each stop 300 to 150 metres ahead."
        MR -> "बस थांबा सूचना सुरू. प्रत्येक थांब्याच्या ३०० ते १५० मीटर आधी सांगेन."
        HI -> "बस स्टॉप अलर्ट चालू। हर स्टॉप से 300 से 150 मीटर पहले बताऊंगा।"
    }

    fun trackingOff(lang: AppLanguage) = when (lang) {
        EN -> "Bus stop alerts are off."
        MR -> "बस थांबा सूचना बंद."
        HI -> "बस स्टॉप अलर्ट बंद।"
    }

    fun languageSample(lang: AppLanguage) = when (lang) {
        EN -> "Speech language is English."
        MR -> "बोलण्याची भाषा मराठी आहे."
        HI -> "बोलने की भाषा हिंदी है।"
    }
}


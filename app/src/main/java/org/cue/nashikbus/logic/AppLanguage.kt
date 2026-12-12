package org.cue.nashikbus.logic

import java.util.Locale

/** Languages for spoken announcements. */
enum class AppLanguage(val tag: String, val nativeName: String) {
    EN("en", "English"),
    MR("mr", "मराठी"),
    HI("hi", "हिंदी");

    val locale: Locale get() = if (this == EN) Locale("en", "IN") else Locale(tag, "IN")

    fun next(): AppLanguage = entries[(ordinal + 1) % entries.size]

    companion object {
        fun fromTag(tag: String?): AppLanguage? = entries.firstOrNull { it.tag == tag }

        fun defaultForDevice(): AppLanguage =
            fromTag(Locale.getDefault().language) ?: EN
    }
}


package org.cue.nashikbus.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.cue.nashikbus.logic.AppLanguage
import java.util.concurrent.atomic.AtomicInteger

/**
 * Text-to-speech wrapper. Falls back to English if the phone has no voice for the chosen language,
 * and briefly lowers other audio (music) while speaking.
 */
class Speaker(context: Context, preferred: AppLanguage) {
    private val app = context.applicationContext
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var tts: TextToSpeech? = null
    private var preferredLanguage = preferred
    private val pending = ArrayList<Pair<Boolean, (AppLanguage) -> String>>()
    private val outstanding = AtomicInteger(0)
    private var focusRequest: AudioFocusRequest? = null

    @Volatile private var ready = false

    /** Language actually used for speech (may differ from the preferred one if no voice is installed). */
    @Volatile var language: AppLanguage = preferred
        private set

    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    init {
        tts = TextToSpeech(app) { status -> onInit(status) }
    }

    @Synchronized
    private fun onInit(status: Int) {
        val engine = tts ?: return
        if (status != TextToSpeech.SUCCESS) return
        engine.setAudioAttributes(attributes)
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) = finished()
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = finished()
            override fun onError(utteranceId: String?, errorCode: Int) = finished()
            override fun onStop(utteranceId: String?, interrupted: Boolean) = finished()
        })
        applyLanguage(engine)
        ready = true
        val queued = ArrayList(pending)
        pending.clear()
        queued.forEach { (interrupt, message) -> say(message(language), interrupt) }
    }

    private fun applyLanguage(engine: TextToSpeech) {
        val result = engine.setLanguage(preferredLanguage.locale)
        val ok = result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED
        if (ok) {
            language = preferredLanguage
        } else {
            engine.setLanguage(AppLanguage.EN.locale)
            language = AppLanguage.EN
        }
    }

    @Synchronized
    fun setPreferredLanguage(lang: AppLanguage) {
        preferredLanguage = lang
        val engine = tts
        if (ready && engine != null) applyLanguage(engine) else language = lang
    }

    /**
     * Speaks the message built for the language in use and returns the spoken text.
     * If the engine is still starting, the message is queued and spoken as soon as it is ready.
     */
    @Synchronized
    fun speak(interrupt: Boolean = true, message: (AppLanguage) -> String): String {
        if (!ready) {
            while (pending.size >= 3) pending.removeAt(0)
            pending.add(interrupt to message)
            return message(preferredLanguage)
        }
        val text = message(language)
        say(text, interrupt)
        return text
    }

    private fun say(text: String, interrupt: Boolean) {
        if (text.isBlank()) return
        val engine = tts ?: return
        requestFocus()
        outstanding.incrementAndGet()
        val code = engine.speak(
            text,
            if (interrupt) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD,
            null,
            "nb-${System.nanoTime()}"
        )
        if (code != TextToSpeech.SUCCESS) finished()
    }

    private fun requestFocus() {
        val request = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener { }
            .build()
            .also { focusRequest = it }
        audio.requestAudioFocus(request)
    }

    private fun finished() {
        if (outstanding.decrementAndGet() <= 0) {
            outstanding.set(0)
            focusRequest?.let { audio.abandonAudioFocusRequest(it) }
        }
    }

    @Synchronized
    fun stop() {
        tts?.stop()
    }

    @Synchronized
    fun shutdown() {
        ready = false
        tts?.stop()
        tts?.shutdown()
        tts = null
        focusRequest?.let { audio.abandonAudioFocusRequest(it) }
    }
}


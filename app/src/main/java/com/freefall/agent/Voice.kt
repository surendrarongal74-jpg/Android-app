package com.freefall.agent

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import java.util.Locale

/**
 * Speech in, speech out, in whatever language the phone's recognizer supports
 * (Telugu, Hindi, Tamil, English, Spanish, Arabic, Japanese... 100+ languages with Google's recognizer).
 * Streams partial words so the agent can start acting before the sentence ends.
 */
class Voice(private val ctx: Context, private val prefs: Prefs) {

    companion object {
        const val NO_SPEECH = "I didn't catch that"
        /** Errors where simply listening again usually works. */
        fun isRetryable(message: String) = message == NO_SPEECH || message.startsWith("Speech error") || message == "Cancelled" ||
            message == "Speech needs a connection for this language"
    }

    interface Listener {
        fun onPartial(text: String)
        /** Other ways the recognizer heard the same words, best first; sent just before onFinal. */
        fun onAlternatives(alts: List<String>) {}
        fun onFinal(text: String)
        fun onLevel(rms: Float) {}
        fun onError(message: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    val available: Boolean get() = SpeechRecognizer.isRecognitionAvailable(ctx)

    /** The chosen language, else the phone's; English phones in India use Indian English, which hears Indian names and Hinglish far better. */
    fun locale(): Locale {
        prefs.language.takeIf { it.isNotEmpty() }?.let { return Locale.forLanguageTag(it) }
        val d = Locale.getDefault()
        return if (d.language == "en" && d.country != "IN" && java.util.TimeZone.getDefault().id == "Asia/Kolkata") Locale("en", "IN") else d
    }

    fun listen(listener: Listener) = main.post {
        stopListening()
        val r = SpeechRecognizer.createSpeechRecognizer(ctx)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) = listener.onLevel(rmsdB)
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    ?.takeIf { it.isNotBlank() }?.let(listener::onPartial)
            }
            override fun onResults(results: Bundle?) {
                val all = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty().filter { it.isNotBlank() }
                val t = all.firstOrNull().orEmpty()
                if (t.isBlank()) listener.onError(NO_SPEECH) else {
                    listener.onAlternatives(all.drop(1).take(4))
                    listener.onFinal(t)
                }
            }
            override fun onError(error: Int) {
                listener.onError(
                    when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> NO_SPEECH
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is off. Open FreeFall to allow it."
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech needs a connection for this language"
                        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "This language isn't installed for speech on your phone"
                        else -> "Speech error $error"
                    }
                )
            }
        })
        val tag = locale().toLanguageTag()
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, tag)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            // v2.0 ended after 0.7 s of silence, which cut people off mid-sentence. Give natural pauses room.
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1500L)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
        try { r.startListening(intent) } catch (e: Exception) { listener.onError(e.message ?: "Speech failed to start") }
    }

    fun stopListening() {
        recognizer?.let { runCatching { it.cancel(); it.destroy() } }
        recognizer = null
    }

    fun speak(text: String) {
        if (!prefs.speakResults || text.isBlank()) return
        val t = tts
        if (t == null) {
            tts = TextToSpeech(ctx.applicationContext) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) say(text)
            }
        } else if (ttsReady) say(text)
    }

    /** Speaks and suspends until finished (max ~12 s), so the mic doesn't pick up FreeFall's own voice. */
    suspend fun speakAndWait(text: String) {
        if (!prefs.speakResults || text.isBlank()) return
        val t = tts ?: suspendCancellableCoroutine<TextToSpeech?> { cont ->
            var created: TextToSpeech? = null
            created = TextToSpeech(ctx.applicationContext) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (cont.isActive) cont.resume(if (ttsReady) created else null)
            }
            tts = created
        } ?: return
        if (!ttsReady) return
        withTimeoutOrNull(12_000L + text.length * 60L) {
            suspendCancellableCoroutine<Unit> { cont ->
                val id = "ff" + System.nanoTime()
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) { if (utteranceId == id && cont.isActive) cont.resume(Unit) }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) { if (utteranceId == id && cont.isActive) cont.resume(Unit) }
                })
                val loc = locale()
                if (t.isLanguageAvailable(loc) >= TextToSpeech.LANG_AVAILABLE) t.language = loc
                if (t.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS && cont.isActive) cont.resume(Unit)
                cont.invokeOnCancellation { runCatching { t.stop() } }
            }
        }
    }

    private fun say(text: String) {
        val t = tts ?: return
        val loc = locale()
        if (t.isLanguageAvailable(loc) >= TextToSpeech.LANG_AVAILABLE) t.language = loc
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "ff")
    }

    fun shutdown() {
        stopListening()
        tts?.shutdown()
        tts = null
    }
}

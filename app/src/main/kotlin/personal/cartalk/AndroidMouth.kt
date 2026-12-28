package personal.cartalk

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import personal.cartalk.core.Mouth

/** Android's text to speech, which runs on the phone. Pauses music while it speaks. Main thread only. */
class AndroidMouth(context: Context) : Mouth {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attributes)
        .build()
    private val started = CompletableDeferred<Boolean>()
    private var speaking: CompletableDeferred<Unit>? = null
    private val tts = TextToSpeech(context.applicationContext) { status ->
        started.complete(status == TextToSpeech.SUCCESS)
    }

    init {
        tts.setAudioAttributes(attributes)
        tts.setOnUtteranceProgressListener(
            object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) = finished()

                @Deprecated("Required by older Android versions")
                override fun onError(id: String?) = finished()
                override fun onStop(id: String?, interrupted: Boolean) = finished()
            },
        )
    }

    override suspend fun say(text: String) {
        if (!started.await() || text.isBlank()) return
        val done = CompletableDeferred<Unit>()
        speaking?.complete(Unit)
        speaking = done
        audio.requestAudioFocus(focus)
        try {
            val clipped = text.take(TextToSpeech.getMaxSpeechInputLength() - 1)
            if (tts.speak(clipped, TextToSpeech.QUEUE_FLUSH, null, "reply") != TextToSpeech.SUCCESS) return
            done.await()
        } finally {
            if (speaking === done) tts.stop()
            audio.abandonAudioFocusRequest(focus)
        }
    }

    override fun hush() {
        tts.stop()
        speaking?.complete(Unit)
    }

    private fun finished() {
        speaking?.complete(Unit)
    }
}

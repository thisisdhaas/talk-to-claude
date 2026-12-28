package personal.cartalk

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.suspendCancellableCoroutine
import personal.cartalk.core.Ears
import personal.cartalk.core.Heard
import kotlin.coroutines.resume

/**
 * Android's speech recognizer, on the phone itself where the phone can (Android 13 and later, with the offline
 * speech pack). Elsewhere it is the phone's default recognizer, usually Google's, which may send the audio to Google.
 * This app still has no internet access of its own. Main thread only.
 */
class AndroidEars(private val context: Context) : Ears {
    private var recognizer: SpeechRecognizer? = null

    val onDevice: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    val permitted: Boolean
        get() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override val ready: Boolean
        get() = permitted && (onDevice || SpeechRecognizer.isRecognitionAvailable(context))

    override suspend fun listen(partial: (String) -> Unit): Heard = suspendCancellableCoroutine { waiting ->
        val recognizer = recognizer ?: create().also { recognizer = it }
        fun done(heard: Heard) {
            if (waiting.isActive) waiting.resume(heard)
        }
        recognizer.setRecognitionListener(
            object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    val best = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    done(if (best.isNullOrBlank()) Heard.Nothing else Heard.Words(best))
                }

                override fun onPartialResults(results: Bundle?) {
                    results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let(partial)
                }

                override fun onError(error: Int) {
                    done(
                        when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> Heard.Nothing
                            else -> Heard.Failed(describe(error)).also { Report.add("Recognizer error: $it") }
                        },
                    )
                }

                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            },
        )
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            // A driver pauses mid-sentence. Wait a little before calling a stretch finished.
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
        try {
            recognizer.startListening(intent)
        } catch (e: RuntimeException) {
            done(Heard.Failed(e.javaClass.simpleName))
        }
        waiting.invokeOnCancellation { recognizer.cancel() }
    }

    override fun release() {
        recognizer?.destroy()
        recognizer = null
        ListenService.stop(context)
    }

    private fun create(): SpeechRecognizer =
        if (onDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } else {
            SpeechRecognizer.createSpeechRecognizer(context)
        }

    private fun describe(error: Int) = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "microphone problem"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "no microphone permission"
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "no network for speech"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "recognizer busy"
        else -> "error $error"
    }
}

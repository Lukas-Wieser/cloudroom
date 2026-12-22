package dev.cloudroom.car

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The phone's own speech recognition on an already recorded sentence (16 bit mono), so no Cloudroom voice clip is
 * used. Null when this phone cannot do it; the caller then asks Cloudroom.
 */
@SuppressLint("NewApi", "MissingPermission")
suspend fun recognize(context: Context, pcm: ByteArray, rate: Int): String? {
  if (Build.VERSION.SDK_INT < 33 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) return null
  return withContext(Dispatchers.Main) {
    val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
    val (input, output) = ParcelFileDescriptor.createPipe()
    try {
      withTimeoutOrNull(15_000) {
        suspendCancellableCoroutine<String?> { done ->
          fun finish(text: String?) { if (done.isActive) done.resume(text) }
          recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle) =
              finish(results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()?.ifEmpty { null })
            override fun onError(error: Int) {
              Log.w("CloudroomCall", "on-device recognition failed: $error")
              finish(null)
            }
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
          })
          recognizer.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
              .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
              .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
              .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, input)
              .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
              .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
              .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, rate),
          )
          // A recognizer that never reads the pipe must not block anything.
          kotlin.concurrent.thread { runCatching { ParcelFileDescriptor.AutoCloseOutputStream(output).use { it.write(pcm) } } }
        }
      }
    } finally {
      recognizer.destroy()
      runCatching { input.close() }
    }
  }
}

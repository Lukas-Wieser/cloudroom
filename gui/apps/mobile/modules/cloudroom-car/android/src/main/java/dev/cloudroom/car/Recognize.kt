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
 * used. Null when nothing was understood.
 */
@SuppressLint("NewApi", "MissingPermission")
suspend fun recognize(context: Context, pcm: ByteArray, rate: Int): String? {
  if (!phoneSpeechAvailable(context)) return null
  val seconds = pcm.size / 2 / rate
  val peak = (0 until pcm.size - 1 step 2).maxOfOrNull { kotlin.math.abs((pcm[it + 1].toInt() shl 8) or (pcm[it].toInt() and 0xff)) } ?: 0
  Log.i("CloudroomCall", "recognizing $seconds s at $rate Hz, peak $peak")
  return withContext(Dispatchers.Main) {
    val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
    val (input, output) = ParcelFileDescriptor.createPipe()
    try {
      var partial: String? = null
      withTimeoutOrNull((seconds + 15) * 1_000L) {
        suspendCancellableCoroutine<String?> { done ->
          fun finish(text: String?) { if (done.isActive) done.resume(text) }
          recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle) =
              finish(results.best() ?: partial)
            override fun onError(error: Int) {
              Log.w("CloudroomCall", "on-device recognition failed: $error")
              finish(partial)
            }
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {
              partialResults?.best()?.let { partial = it }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
          })
          recognizer.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
              .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
              .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
              .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
              .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, input)
              .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
              .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
              .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, rate),
          )
          // A recognizer that never reads the pipe must not block anything.
          // At the speed it was spoken, with a second of quiet after it, as from a microphone: all at once, the
          // recognizer reported "no speech".
          kotlin.concurrent.thread {
            runCatching {
              ParcelFileDescriptor.AutoCloseOutputStream(output).use { out ->
                val chunk = rate / 10 * 2
                val audio = pcm + ByteArray(chunk * 10)
                for (start in audio.indices step chunk) {
                  out.write(audio, start, minOf(chunk, audio.size - start))
                  Thread.sleep(100)
                }
              }
            }
          }
        }
      }
    } finally {
      recognizer.destroy()
      runCatching { input.close() }
    }
  }
}

private fun Bundle.best() = getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()?.ifEmpty { null }

fun phoneSpeechAvailable(context: Context) =
  Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

/**
 * What was said: by Cloudroom, and on the phone when Cloudroom cannot (e.g. this week's free voice clips are used
 * up). With the car setting on, only on the phone. "On the phone" is Whisper once switched on and downloaded, else
 * Android's recognition. Off the main thread.
 */
suspend fun understand(context: Context, pcm: ByteArray, rate: Int): String? {
  val phone = Whisper.ready(context) || phoneSpeechAvailable(context)
  if (phone && carSettings(context).getBoolean(PHONE_SPEECH, false)) return onPhone(context, pcm, rate)
  return try {
    withContext(Dispatchers.IO) { transcribe(context, wav(pcm, rate)).ifEmpty { null } }
  } catch (error: CarError) {
    if (!phone) throw error
    Log.w("CloudroomCall", "Cloudroom did not transcribe, the phone does: ${error.message}")
    onPhone(context, pcm, rate)
  }
}

private suspend fun onPhone(context: Context, pcm: ByteArray, rate: Int): String? {
  if (Whisper.ready(context)) {
    try {
      return withContext(Dispatchers.Default) { Whisper.transcribe(context, pcm, rate) }
    } catch (error: Throwable) {
      Log.w("CloudroomCall", "Whisper failed", error)
    }
  }
  Log.i("CloudroomCall", "Android's recognition, ${Whisper.state(context)}")
  return recognize(context, pcm, rate)
}

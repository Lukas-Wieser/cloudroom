package dev.cloudroom.car

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/** Reads text aloud through the car, with other audio turned down meanwhile. Android Auto needs Android 9+. */
@Suppress("NewApi")
class Speaker(context: Context, private val onDone: () -> Unit = {}) {
  private val audio = context.getSystemService(AudioManager::class.java)
  private val attributes = AudioAttributes.Builder()
    .setUsage(AudioAttributes.USAGE_ASSISTANT)
    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
    .build()
  private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(attributes).build()
  private var ready = false
  private var pending: String? = null
  private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
    ready = status == TextToSpeech.SUCCESS
    pending?.let { pending = null; say(it) }
  }

  fun say(text: String) {
    if (!ready) {
      pending = text
      return
    }
    tts.language = Locale.getDefault()
    tts.setAudioAttributes(attributes)
    tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
      override fun onStart(id: String?) {}
      override fun onDone(id: String?) { audio.abandonAudioFocusRequest(focus); this@Speaker.onDone() }
      @Deprecated("Deprecated in Java")
      override fun onError(id: String?) { audio.abandonAudioFocusRequest(focus); this@Speaker.onDone() }
    })
    audio.requestAudioFocus(focus)
    tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "answer")
  }

  fun stop() {
    pending = null
    tts.stop()
    audio.abandonAudioFocusRequest(focus)
  }

  fun close() {
    stop()
    tts.shutdown()
  }
}

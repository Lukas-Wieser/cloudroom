package dev.cloudroom.car

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import android.util.Log
import kotlin.concurrent.thread

/** Reads text aloud through the car, with other audio turned down meanwhile. Android Auto needs Android 9+. */
@Suppress("NewApi")
class Speaker(context: Context, private val onDone: () -> Unit = {}) {
  private val app = context.applicationContext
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
    pending?.let { pending = null; phoneVoice(it) }
  }

  /** Stops the natural voice that is speaking. */
  private var speaking: AtomicBoolean? = null

  /** For the text being said: runs once it was said to its end. */
  private var finished: () -> Unit = {}

  private fun end() {
    audio.abandonAudioFocusRequest(focus)
    onDone()
  }

  fun say(text: String, finished: () -> Unit = {}) {
    this.finished = finished
    speaking?.set(true)
    if (!NaturalVoice.ready(app)) return phoneVoice(text)
    tts.stop()
    val stopped = AtomicBoolean(false).also { speaking = it }
    thread {
      audio.requestAudioFocus(focus)
      try {
        NaturalVoice.speak(app, text, attributes, stopped::get)
      } catch (error: Throwable) {
        Log.w("CloudroomCall", "natural voice failed", error)
        // Silence would be worse than the phone's voice, which also reports when it is done.
        if (!stopped.get()) phoneVoice(text)
        return@thread
      }
      if (!stopped.get()) { finished(); end() }
    }
  }

  private fun phoneVoice(text: String) {
    if (!ready) {
      pending = text
      return
    }
    tts.language = Locale.getDefault()
    tts.setAudioAttributes(attributes)
    tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
      override fun onStart(id: String?) {}
      override fun onDone(id: String?) { finished(); end() }
      @Deprecated("Deprecated in Java")
      override fun onError(id: String?) = end()
    })
    audio.requestAudioFocus(focus)
    tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "answer")
  }

  fun stop() {
    speaking?.set(true)
    pending = null
    tts.stop()
    audio.abandonAudioFocusRequest(focus)
  }

  fun close() {
    stop()
    tts.shutdown()
  }
}

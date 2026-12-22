package dev.cloudroom.car

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import com.k2fsa.sherpa.onnx.GeneratedAudio
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File
import java.util.Locale
import java.util.Optional
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

const val PIPER = "piper"

/** A Piper voice on the phone, in German or English after the phone's language. */
class PiperVoice(private val model: String, name: String, base: String, parts: List<ModelDownload.Part>) :
  ModelDownload(PIPER, name, base, parts) {
  private var engine: OfflineTts? = null

  @Synchronized
  private fun generate(context: Context, sentence: String): GeneratedAudio {
    val tts = engine ?: OfflineTts(
      config = OfflineTtsConfig(
        model = OfflineTtsModelConfig(
          vits = OfflineTtsVitsModelConfig(
            model = File(folder(context), model).path,
            tokens = File(folder(context), "tokens.txt").path,
            dataDir = File(folder(context), "espeak-ng-data").path,
          ),
          numThreads = 4,
        ),
      ),
    ).also { engine = it }
    return tts.generate(sentence, 0, 1.0f)
  }

  /** Blocks until said or [cancelled]. The next sentence is prepared while one plays. */
  fun speak(context: Context, text: String, attributes: AudioAttributes, cancelled: () -> Boolean) {
    val started = System.currentTimeMillis()
    val sentences = text.split(Regex("(?<=[.!?:])\\s+|\\n+")).filter { it.any(Char::isLetterOrDigit) }
    val queue = ArrayBlockingQueue<Optional<GeneratedAudio>>(2)
    var failure: Throwable? = null
    var done = false
    fun put(item: Optional<GeneratedAudio>) {
      while (!cancelled() && !done) if (queue.offer(item, 100, TimeUnit.MILLISECONDS)) return
    }
    kotlin.concurrent.thread {
      try {
        for (sentence in sentences) {
          if (cancelled() || done) break
          put(Optional.of(generate(context, sentence)))
        }
      } catch (error: Throwable) {
        failure = error
      }
      put(Optional.empty())
    }
    var track: AudioTrack? = null
    var written = 0
    try {
      while (!cancelled()) {
        val next = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
        if (!next.isPresent) break
        val audio = next.get()
        check(audio.sampleRate > 0 && audio.samples.isNotEmpty()) { "Piper could not say this" }
        val output = track ?: AudioTrack.Builder()
          .setAudioAttributes(attributes)
          .setAudioFormat(
            AudioFormat.Builder().setSampleRate(audio.sampleRate).setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
              .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
          )
          .setBufferSizeInBytes(audio.sampleRate * 4 / 2)
          .build().also {
            track = it
            it.play()
            Log.i("CloudroomCall", "Piper starts after ${System.currentTimeMillis() - started} ms")
          }
        val samples = audio.samples
        var at = 0
        while (at < samples.size && !cancelled()) {
          val count = output.write(samples, at, minOf(audio.sampleRate / 10, samples.size - at), AudioTrack.WRITE_BLOCKING)
          check(count > 0) { "cannot play: $count" }
          at += count
          written += count
        }
      }
      failure?.let { throw it }
      // What is still buffered plays out.
      track?.let {
        it.stop()
        var waited = 0
        while (!cancelled() && it.playbackHeadPosition < written && waited < 2_000) {
          Thread.sleep(50)
          waited += 50
        }
      }
    } finally {
      done = true
      track?.release()
    }
  }
}

object Piper {
  private val german = PiperVoice(
    "de_DE-thorsten-medium.onnx", "piper-de",
    "https://huggingface.co/csukuangfj/vits-piper-de_DE-thorsten-medium/resolve/da8bed7888b27d17e1aa8fbd53e6703ab939583a/",
    listOf(
        ModelDownload.Part("de_DE-thorsten-medium.onnx", 63201421, "1c305abe13dda2f50a9783da3e7645396833cdf2d09f24fa9a823c91293d65a6"),
        ModelDownload.Part("tokens.txt", 907, null),
        ModelDownload.Part("espeak-ng-data/phontab", 55796, null),
        ModelDownload.Part("espeak-ng-data/phonindex", 39074, null),
        ModelDownload.Part("espeak-ng-data/phondata", 550424, null),
        ModelDownload.Part("espeak-ng-data/intonations", 2040, null),
        ModelDownload.Part("espeak-ng-data/de_dict", 68276, null),
        ModelDownload.Part("espeak-ng-data/en_dict", 166944, null),
        ModelDownload.Part("espeak-ng-data/lang/gmw/de", 42, null),
        ModelDownload.Part("espeak-ng-data/lang/gmw/en-US", 257, null),
    ),
  )
  private val english = PiperVoice(
    "en_US-amy-medium.onnx", "piper-en",
    "https://huggingface.co/csukuangfj/vits-piper-en_US-amy-medium/resolve/79936839cc9409b1a752a45c629fe21639e1c1b2/",
    listOf(
        ModelDownload.Part("en_US-amy-medium.onnx", 63201425, "fbaa8e36d8f26fe6f3ebb65cab461e629d8b37a5b7c5fb78fb64317db73e1c25"),
        ModelDownload.Part("tokens.txt", 921, null),
        ModelDownload.Part("espeak-ng-data/phontab", 55796, null),
        ModelDownload.Part("espeak-ng-data/phonindex", 39074, null),
        ModelDownload.Part("espeak-ng-data/phondata", 550424, null),
        ModelDownload.Part("espeak-ng-data/intonations", 2040, null),
        ModelDownload.Part("espeak-ng-data/de_dict", 68276, null),
        ModelDownload.Part("espeak-ng-data/en_dict", 166944, null),
        ModelDownload.Part("espeak-ng-data/lang/gmw/de", 42, null),
        ModelDownload.Part("espeak-ng-data/lang/gmw/en-US", 257, null),
    ),
  )

  /** The voice the setting downloads. */
  val voice get() = if (Locale.getDefault().language == "de") german else english

  /** The voice to speak with, or null for the phone's own: switched off, not downloaded, or another language. */
  fun ready(context: Context) =
    voice.takeIf { Locale.getDefault().language in listOf("de", "en") && it.ready(context) }
}

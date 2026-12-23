package dev.cloudroom.car

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import com.k2fsa.sherpa.onnx.GeneratedAudio
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import java.io.File
import java.util.Locale
import java.util.Optional
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

const val NATURAL_VOICE = "naturalVoice"

/** Between two sentences. */
private const val PAUSE_MS = 150

/** What the voice can speak; the phone's own voice does the rest. */
private val LANGUAGES = setOf(
  "en", "ko", "ja", "ar", "bg", "cs", "da", "de", "el", "es", "et", "fi", "fr", "hi", "hr", "hu",
  "id", "it", "lt", "lv", "nl", "pl", "pt", "ro", "ru", "sk", "sl", "sv", "tr", "uk", "vi",
)

/** A natural voice on the phone (Supertonic 3), in the phone's language. Needs no eSpeak, which is under the GPL. */
object NaturalVoice : ModelDownload(
  NATURAL_VOICE, "supertonic-3",
  "https://huggingface.co/csukuangfj2/sherpa-onnx-supertonic-3-tts-int8-2026-05-11/resolve/cca5a0e6c96e1d2c720986bf7e75fcc81dee3ae4/",
  listOf(
    ModelDownload.Part("duration_predictor.int8.onnx", 3700147, "c3eb91414d5ff8a7a239b7fe9e34e7e2bf8a8140d8375ffb14718b1c639325db"),
    ModelDownload.Part("text_encoder.int8.onnx", 36416150, "c7befd5ea8c3119769e8a6c1486c4edc6a3bc8365c67621c881bbb774b9902ff"),
    ModelDownload.Part("vector_estimator.int8.onnx", 78400833, "20cd86fa5c6effedfda0e7cffe5b0569ca401c440a0c3a1d72bf39286c0db3fd"),
    ModelDownload.Part("vocoder.int8.onnx", 25991073, "e923d60f53f95eb1ce235f1dc33ec56d9c057823c96fa6f8acf98f32b0da6152"),
    ModelDownload.Part("tts.json", 8253, null),
    ModelDownload.Part("unicode_indexer.bin", 262144, "8402ca48e5189a8950138580b0fff64db6f072f24ac07cd54ba8b2fbb9883b30"),
    ModelDownload.Part("voice.bin", 517168, "67d5209b0ee8ce6c74105ffbe12fe6a7628aea3b4ba2fcb308a4a67938a93ce8"),
  ),
) {
  private var engine: OfflineTts? = null

  override fun ready(context: Context) = super.ready(context) && Locale.getDefault().language in LANGUAGES

  @Synchronized
  private fun generate(context: Context, sentence: String): GeneratedAudio {
    fun file(name: String) = File(folder(context), name).path
    val tts = engine ?: OfflineTts(
      config = OfflineTtsConfig(
        model = OfflineTtsModelConfig(
          supertonic = OfflineTtsSupertonicModelConfig(
            durationPredictor = file("duration_predictor.int8.onnx"),
            textEncoder = file("text_encoder.int8.onnx"),
            vectorEstimator = file("vector_estimator.int8.onnx"),
            vocoder = file("vocoder.int8.onnx"),
            ttsJson = file("tts.json"),
            unicodeIndexer = file("unicode_indexer.bin"),
            voiceStyle = file("voice.bin"),
          ),
          numThreads = 4,
        ),
      ),
    ).also { engine = it }
    val started = System.currentTimeMillis()
    val config = GenerationConfig(sid = 6, speed = 1.1f, numSteps = 5, extra = mapOf("lang" to Locale.getDefault().language))
    return tts.generateWithConfig(sentence, config).also {
      Log.i("CloudroomCall", "voice: ${it.samples.size * 1000L / maxOf(1, it.sampleRate)} ms of speech in ${System.currentTimeMillis() - started} ms")
    }
  }

  /** The voice leaves long silence around each sentence: cut it, and pause for [PAUSE_MS] instead. */
  private fun withShortPause(samples: FloatArray, rate: Int): FloatArray {
    val first = samples.indexOfFirst { kotlin.math.abs(it) > 0.01f }
    if (first < 0) return FloatArray(0)
    val last = samples.indexOfLast { kotlin.math.abs(it) > 0.01f }
    val margin = rate * 40 / 1000
    val from = maxOf(0, first - margin)
    val to = minOf(samples.size, last + margin)
    Log.i("CloudroomCall", "voice: cut ${from * 1000L / rate} ms before and ${(samples.size - to) * 1000L / rate} ms after")
    return samples.copyOfRange(from, to) + FloatArray(rate * PAUSE_MS / 1000)
  }

  /** Blocks until said or [cancelled]. The next sentence is prepared while one plays. */
  fun speak(context: Context, text: String, attributes: AudioAttributes, cancelled: () -> Boolean) {
    val started = System.currentTimeMillis()
    // Written out first: "3. Mai" and "z. B." do not end a sentence.
    val sentences = speakable(text, Locale.getDefault().language).split(Regex("(?<=[.!?:])\\s+|\\n+")).filter { it.any(Char::isLetterOrDigit) }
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
        check(audio.sampleRate > 0 && audio.samples.isNotEmpty()) { "the voice could not say this" }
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
            Log.i("CloudroomCall", "voice starts after ${System.currentTimeMillis() - started} ms")
          }
        val samples = withShortPause(audio.samples, audio.sampleRate)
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

package dev.cloudroom.car

import android.content.Context
import android.os.Build
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

const val WHISPER = "whisper"

/** Whisper "small" on the phone. The model is downloaded only after the car setting is switched on. */
object Whisper {
  private const val BASE =
    "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small/resolve/8f3c18b358db4d1f2fc1eae49d75cd20989e4309/"

  private class Part(val name: String, val size: Long, val sha256: String?)

  private val parts = listOf(
    Part("small-encoder.int8.onnx", 112_442_483, "4cbe7b22fa9026b843b60a68640c747de05bafb1a11b57edc0e66c232d9f33a9"),
    Part("small-decoder.int8.onnx", 262_226_114, "acad50b5c782696e91b55914cc5ab4f756f1532f76e22aa6fc615f39fb69a8ee"),
    Part("small-tokens.txt", 816_730, null),
  )
  private val total = parts.sumOf { it.size }
  private val downloading = AtomicBoolean(false)
  @Volatile private var failed: String? = null
  private var recognizer: OfflineRecognizer? = null

  val supported = "arm64-v8a" in Build.SUPPORTED_ABIS

  private fun folder(context: Context) = File(context.filesDir, "whisper-small")

  private fun complete(context: Context) = parts.all { File(folder(context), it.name).length() == it.size }

  fun ready(context: Context) = supported && carSettings(context).getBoolean(WHISPER, false) && complete(context)

  fun state(context: Context) =
    "Whisper on=${carSettings(context).getBoolean(WHISPER, false)} model=${complete(context)} ${status(context)}"

  fun status(context: Context): String {
    val have = parts.sumOf { part ->
      val done = File(folder(context), part.name)
      if (done.exists()) done.length() else File(folder(context), part.name + ".part").length()
    }
    return when {
      complete(context) -> context.getString(R.string.car_model_ready)
      downloading.get() -> context.getString(R.string.car_model_loading, (have * 100 / total).toInt())
      failed != null -> context.getString(R.string.car_model_failed)
      else -> context.getString(R.string.car_model_size, (total / 1_000_000).toInt())
    }
  }

  fun download(context: Context) {
    if (!supported || complete(context) || !downloading.compareAndSet(false, true)) return
    failed = null
    kotlin.concurrent.thread {
      try {
        folder(context).mkdirs()
        Log.i("CloudroomCall", "Whisper download: ${state(context)}")
        for (part in parts) if (!fetch(context, part)) break
        Log.i("CloudroomCall", "Whisper download ended, model=${complete(context)}")
      } catch (error: Exception) {
        Log.w("CloudroomCall", "Whisper download failed", error)
        failed = error.message ?: "error"
      } finally {
        downloading.set(false)
      }
    }
  }

  /** Continues where an earlier attempt stopped. False when switched off meanwhile. */
  private fun fetch(context: Context, part: Part): Boolean {
    val done = File(folder(context), part.name)
    if (done.length() == part.size) return true
    val partial = File(folder(context), part.name + ".part")
    if (partial.length() < part.size) {
      val connection = URL(BASE + part.name).openConnection() as HttpURLConnection
      connection.connectTimeout = 20_000
      connection.readTimeout = 60_000
      if (partial.length() > 0) connection.setRequestProperty("Range", "bytes=${partial.length()}-")
      try {
        val resumed = connection.responseCode == 206
        check(resumed || connection.responseCode == 200) { "HTTP ${connection.responseCode}" }
        connection.inputStream.use { input ->
          FileOutputStream(partial, resumed).use { output ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
              if (!carSettings(context).getBoolean(WHISPER, false)) return false
              val read = input.read(buffer)
              if (read < 0) break
              output.write(buffer, 0, read)
            }
          }
        }
      } finally {
        connection.disconnect()
      }
    }
    check(partial.length() == part.size) { "incomplete ${part.name}" }
    if (part.sha256 != null) {
      val digest = MessageDigest.getInstance("SHA-256")
      partial.inputStream().use { input ->
        val buffer = ByteArray(1 shl 16)
        while (true) {
          val read = input.read(buffer)
          if (read < 0) break
          digest.update(buffer, 0, read)
        }
      }
      if (digest.digest().joinToString("") { "%02x".format(it) } != part.sha256) {
        partial.delete()
        error("wrong checksum ${part.name}")
      }
    }
    check(partial.renameTo(done)) { "cannot save ${part.name}" }
    return true
  }

  /** 16 bit mono. Loads the model on first use, which takes a few seconds. */
  @Synchronized
  fun transcribe(context: Context, pcm: ByteArray, rate: Int): String? {
    val started = System.currentTimeMillis()
    val engine = recognizer ?: OfflineRecognizer(
      config = OfflineRecognizerConfig(
        modelConfig = OfflineModelConfig(
          whisper = OfflineWhisperModelConfig(
            encoder = File(folder(context), parts[0].name).path,
            decoder = File(folder(context), parts[1].name).path,
            language = Locale.getDefault().language,
            task = "transcribe",
          ),
          tokens = File(folder(context), parts[2].name).path,
          numThreads = 4,
        ),
      ),
    ).also { recognizer = it }
    val samples = FloatArray(pcm.size / 2) {
      ((pcm[it * 2 + 1].toInt() shl 8) or (pcm[it * 2].toInt() and 0xff)) / 32768f
    }
    // Whisper hears at most 30 seconds at once.
    val text = (samples.indices step rate * 28).joinToString(" ") { start ->
      val stream = engine.createStream()
      try {
        stream.acceptWaveform(samples.copyOfRange(start, minOf(start + rate * 28, samples.size)), rate)
        engine.decode(stream)
        engine.getResult(stream).text.trim()
      } finally {
        stream.release()
      }
    }.trim()
    Log.i("CloudroomCall", "Whisper: ${samples.size / rate} s of audio in ${System.currentTimeMillis() - started} ms")
    return text.ifEmpty { null }
  }
}

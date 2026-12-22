package dev.cloudroom.car

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.io.File
import java.util.Locale

const val WHISPER = "whisper"

/** Whisper "small" on the phone. */
object Whisper : ModelDownload(
  WHISPER, "whisper-small",
  "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small/resolve/8f3c18b358db4d1f2fc1eae49d75cd20989e4309/",
  listOf(
    ModelDownload.Part("small-encoder.int8.onnx", 112_442_483, "4cbe7b22fa9026b843b60a68640c747de05bafb1a11b57edc0e66c232d9f33a9"),
    ModelDownload.Part("small-decoder.int8.onnx", 262_226_114, "acad50b5c782696e91b55914cc5ab4f756f1532f76e22aa6fc615f39fb69a8ee"),
    ModelDownload.Part("small-tokens.txt", 816_730, null),
  ),
) {
  private var recognizer: OfflineRecognizer? = null

  /** 16 bit mono. Loads the model on first use, which takes a few seconds. */
  @Synchronized
  fun transcribe(context: Context, pcm: ByteArray, rate: Int): String? {
    val started = System.currentTimeMillis()
    val engine = recognizer ?: OfflineRecognizer(
      config = OfflineRecognizerConfig(
        modelConfig = OfflineModelConfig(
          whisper = OfflineWhisperModelConfig(
            encoder = File(folder(context), "small-encoder.int8.onnx").path,
            decoder = File(folder(context), "small-decoder.int8.onnx").path,
            language = Locale.getDefault().language,
            task = "transcribe",
          ),
          tokens = File(folder(context), "small-tokens.txt").path,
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

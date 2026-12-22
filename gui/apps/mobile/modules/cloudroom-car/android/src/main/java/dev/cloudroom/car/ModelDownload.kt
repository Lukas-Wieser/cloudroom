package dev.cloudroom.car

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Model files for a speech engine on the phone, downloaded only after their car setting [key] is switched on.
 */
open class ModelDownload(private val key: String, private val name: String, private val base: String, private val parts: List<Part>) {
  class Part(val name: String, val size: Long, val sha256: String?)

  private val total = parts.sumOf { it.size }
  private val downloading = AtomicBoolean(false)
  @Volatile private var failed: String? = null

  val supported = "arm64-v8a" in Build.SUPPORTED_ABIS

  fun folder(context: Context) = File(context.filesDir, name)

  private fun complete(context: Context) = parts.all { File(folder(context), it.name).length() == it.size }

  fun enabled(context: Context) = carSettings(context).getBoolean(key, false)

  open fun ready(context: Context) = supported && enabled(context) && complete(context)

  fun state(context: Context) = "$name on=${enabled(context)} model=${complete(context)} ${status(context)}"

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
        Log.i("CloudroomCall", "download: ${state(context)}")
        for (part in parts) if (!fetch(context, part)) break
        Log.i("CloudroomCall", "download ended: ${state(context)}")
      } catch (error: Exception) {
        Log.w("CloudroomCall", "download of $name failed", error)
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
    partial.parentFile?.mkdirs()
    if (partial.length() < part.size) {
      val connection = URL(base + part.name).openConnection() as HttpURLConnection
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
              if (!enabled(context)) return false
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
}

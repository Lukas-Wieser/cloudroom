package dev.cloudroom.car

import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import android.webkit.CookieManager
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

/** For every blocking call below: never call them on the main thread. */
val io = Executors.newCachedThreadPool()

enum class Status(val label: Int, val icon: Int) {
  WAITING(R.string.car_status_waiting, R.drawable.car_waiting),
  ERROR(R.string.car_status_error, R.drawable.car_error),
  WORKING(R.string.car_status_working, R.drawable.car_working),
  READY(R.string.car_status_ready, R.drawable.car_ready),
}

data class CarThread(val id: String, val title: String, val status: Status, val attentionAt: Long, val projectId: String = "proj_personal")

/** A failure with a short text the car can show. [passing]: only the connection failed, the next try may work. */
class CarError(message: String, val passing: Boolean = false) : IOException(message)

/**
 * One request to the server the phone app shows, signed in with the WebView's own cookie. Opened from the car with the
 * phone app closed, the first connection can fail: reads are tried again for a few seconds, a POST never is.
 */
private fun request(context: Context, path: String, contentType: String? = null, body: ByteArray? = null, timeout: Int = 10_000): String {
  val giveUp = SystemClock.elapsedRealtime() + if (body == null) 8_000 else 0
  while (true) {
    try {
      return requestOnce(context, path, contentType, body, timeout)
    } catch (error: CarError) {
      throw error
    } catch (error: IOException) {
      Log.w("CloudroomCar", "request failed: ${error.javaClass.simpleName}: ${error.message}")
      // Interrupted: the screen was closed, nobody waits for the answer.
      val closed = error is InterruptedIOException && error !is SocketTimeoutException
      if (closed || SystemClock.elapsedRealtime() >= giveUp) throw CarError(context.getString(R.string.car_unreachable), passing = true)
      Thread.sleep(1_000)
    }
  }
}

private fun requestOnce(context: Context, path: String, contentType: String?, body: ByteArray?, timeout: Int): String {
  val info = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
  val origin = info.metaData?.getString("dev.cloudroom.APP_ORIGIN") ?: throw CarError(context.getString(R.string.car_no_origin))
  val cookie = CookieManager.getInstance().getCookie(origin) ?: throw CarError(context.getString(R.string.car_sign_in))
  val connection = URL("$origin/api/v1$path").openConnection() as HttpURLConnection
  try {
    // A signed-out phone is redirected to the website: never follow with the cookie.
    connection.instanceFollowRedirects = false
    connection.connectTimeout = 10_000
    connection.readTimeout = timeout
    connection.setRequestProperty("Cookie", cookie)
    connection.setRequestProperty("Accept", "application/json")
    if (body != null) {
      connection.requestMethod = "POST"
      connection.doOutput = true
      connection.setRequestProperty("Origin", origin)
      connection.setRequestProperty("Content-Type", contentType)
      connection.setFixedLengthStreamingMode(body.size)
      connection.outputStream.use { it.write(body) }
    }
    return when (val code = connection.responseCode) {
      in 200..299 -> connection.inputStream.bufferedReader().use { it.readText() }
      in 300..399, 401 -> throw CarError(context.getString(R.string.car_sign_in))
      else -> {
        // The server says why, e.g. which limit a 429 is about.
        val reason = runCatching { JSONObject(connection.errorStream.bufferedReader().use { it.readText() }).optString("message") }.getOrNull().orEmpty()
        Log.w("CloudroomCar", "HTTP $code for ${if (body == null) "GET" else "POST"} $path: $reason")
        throw CarError(context.getString(R.string.car_http_error, code) + if (reason.isEmpty()) "" else ": ${reason.take(120)}")
      }
    }
  } finally {
    connection.disconnect()
  }
}

/** The Director's thread, or null when the Director plugin is off or has no chat yet. */
fun loadDirector(context: Context): CarThread? = runCatching {
  val answer = request(context, "/plugins/director/rpc/get", "application/json", "null".toByteArray())
  val view = JSONObject(answer).getJSONObject("result")
  if (view.isNull("threadId")) null else CarThread(view.getString("threadId"), "Director", Status.READY, 0)
}.onFailure { Log.w("CloudroomCar", "no Director: ${it.message}") }.getOrNull()

/** [keep]: also list this thread when it is hidden, as the Director's is. */
fun loadThreads(context: Context, keep: String? = null): List<CarThread> {
  val list = JSONArray(request(context, "/threads?archived=false"))
  return (0 until list.length()).map { list.getJSONObject(it) }
    .filter { it.isNull("archivedAt") && it.isNull("deletedAt") && (it.optString("visibility") != "hidden" || it.optString("id") == keep) }
    .map {
      val display = it.optJSONObject("runtime")?.optString("displayStatus") ?: it.optString("status")
      val status = when {
        it.optBoolean("hasPendingInteraction") -> Status.WAITING
        display == "error" -> Status.ERROR
        display == "idle" -> Status.READY
        else -> Status.WORKING
      }
      CarThread(it.getString("id"), shortTitle(context, it), status, it.optLong("latestAttentionAt"), it.optString("projectId"))
    }
    .sortedWith(compareBy<CarThread> { it.status }.thenByDescending { it.attentionAt })
}

/** Project names by id. */
fun loadProjects(context: Context): Map<String, String> {
  val list = JSONArray(request(context, "/projects"))
  return (0 until list.length()).map { list.getJSONObject(it) }.associate { it.getString("id") to it.getString("name") }
}

/** Titles cut from a first prompt can be markup (`<wake …>`): a date says more than that. */
private fun shortTitle(context: Context, thread: JSONObject): String {
  val title = listOf("title", "titleFallback")
    .firstNotNullOfOrNull { key -> if (thread.isNull(key)) null else thread.optString(key).trim().ifEmpty { null } }
  if (title != null && !title.startsWith("<")) return title
  return "Thread " + SimpleDateFormat(context.getString(R.string.car_date), Locale.getDefault()).format(Date(thread.optLong("createdAt")))
}

/** The agent's last answer as plain text, or null when there is none yet. */
fun loadOutput(context: Context, threadId: String): String? {
  val result = JSONObject(request(context, "/threads/$threadId/output"))
  val text = listOf("partialOutput", "output", "error")
    .firstNotNullOfOrNull { key -> if (result.isNull(key)) null else result.optString(key).ifBlank { null } }
  return text?.let(::plainText)
}

private fun plainText(markdown: String) = markdown
  .replace(Regex("```[\\s\\S]*?```"), " (Code) ")
  .replace(Regex("\\[([^\\]]*)]\\([^)]*\\)"), "$1")
  .replace(Regex("[*_`#>|]+"), "")
  .replace(Regex("\\n{2,}"), "\n")
  .trim()

/** The server's own dictation, the one the app's microphone button uses. */
fun transcribe(context: Context, wav: ByteArray): String {
  val boundary = "cloudroom-${System.nanoTime()}"
  val body = ByteArrayOutputStream().apply {
    write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"voice.wav\"\r\nContent-Type: audio/wav\r\n\r\n".toByteArray())
    write(wav)
    write("\r\n--$boundary--\r\n".toByteArray())
  }.toByteArray()
  val answer = request(context, "/system/voice-transcription", "multipart/form-data; boundary=$boundary", body, 60_000)
  return JSONObject(answer).getString("text").trim()
}

fun sendMessage(context: Context, threadId: String, text: String) {
  val part = JSONObject().put("type", "text").put("text", text).put("mentions", JSONArray())
  val body = JSONObject().put("input", JSONArray().put(part)).put("mode", "auto")
  request(context, "/threads/$threadId/send", "application/json", body.toString().toByteArray(), 30_000)
}

/** Stops the agent's running turn, like the app's stop button. */
fun stopThread(context: Context, threadId: String) {
  request(context, "/threads/$threadId/stop", "application/json", "{}".toByteArray(), 30_000)
}

/** 16-bit mono PCM as a WAV file. */
fun wav(pcm: ByteArray, rate: Int): ByteArray {
  val header = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
  header.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVEfmt ".toByteArray())
  header.putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
  header.put("data".toByteArray()).putInt(pcm.size)
  return header.array() + pcm
}

/** A new thread in the personal project, started on the computer the other threads run on (else in the cloud). */
fun createThread(context: Context, text: String, projectId: String = "proj_personal") {
  val list = JSONArray(request(context, "/threads?archived=false"))
  val hostId = (0 until list.length()).map { list.getJSONObject(it) }
    .filter { it.optString("executionTarget") != "cloud" && !it.isNull("environmentHostId") }
    .maxByOrNull { it.optLong("createdAt") }?.getString("environmentHostId")
  // Another project runs where that project says.
  val environment = if (hostId == null || projectId != "proj_personal") JSONObject().put("type", "project-default")
  else JSONObject().put("type", "host").put("hostId", hostId).put("workspace", JSONObject().put("type", "personal"))
  val part = JSONObject().put("type", "text").put("text", text).put("mentions", JSONArray())
  val body = JSONObject().put("projectId", projectId).put("origin", "app")
    .put("input", JSONArray().put(part)).put("environment", environment)
  request(context, "/threads", "application/json", body.toString().toByteArray(), 60_000)
}

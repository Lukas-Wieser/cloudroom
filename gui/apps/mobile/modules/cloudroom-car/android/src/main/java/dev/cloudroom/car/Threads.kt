package dev.cloudroom.car

import android.content.Context
import android.content.pm.PackageManager
import android.webkit.CookieManager
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray

data class CarThread(val title: String, val status: String, val rank: Int, val attentionAt: Long)

sealed interface Threads {
  data class Loaded(val threads: List<CarThread>) : Threads
  data class Failed(val message: String) : Threads
}

/** The thread list the phone app shows, read with the WebView's own sign-in cookie. Blocking: never on the main thread. */
fun loadThreads(context: Context): Threads {
  return try {
    val info = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
    val origin = info.metaData?.getString("dev.cloudroom.APP_ORIGIN") ?: return Threads.Failed("App-Adresse fehlt")
    val cookie = CookieManager.getInstance().getCookie(origin) ?: return Threads.Failed(SIGN_IN)
    val connection = URL("$origin/api/v1/threads?archived=false").openConnection() as HttpURLConnection
    try {
      // A signed-out phone is redirected to the website: never follow with the cookie.
      connection.instanceFollowRedirects = false
      connection.connectTimeout = 10_000
      connection.readTimeout = 10_000
      connection.setRequestProperty("Cookie", cookie)
      connection.setRequestProperty("Accept", "application/json")
      when (val code = connection.responseCode) {
        200 -> Threads.Loaded(parse(connection.inputStream.bufferedReader().use { it.readText() }))
        in 300..399, 401, 403 -> Threads.Failed(SIGN_IN)
        else -> Threads.Failed("Cloudroom nicht erreichbar (HTTP $code)")
      }
    } finally {
      connection.disconnect()
    }
  } catch (error: Exception) {
    Threads.Failed("Cloudroom nicht erreichbar")
  }
}

private const val SIGN_IN = "Bitte Cloudroom am Handy öffnen und anmelden"

private fun parse(body: String): List<CarThread> {
  val list = JSONArray(body)
  return (0 until list.length()).map { list.getJSONObject(it) }
    .filter { it.isNull("archivedAt") && it.isNull("deletedAt") && it.optString("visibility") != "hidden" }
    .map {
      val waiting = it.optBoolean("hasPendingInteraction")
      val display = it.optJSONObject("runtime")?.optString("displayStatus") ?: it.optString("status")
      val (status, rank) = when {
        waiting -> "Wartet auf dich" to 0
        display == "error" -> "Fehler" to 1
        display == "active" -> "Arbeitet" to 2
        display == "idle" -> "Bereit" to 3
        else -> display to 3
      }
      val title = listOf("title", "titleFallback").firstNotNullOfOrNull { key ->
        if (it.isNull(key)) null else it.optString(key).ifBlank { null }
      } ?: "Ohne Titel"
      CarThread(title, status, rank, it.optLong("latestAttentionAt"))
    }
    .sortedWith(compareBy<CarThread> { it.rank }.thenByDescending { it.attentionAt })
}

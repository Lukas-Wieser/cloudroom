package dev.cloudroom.car

import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.SystemClock
import android.support.v4.media.MediaBrowserCompat.MediaItem
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.media.MediaBrowserServiceCompat
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Cloudroom as a "media app", the only way into the card beside navigation: a thread is a track. Play reads the
 * agent's last answer aloud, next and previous switch threads, and getString(R.string.car_stop_agent) (pressed twice) stops it.
 * Spoken replies need the car's microphone, which only the full screen car app gets.
 */
class CloudroomMediaService : MediaBrowserServiceCompat() {
  private lateinit var session: MediaSessionCompat
  private lateinit var speaker: Speaker
  private var poller: ScheduledExecutorService? = null
  private var threads = emptyList<CarThread>()
  private var currentId: String? = null
  private var failure: String? = null
  private var speaking = false
  /** Counts presses of play: an answer that arrives after a newer press or a pause is not read. */
  private var request = 0
  private var stopArmedUntil = 0L

  private val current get() = threads.firstOrNull { it.id == currentId } ?: threads.firstOrNull()
  private val settings by lazy { carSettings(this) }
  private val main by lazy { ContextCompat.getMainExecutor(this) }
  // The car settings switch the layout too: the car has to load the list again. Kept in a field, as
  // SharedPreferences holds its listeners weakly.
  private val layoutChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
    if (key == AS_LIST) notifyChildrenChanged("threads")
  }

  override fun onCreate() {
    super.onCreate()
    settings.registerOnSharedPreferenceChangeListener(layoutChanged)
    speaker = Speaker(this) { main.execute { speaking = false; publish() } }
    session = MediaSessionCompat(this, "Cloudroom")
    session.setCallback(callback)
    sessionToken = session.sessionToken
    session.isActive = true
    publish()
    poller = Executors.newSingleThreadScheduledExecutor().also {
      it.scheduleWithFixedDelay({ refresh() }, 0, 10, TimeUnit.SECONDS)
    }
  }

  override fun onDestroy() {
    settings.unregisterOnSharedPreferenceChangeListener(layoutChanged)
    poller?.shutdownNow()
    speaker.close()
    session.release()
    super.onDestroy()
  }

  // Thread titles are private: only this app and Android Auto may browse them.
  override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot? =
    if (clientPackageName == packageName || clientPackageName == "com.google.android.projection.gearhead") BrowserRoot("threads", TILES) else null

  override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaItem>>) {
    result.detach()
    io.execute {
      val loaded = runCatching { loadThreads(applicationContext) }.getOrNull()
      val director = loaded?.let { loadDirector(applicationContext) }
      main.execute {
        result.sendResult(
          loaded?.let { threads ->
            val list = settings.getBoolean(AS_LIST, false)
            fun item(id: String, title: String, icon: Int, subtitle: String? = null) = MediaItem(
              MediaDescriptionCompat.Builder()
                .setMediaId(id).setTitle(title).setSubtitle(subtitle).setIconBitmap(bitmap(icon, if (list) 0 else TILE_INSET))
                // Each item says how it wants to be shown, so switching needs no new connection (1 = list, 2 = grid).
                .setExtras(Bundle().apply { putInt("android.media.browse.CONTENT_STYLE_SINGLE_ITEM_HINT", if (list) 1 else 2) })
                .build(),
              MediaItem.FLAG_PLAYABLE,
            )
            listOfNotNull(
              director?.let { item(DIRECTOR, getString(R.string.car_call_director), R.drawable.car_director) },
              item(NEW_THREAD, getString(R.string.car_new_thread), R.drawable.car_new),
              item(LAYOUT, getString(if (list) R.string.car_as_tiles else R.string.car_as_list), R.drawable.car_layout),
            ) + threads.map { item(it.id, it.title, it.status.icon, getString(it.status.label)) }
          }.orEmpty().toMutableList(),
        )
      }
    }
  }

  private fun refresh() {
    val result = runCatching { loadThreads(applicationContext) }
    main.execute {
      val next = result.getOrNull() ?: emptyList()
      val error = result.exceptionOrNull()?.let { (it as? CarError)?.message ?: getString(R.string.car_unreadable) }
      if (next == threads && error == failure) return@execute
      // A thread that finished or now asks for something becomes a message.
      val before = threads.associate { it.id to it.status }
      next.filter { before[it.id] != null && before[it.id] != it.status && it.status != Status.WORKING }
        .forEach { done -> io.execute { notifyAnswer(applicationContext, done) } }
      val listChanged = next.map { it.id to it.status } != threads.map { it.id to it.status }
      // Keep showing the same thread while the list reorders around it.
      currentId = currentId ?: next.firstOrNull()?.id
      threads = next
      failure = error
      publish()
      if (listChanged) notifyChildrenChanged("threads")
      showWidgets(this, next, error)
    }
  }

  private fun publish() {
    val thread = current
    val metadata = MediaMetadataCompat.Builder()
      .putString(MediaMetadataCompat.METADATA_KEY_TITLE, thread?.title ?: "Cloudroom")
      .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, thread?.status?.let { getString(it.label) } ?: failure ?: getString(R.string.car_no_threads))
    if (thread != null) metadata.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, bitmap(thread.status.icon))
    session.setMetadata(metadata.build())

    val state = PlaybackStateCompat.Builder()
      .setActions(
        PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or PlaybackStateCompat.ACTION_PLAY_PAUSE or
          PlaybackStateCompat.ACTION_SKIP_TO_NEXT or PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
          PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID,
      )
      .setState(if (speaking) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1f)
    if (thread != null) state.addCustomAction("call", getString(R.string.car_call_director), R.drawable.car_call)
    if (thread?.status == Status.WORKING) state.addCustomAction("stop", getString(R.string.car_stop_agent), R.drawable.car_stop)
    session.setPlaybackState(state.build())
  }

  private fun bitmap(drawable: Int, inset: Int = 0): Bitmap {
    val image = ContextCompat.getDrawable(this, drawable)!!
    val bitmap = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
    image.setBounds(inset, inset, 256 - inset, 256 - inset)
    image.draw(Canvas(bitmap))
    return bitmap
  }

  private fun readAloud() {
    val thread = current ?: return speaker.say(failure ?: getString(R.string.car_no_threads))
    val press = ++request
    speaking = true
    publish()
    io.execute {
      val result = runCatching { loadOutput(applicationContext, thread.id) }
      main.execute {
        if (press != request) return@execute
        val output = result.getOrNull()
        val answer = output?.take(600)
          ?: (result.exceptionOrNull() as? CarError)?.message ?: getString(R.string.car_no_answer)
        speaker.say("${thread.title}. ${getString(thread.status.label)}. $answer") {
          if (output != null) ReadAloud.done(applicationContext, thread.id, output)
        }
      }
    }
  }

  private fun quiet() {
    request++
    speaker.stop()
    speaking = false
  }

  private fun move(step: Int) {
    if (threads.isEmpty()) return
    quiet()
    val index = threads.indexOfFirst { it.id == current?.id }
    currentId = threads[(index + step + threads.size) % threads.size].id
    stopArmedUntil = 0
    publish()
  }

  private fun stopAgent() {
    val thread = current ?: return
    // A knob slips easily: the first press only asks.
    if (SystemClock.elapsedRealtime() > stopArmedUntil) {
      stopArmedUntil = SystemClock.elapsedRealtime() + 6_000
      speaker.say(getString(R.string.car_stop_again))
      return
    }
    stopArmedUntil = 0
    io.execute {
      val result = runCatching { stopThread(applicationContext, thread.id) }
      main.execute {
        val text = if (result.isSuccess) getString(R.string.car_stopped) else (result.exceptionOrNull() as? CarError)?.message ?: getString(R.string.car_not_stopped)
        speaker.say(text)
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
      }
      if (result.isSuccess) refresh()
    }
  }

  /** The handset button talks to the Director; without one, to the thread on the card. */
  private fun callDirector() {
    quiet()
    publish()
    val press = request
    io.execute {
      val director = loadDirector(applicationContext)
      main.execute {
        val thread = director ?: current
        if (press == request && thread != null) CallService.start(this, thread)
      }
    }
  }

  private val callback = object : MediaSessionCompat.Callback() {
    override fun onPlay() = readAloud()
    override fun onPause() {
      quiet()
      publish()
    }
    override fun onStop() = onPause()
    override fun onSkipToNext() = move(1)
    override fun onSkipToPrevious() = move(-1)
    override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
      if (mediaId == LAYOUT) {
        settings.edit().putBoolean(AS_LIST, !settings.getBoolean(AS_LIST, false)).apply()
        publish()
        return notifyChildrenChanged("threads")
      }
      quiet()
      if (mediaId == DIRECTOR) return callDirector()
      if (mediaId == NEW_THREAD) {
        publish()
        return CallService.start(this@CloudroomMediaService, CarThread(NEW_THREAD, getString(R.string.car_new_thread), Status.READY, 0))
      }
      currentId = mediaId
      readAloud()
    }
    override fun onCustomAction(action: String?, extras: Bundle?) {
      if (action == "stop") stopAgent()
      if (action == "call") callDirector()
    }
  }

  private companion object {
    /** Android Auto fixes the tile size; a margin inside the 256 px picture makes the symbol smaller. */
    const val TILE_INSET = 56
    const val DIRECTOR = "director"
    const val LAYOUT = "layout"

    /** Some cars show this service's own list instead of the car app: ask for big tiles there too (2 = grid). */
    val TILES = Bundle().apply {
      putBoolean("android.media.browse.CONTENT_STYLE_SUPPORTED", true)
      putInt("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT", 2)
      putInt("android.media.browse.CONTENT_STYLE_BROWSABLE_HINT", 2)
    }
  }
}

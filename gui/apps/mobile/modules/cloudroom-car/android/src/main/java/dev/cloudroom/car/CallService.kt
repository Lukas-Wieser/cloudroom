package dev.cloudroom.car

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.IBinder
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telecom.DisconnectCause
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallsManager
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The thread id of a call that starts a new thread. */
const val NEW_THREAD = "new"

// What is said in a call, in either language.
private val YES_WORDS = Regex("^\\W*(ja|senden|sende|yes|yeah|send)\\b")
private val NO_WORDS = Regex("\\b(nicht|not|don't)\\b")
private val HANG_UP_WORDS = Regex("auflegen|hang up")

/**
 * A "phone call" with one thread: the agent's last answer is spoken, you answer by voice, it is read back, and only
 * after "ja" it is sent; then the call waits for the agent's reply. Say "auflegen" or hang up to end.
 */
@SuppressLint("NewApi", "MissingPermission")
class CallService : Service() {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
  private var call: Job? = null
  private var tts: TextToSpeech? = null

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent?.action == HANG_UP) {
      end()
      return START_NOT_STICKY
    }
    val id = intent?.getStringExtra(ID)
    val title = intent?.getStringExtra(TITLE) ?: "Cloudroom"
    foreground(title)
    if (id == null) end() else if (call == null) call = scope.launch { phone(id, title) }
    return START_NOT_STICKY
  }

  override fun onDestroy() {
    scope.cancel()
    tts?.shutdown()
    onEnd?.invoke()
  }

  private fun end() {
    call?.cancel()
    stopSelf()
  }

  private fun foreground(title: String) {
    getSystemService(NotificationManager::class.java)
      .createNotificationChannel(NotificationChannel("call", getString(R.string.car_call_channel), NotificationManager.IMPORTANCE_DEFAULT))
    val hangUp = PendingIntent.getService(this, 0, Intent(this, CallService::class.java).setAction(HANG_UP), PendingIntent.FLAG_IMMUTABLE)
    val builder = Notification.Builder(this, "call").setSmallIcon(R.drawable.car_working).setContentTitle(title)
    if (android.os.Build.VERSION.SDK_INT >= 31) {
      builder.setStyle(Notification.CallStyle.forOngoingCall(Person.Builder().setName(title).setImportant(true).build(), hangUp))
    }
    val phoneCall = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
    try {
      startForeground(1, builder.build(), phoneCall or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
    } catch (error: SecurityException) {
      // Android refuses the microphone type when started from the background; the call type still runs.
      startForeground(1, builder.build(), phoneCall)
    }
  }

  private suspend fun phone(id: String, title: String) {
    try {
      val calls = CallsManager(this)
      calls.registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE)
      val attributes = CallAttributesCompat(title, Uri.parse("cloudroom:$id"), CallAttributesCompat.DIRECTION_OUTGOING)
      calls.addCall(attributes, onAnswer = {}, onDisconnect = { end() }, onSetActive = {}, onSetInactive = { end() }) {
        launch {
          setActive()
          try {
            converse(id, title)
          } finally {
            withContext(kotlinx.coroutines.NonCancellable) { disconnect(DisconnectCause(DisconnectCause.LOCAL)) }
            stopSelf()
          }
        }
      }
    } catch (error: Exception) {
      android.util.Log.w("CloudroomCall", "call failed", error)
      stopSelf()
    }
  }

  private suspend fun CoroutineScope.converse(id: String, title: String) {
    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
      return say(getString(R.string.car_call_allow_mic))
    }
    val isNew = id == NEW_THREAD
    var silent = 0
    var answer = if (isNew) null else runCatching { io { loadOutput(applicationContext, id) } }.getOrNull()
    say(if (isNew) getString(R.string.car_call_new) else getString(R.string.car_call_open, title, answer?.take(400) ?: (getString(R.string.car_no_answer) + ".")))
    while (silent < 2) {
      ensureActive()
      val heard = listen()
      if (heard == null) {
        silent++
        if (silent < 2) say(getString(R.string.car_call_silence))
        continue
      }
      silent = 0
      if (HANG_UP_WORDS.containsMatchIn(heard.lowercase())) break
      say(getString(R.string.car_call_confirm, heard))
      val yes = listen()?.lowercase().orEmpty()
      if (!YES_WORDS.containsMatchIn(yes) || NO_WORDS.containsMatchIn(yes)) {
        say(getString(R.string.car_call_not_sent))
        continue
      }
      try {
        io { if (isNew) createThread(applicationContext, heard) else sendMessage(applicationContext, id, heard) }
      } catch (error: CarError) {
        say(error.message ?: getString(R.string.car_not_sent))
        continue
      }
      if (isNew) {
        say(getString(R.string.car_call_started))
        break
      }
      say(getString(R.string.car_call_waiting))
      answer = awaitAnswer(id, answer)
      say(answer?.take(600)?.let { getString(R.string.car_call_more, it) } ?: getString(R.string.car_call_busy))
      if (answer == null) break
    }
    say(getString(R.string.car_call_bye))
  }

  /** The reply once the thread has stopped working, or null after three minutes. */
  private suspend fun awaitAnswer(id: String, before: String?): String? = withTimeoutOrNull(180_000) {
    var result: String? = null
    while (result == null) {
      delay(4_000)
      val status = runCatching { io { loadThreads(applicationContext, id) } }.getOrNull()?.firstOrNull { it.id == id }?.status
      if (status != null && status != Status.WORKING) {
        val output = runCatching { io { loadOutput(applicationContext, id) } }.getOrNull()
        if (output != before || status == Status.WAITING) result = output
      }
    }
    result
  }

  private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

  private suspend fun say(text: String) {
    val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    if (NaturalVoice.ready(applicationContext)) {
      try {
        // Hanging up cancels this coroutine, which stops the voice.
        kotlinx.coroutines.coroutineScope {
          val job = coroutineContext[kotlinx.coroutines.Job]!!
          withContext(Dispatchers.IO) { NaturalVoice.speak(applicationContext, text, attributes) { !job.isActive } }
        }
        return
      } catch (error: kotlin.coroutines.cancellation.CancellationException) {
        throw error
      } catch (error: Throwable) {
        android.util.Log.w("CloudroomCall", "natural voice failed", error)
      }
    }
    val voice = tts ?: suspendCancellableCoroutine { done ->
      var created: TextToSpeech? = null
      created = TextToSpeech(applicationContext) { if (done.isActive) done.resume(created!!) }
    }.also { tts = it }
    voice.language = Locale.getDefault()
    voice.setAudioAttributes(attributes)
    try {
      suspendCancellableCoroutine<Unit> { done ->
        voice.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
          override fun onStart(utterance: String?) {}
          override fun onDone(utterance: String?) { if (done.isActive) done.resume(Unit) }
          @Deprecated("Deprecated in Java")
          override fun onError(utterance: String?) { if (done.isActive) done.resume(Unit) }
        })
        if (voice.speak(text, TextToSpeech.QUEUE_FLUSH, null, "call") != TextToSpeech.SUCCESS) done.resume(Unit)
      }
    } catch (error: kotlin.coroutines.cancellation.CancellationException) {
      voice.stop()
      throw error
    }
  }

  /** One sentence from the call's microphone: ends after 1.5 s of quiet; null when nothing was said within 8 s. */
  private suspend fun listen(): String? {
    val heard = withContext(Dispatchers.IO) {
      val rate = 16_000
      val size = maxOf(AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 3200)
      val record = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size)
      val pcm = ByteArrayOutputStream()
      var spoke = false
      try {
        record.startRecording()
        val samples = ShortArray(1600)
        var quiet = 0
        var total = 0
        while (total < rate * 30 && !(spoke && quiet > rate * 3 / 2) && !(!spoke && total > rate * 8)) {
          ensureActive()
          val read = record.read(samples, 0, samples.size)
          if (read <= 0) break
          total += read
          var sum = 0L
          for (i in 0 until read) {
            sum += abs(samples[i].toInt())
            pcm.write(samples[i].toInt() and 0xff)
            pcm.write(samples[i].toInt() shr 8)
          }
          if (sum / read > 700) { spoke = true; quiet = 0 } else quiet += read
        }
      } finally {
        record.release()
      }
      if (spoke) pcm.toByteArray() to rate else null
    } ?: return null
    val (samples, rate) = heard
    return runCatching { understand(applicationContext, samples, rate) }.getOrNull()
  }

  companion object {
    private const val ID = "id"
    private const val TITLE = "title"
    private const val HANG_UP = "dev.cloudroom.car.HANG_UP"

    /** Set by the car's call screen, to close it when the call is over. Main thread only. */
    var onEnd: (() -> Unit)? = null

    fun hangUp(context: Context) {
      context.startService(Intent(context, CallService::class.java).setAction(HANG_UP))
    }

    fun start(context: Context, thread: CarThread) {
      context.startForegroundService(Intent(context, CallService::class.java).putExtra(ID, thread.id).putExtra(TITLE, thread.title))
    }
  }
}

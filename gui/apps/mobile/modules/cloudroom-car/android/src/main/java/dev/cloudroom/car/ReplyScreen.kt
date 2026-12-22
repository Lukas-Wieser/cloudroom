package dev.cloudroom.car

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.media.CarAudioRecord
import androidx.car.app.model.Action
import androidx.car.app.model.Header
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Template
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlinx.coroutines.runBlocking

/**
 * Records a reply with the car's microphone, shows what was understood, and sends it only after carContext.getString(R.string.car_send).
 * The car allows five screens per task, so there is no "again" button: going back and replying does the same.
 */
/** With no `thread`, what is said starts a new one. */
class ReplyScreen(carContext: CarContext, private val thread: CarThread?, private val projectId: String = "proj_personal") : Screen(carContext), DefaultLifecycleObserver {
  private enum class Step { PERMISSION, RECORDING, TRANSCRIBING, CONFIRM, FAILED }

  private var step = Step.PERMISSION
  private var text = ""
  private var sending = false
  @Volatile private var finished = false
  @Volatile private var cancelled = false

  init {
    lifecycle.addObserver(this)
    when {
      carContext.carAppApiLevel < 5 -> fail(carContext.getString(R.string.car_no_recording))
      carContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> record()
      else -> carContext.requestPermissions(listOf(Manifest.permission.RECORD_AUDIO)) { granted, _ ->
        if (granted.isNotEmpty()) record() else fail(carContext.getString(R.string.car_mic_denied))
        invalidate()
      }
    }
  }

  override fun onStop(owner: LifecycleOwner) {
    // A recording never goes on unseen.
    if (step == Step.RECORDING) cancelled = true
  }

  private fun fail(message: String) {
    step = Step.FAILED
    text = message
  }

  private fun onMain(block: () -> Unit) = ContextCompat.getMainExecutor(carContext).execute {
    block()
    invalidate()
  }

  @Suppress("NewApi", "MissingPermission")
  private fun record() {
    step = Step.RECORDING
    io.execute {
      try {
        val audio = carContext.getSystemService(AudioManager::class.java)
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
          .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
          .setOnAudioFocusChangeListener { if (it == AudioManager.AUDIOFOCUS_LOSS) cancelled = true }
          .build()
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) throw CarError(carContext.getString(R.string.car_mic_busy))
        val pcm = ByteArrayOutputStream()
        val record = CarAudioRecord.create(carContext)
        try {
          record.startRecording()
          capture(record, pcm)
        } finally {
          record.stopRecording()
          audio.abandonAudioFocusRequest(focus)
        }
        if (cancelled) return@execute onMain { fail(carContext.getString(R.string.car_cancelled)) }
        onMain { step = Step.TRANSCRIBING }
        val context = carContext.applicationContext
        val samples = pcm.toByteArray()
        val rate = CarAudioRecord.AUDIO_CONTENT_SAMPLING_RATE
        val heard = runBlocking { understand(context, samples, rate) }
        onMain {
          if (heard == null) fail(carContext.getString(R.string.car_nothing_heard)) else { step = Step.CONFIRM; text = heard }
        }
      } catch (error: Exception) {
        onMain { fail((error as? CarError)?.message ?: carContext.getString(R.string.car_record_failed)) }
      }
    }
  }

  /** Until carContext.getString(R.string.car_done), two seconds of quiet after speech, the car closing the microphone, or one minute. */
  private fun capture(record: CarAudioRecord, pcm: ByteArrayOutputStream) {
    val buffer = ByteArray(CarAudioRecord.AUDIO_CONTENT_BUFFER_SIZE)
    val bytesPerSecond = CarAudioRecord.AUDIO_CONTENT_SAMPLING_RATE * 2
    var spoke = false
    var quiet = 0
    while (!finished && !cancelled && pcm.size() < bytesPerSecond * 60) {
      val length = record.read(buffer, 0, buffer.size)
      if (length < 0) break
      pcm.write(buffer, 0, length)
      val samples = ByteBuffer.wrap(buffer, 0, length).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
      var sum = 0L
      for (i in 0 until samples.limit()) sum += abs(samples.get(i).toInt())
      if (samples.limit() > 0 && sum / samples.limit() > 700) { spoke = true; quiet = 0 } else quiet += length
      if (spoke && quiet > bytesPerSecond * 2) break
    }
  }


  private fun send() {
    if (sending) return
    sending = true
    io.execute {
      val result = runCatching { if (thread == null) createThread(carContext.applicationContext, text, projectId) else sendMessage(carContext.applicationContext, thread.id, text) }
      ContextCompat.getMainExecutor(carContext).execute {
        val error = result.exceptionOrNull()
        if (error == null) {
          CarToast.makeText(carContext, carContext.getString(R.string.car_sent), CarToast.LENGTH_SHORT).show()
          setResult(true)
          screenManager.pop()
        } else {
          sending = false
          CarToast.makeText(carContext, (error as? CarError)?.message ?: carContext.getString(R.string.car_not_sent), CarToast.LENGTH_LONG).show()
        }
      }
    }
  }

  override fun onGetTemplate(): Template {
    val header = Header.Builder().setTitle(thread?.title ?: carContext.getString(R.string.car_new_thread)).setStartHeaderAction(Action.BACK).build()
    val message = when (step) {
      Step.PERMISSION -> carContext.getString(R.string.car_allow_mic)
      Step.RECORDING -> carContext.getString(R.string.car_listening)
      Step.TRANSCRIBING -> carContext.getString(R.string.car_transcribing)
      Step.CONFIRM -> "„$text“"
      Step.FAILED -> text
    }
    val template = MessageTemplate.Builder(message).setHeader(header)
    when (step) {
      Step.TRANSCRIBING -> template.setLoading(true)
      Step.RECORDING -> template.addAction(Action.Builder().setTitle(carContext.getString(R.string.car_done)).setOnClickListener { finished = true }.build())
      Step.CONFIRM -> {
        template.addAction(Action.Builder().setTitle(carContext.getString(R.string.car_send)).setOnClickListener { send() }.build())
        template.addAction(Action.Builder().setTitle(carContext.getString(R.string.car_discard)).setOnClickListener { screenManager.pop() }.build())
      }
      else -> {}
    }
    return template.build()
  }
}

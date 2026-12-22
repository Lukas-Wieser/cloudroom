package dev.cloudroom.car

import android.os.Handler
import android.os.Looper
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.Header
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Template
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

/**
 * One thread: the agent's last answer, a reply, a call, and reading it aloud. The reply is heard by the app itself,
 * not by the car's assistant.
 */
class ThreadScreen(carContext: CarContext, private val thread: CarThread) : Screen(carContext), DefaultLifecycleObserver {
  private var body: String? = null
  private var status = thread.status
  private var speaker: Speaker? = null
  private var visible = false
  private var loading = false
  /** Set once a reply went out: what was shown before it, until the agent has answered. */
  private var waitingSince: String? = null
  private val main = Handler(Looper.getMainLooper())
  private val refresh = Runnable { load() }

  init {
    lifecycle.addObserver(this)
  }

  override fun onStart(owner: LifecycleOwner) {
    visible = true
    load()
  }

  override fun onStop(owner: LifecycleOwner) {
    visible = false
    main.removeCallbacks(refresh)
    speaker?.stop()
  }

  override fun onDestroy(owner: LifecycleOwner) {
    speaker?.close()
  }

  /** Every few seconds while on screen. A new answer to a reply is read aloud. */
  private fun load() {
    if (loading) return
    loading = true
    val context = carContext.applicationContext
    io.execute {
      val now = runCatching { loadThreads(context, thread.id).firstOrNull { it.id == thread.id }?.status }.getOrNull()
      val result = runCatching { loadOutput(context, thread.id) }
      ContextCompat.getMainExecutor(carContext).execute {
        loading = false
        val text = result.getOrNull()?.take(500)
          ?: (result.exceptionOrNull() as? CarError)?.message ?: carContext.getString(R.string.car_no_answer)
        if (now != null) status = now
        val before = waitingSince
        // Right after sending, the thread may not count as working yet: the answer has to differ too.
        val answered = before != null && result.isSuccess && now != null && now != Status.WORKING &&
          (text != before || now == Status.WAITING)
        if (answered) waitingSince = null
        if (waitingSince == null && (text != body || answered)) {
          body = text
          invalidate()
          if (answered && visible) say(text)
        }
        main.removeCallbacks(refresh)
        if (visible) main.postDelayed(refresh, 4_000)
      }
    }
  }

  private fun say(text: String) {
    (speaker ?: Speaker(carContext.applicationContext).also { speaker = it }).say(text) {
      ReadAloud.done(carContext.applicationContext, thread.id, text)
    }
  }

  override fun onGetTemplate(): Template {
    val header = Header.Builder().setTitle(thread.title).setStartHeaderAction(Action.BACK)
    val text = body
    // A loading screen until the answer: what follows it does not count against the car's limit of screens.
    if (text == null || waitingSince != null) {
      val waiting = if (waitingSince == null) thread.status.label else R.string.car_waiting_answer
      return MessageTemplate.Builder(carContext.getString(waiting)).setHeader(header.build()).setLoading(true).build()
    }
    header.addEndHeaderAction(
      Action.Builder().setIcon(carContext.icon(R.drawable.car_play)).setOnClickListener {
        say(text)
      }.build(),
    )
    return MessageTemplate.Builder(text)
      .setHeader(header.build())
      .addAction(
        Action.Builder().setTitle(carContext.getString(R.string.car_reply)).setOnClickListener {
          speaker?.stop()
          screenManager.pushForResult(ReplyScreen(carContext, thread)) { sent -> if (sent == true) waitingSince = text }
        }.build(),
      )
      .addAction(
        Action.Builder().setTitle(carContext.getString(R.string.car_call_action)).setIcon(carContext.icon(R.drawable.car_call)).setOnClickListener {
          speaker?.stop()
          CallService.start(carContext, thread)
          screenManager.push(CallScreen(carContext, thread.title))
        }.build(),
      )
      .build()
  }
}

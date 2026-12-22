package dev.cloudroom.car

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
  private var speaker: Speaker? = null

  init {
    lifecycle.addObserver(this)
  }

  /** Also after a reply, so that its answer shows up here. */
  override fun onStart(owner: LifecycleOwner) {
    io.execute {
      val result = runCatching { loadOutput(carContext.applicationContext, thread.id) }
      ContextCompat.getMainExecutor(carContext).execute {
        body = result.getOrNull()?.take(500) ?: (result.exceptionOrNull() as? CarError)?.message ?: carContext.getString(R.string.car_no_answer)
        invalidate()
      }
    }
  }

  override fun onStop(owner: LifecycleOwner) {
    speaker?.stop()
  }

  override fun onDestroy(owner: LifecycleOwner) {
    speaker?.close()
  }

  override fun onGetTemplate(): Template {
    val header = Header.Builder().setTitle(thread.title).setStartHeaderAction(Action.BACK)
    val text = body ?: return MessageTemplate.Builder(carContext.getString(thread.status.label)).setHeader(header.build()).setLoading(true).build()
    header.addEndHeaderAction(
      Action.Builder().setIcon(carContext.icon(R.drawable.car_play)).setOnClickListener {
        (speaker ?: Speaker(carContext.applicationContext).also { speaker = it }).say(text)
      }.build(),
    )
    return MessageTemplate.Builder(text)
      .setHeader(header.build())
      .addAction(
        Action.Builder().setTitle(carContext.getString(R.string.car_reply)).setOnClickListener {
          speaker?.stop()
          screenManager.push(ReplyScreen(carContext, thread))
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

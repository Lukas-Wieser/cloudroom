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

/** One thread: the start of the agent's last answer, read aloud on demand, and a spoken reply. */
class ThreadScreen(carContext: CarContext, private val thread: CarThread) : Screen(carContext), DefaultLifecycleObserver {
  private val speaker = Speaker(carContext)
  private var loading = true
  private var answer: String? = null
  private var message = "Noch keine Antwort"

  init {
    lifecycle.addObserver(this)
    io.execute {
      val result = runCatching { loadOutput(carContext.applicationContext, thread.id) }
      ContextCompat.getMainExecutor(carContext).execute {
        loading = false
        answer = result.getOrNull()
        message = answer?.let { if (it.length > 240) it.take(240) + "…" else it }
          ?: (result.exceptionOrNull() as? CarError)?.message ?: message
        invalidate()
      }
    }
  }

  override fun onStop(owner: LifecycleOwner) = speaker.stop()

  override fun onDestroy(owner: LifecycleOwner) = speaker.close()

  override fun onGetTemplate(): Template {
    val header = Header.Builder().setTitle(thread.title).setStartHeaderAction(Action.BACK).build()
    if (loading) return MessageTemplate.Builder("Lädt").setHeader(header).setLoading(true).build()
    val template = MessageTemplate.Builder(message).setHeader(header).setIcon(carContext.icon(thread.status.icon))
    template.addAction(
      Action.Builder().setTitle("Anrufen").setOnClickListener {
        speaker.stop()
        CallService.start(carContext, thread)
        screenManager.push(CallScreen(carContext, thread.title))
      }.build(),
    )
    template.addAction(
      Action.Builder().setTitle("Antworten").setOnClickListener {
        speaker.stop()
        screenManager.push(ReplyScreen(carContext, thread))
      }.build(),
    )
    return template.build()
  }
}

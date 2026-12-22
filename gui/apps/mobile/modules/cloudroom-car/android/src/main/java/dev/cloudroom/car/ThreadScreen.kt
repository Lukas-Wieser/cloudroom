package dev.cloudroom.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.CarColor
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Template
import androidx.core.content.ContextCompat

/** One thread: the agent's last answer, read aloud or answered by the car's assistant, and a call. */
class ThreadScreen(carContext: CarContext, private val thread: CarThread) : Screen(carContext) {
  private var body: String? = null

  init {
    io.execute {
      val result = runCatching { loadOutput(carContext.applicationContext, thread.id) }
      ContextCompat.getMainExecutor(carContext).execute {
        body = result.getOrNull()?.take(500) ?: (result.exceptionOrNull() as? CarError)?.message ?: "Noch keine Antwort"
        invalidate()
      }
    }
  }

  override fun onGetTemplate(): Template {
    val header = Header.Builder().setTitle(thread.title).setStartHeaderAction(Action.BACK).build()
    val text = body ?: return ListTemplate.Builder().setHeader(header).setLoading(true).build()
    val context = carContext.applicationContext
    val call = Action.Builder().setIcon(carContext.icon(R.drawable.car_call)).setOnClickListener {
      CallService.start(carContext, thread)
      screenManager.push(CallScreen(carContext, thread.title))
    }.build()
    val item = conversation(
      carContext, thread.id, thread.title, thread.status.icon, "${thread.status.label}. $text", thread.attentionAt, true, call,
    ) { sendMessage(context, thread.id, it) }
    return ListTemplate.Builder().setHeader(header).setSingleList(ItemList.Builder().addItem(item).build()).build()
  }
}

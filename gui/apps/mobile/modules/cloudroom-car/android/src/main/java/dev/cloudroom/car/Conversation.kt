package dev.cloudroom.car

import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.messaging.model.CarMessage
import androidx.car.app.messaging.model.ConversationCallback
import androidx.car.app.messaging.model.ConversationItem
import androidx.car.app.model.Action
import androidx.car.app.model.CarText
import androidx.core.app.Person
import androidx.core.content.ContextCompat

/**
 * A chat entry with the car's "read aloud" and "reply". The reply is dictated by the car's assistant and arrives as
 * text, so it costs no Cloudroom voice clip. [send] runs off the main thread.
 */
fun conversation(
  carContext: CarContext,
  id: String,
  title: String,
  icon: Int,
  body: String,
  time: Long,
  read: Boolean,
  action: Action? = null,
  send: (String) -> Unit,
): ConversationItem {
  val message = CarMessage.Builder()
    .setSender(Person.Builder().setName(title).setKey(id).build())
    .setBody(CarText.create(body))
    .setReceivedTimeEpochMillis(time)
    .setRead(read)
    .build()
  val callback = object : ConversationCallback {
    override fun onMarkAsRead() {}
    override fun onTextReply(replyText: String) {
      io.execute {
        val error = runCatching { send(replyText) }.exceptionOrNull()
        ContextCompat.getMainExecutor(carContext).execute {
          CarToast.makeText(carContext, if (error == null) "Gesendet" else error.message ?: "Nicht gesendet", CarToast.LENGTH_LONG).show()
        }
      }
    }
  }
  val item = ConversationItem.Builder()
    .setId(id)
    .setTitle(CarText.create(title))
    .setIcon(carContext.icon(icon))
    .setSelf(Person.Builder().setName("Ich").setKey("me").build())
    .setMessages(listOf(message))
    .setConversationCallback(callback)
  action?.let { item.addAction(it) }
  return item.build()
}

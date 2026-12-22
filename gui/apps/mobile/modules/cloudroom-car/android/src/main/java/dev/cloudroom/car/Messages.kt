package dev.cloudroom.car

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput

private const val CHANNEL = "answers"
private const val REPLY = "dev.cloudroom.car.REPLY"
private const val READ = "dev.cloudroom.car.READ"
private const val TEXT = "text"

/**
 * An agent's answer as a chat message. This is what a real car shows from an app that is not from Google Play:
 * Android Auto reads it aloud and takes a spoken reply. Never call on the main thread.
 */
fun notifyAnswer(context: Context, thread: CarThread) {
  val manager = NotificationManagerCompat.from(context)
  if (!carSettings(context).getBoolean(NOTIFY, true) || !manager.areNotificationsEnabled()) return
  val text = runCatching { loadOutput(context, thread.id) }.getOrNull()?.take(500) ?: context.getString(thread.status.label)
  context.getSystemService(NotificationManager::class.java)
    .createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.car_channel_answers), NotificationManager.IMPORTANCE_HIGH))
  val agent = Person.Builder().setName(thread.title).setKey(thread.id).build()
  fun intent(action: String, flags: Int) = PendingIntent.getBroadcast(
    context, thread.id.hashCode(),
    Intent(context, MessageReceiver::class.java).setAction(action).setData(Uri.parse("cloudroom:${thread.id}")),
    flags or PendingIntent.FLAG_UPDATE_CURRENT,
  )
  val reply = NotificationCompat.Action.Builder(R.drawable.car_call, context.getString(R.string.car_reply), intent(REPLY, PendingIntent.FLAG_MUTABLE))
    .addRemoteInput(RemoteInput.Builder(TEXT).setLabel(context.getString(R.string.car_reply_label)).build())
    .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY).setShowsUserInterface(false).build()
  val read = NotificationCompat.Action.Builder(R.drawable.car_ready, context.getString(R.string.car_read), intent(READ, PendingIntent.FLAG_IMMUTABLE))
    .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ).setShowsUserInterface(false).build()
  val notification = NotificationCompat.Builder(context, CHANNEL)
    .setSmallIcon(R.drawable.car_ready)
    .setCategory(NotificationCompat.CATEGORY_MESSAGE)
    .setStyle(
      NotificationCompat.MessagingStyle(Person.Builder().setName(context.getString(R.string.car_me)).setKey("me").build())
        .addMessage(text, System.currentTimeMillis(), agent),
    )
    .addInvisibleAction(reply)
    .addInvisibleAction(read)
    .build()
  try {
    manager.notify(thread.id.hashCode(), notification)
  } catch (error: SecurityException) {
    android.util.Log.w("CloudroomCar", "no notification: ${error.message}")
  }
}

class MessageReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    val id = intent.data?.schemeSpecificPart ?: return
    val manager = NotificationManagerCompat.from(context)
    if (intent.action != REPLY) return manager.cancel(id.hashCode())
    val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(TEXT)?.toString() ?: return
    val pending = goAsync()
    io.execute {
      runCatching { sendMessage(context.applicationContext, id, text) }
        .onSuccess { manager.cancel(id.hashCode()) }
        .onFailure { android.util.Log.w("CloudroomCar", "reply not sent: ${it.message}") }
      pending.finish()
    }
  }
}

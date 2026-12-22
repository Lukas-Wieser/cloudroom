package dev.cloudroom.car

import android.content.Context

/** Which answer of each thread was last read aloud to its end, so that a call does not repeat it. */
object ReadAloud {
  private fun store(context: Context) = context.getSharedPreferences("cloudroom-car-read", Context.MODE_PRIVATE)

  /** The screens shorten answers differently: the beginning they all read tells them apart. */
  private fun mark(answer: String) = answer.take(400).hashCode()

  fun done(context: Context, threadId: String, answer: String) =
    store(context).edit().putInt(threadId, mark(answer)).apply()

  fun was(context: Context, threadId: String, answer: String) =
    store(context).let { it.contains(threadId) && it.getInt(threadId, 0) == mark(answer) }
}

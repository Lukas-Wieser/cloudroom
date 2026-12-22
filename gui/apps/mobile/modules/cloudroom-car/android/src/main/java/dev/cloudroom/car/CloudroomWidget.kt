package dev.cloudroom.car

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews

private val ROWS = listOf(
  Triple(R.id.car_widget_row1, R.id.car_widget_icon1, R.id.car_widget_text1),
  Triple(R.id.car_widget_row2, R.id.car_widget_icon2, R.id.car_widget_text2),
  Triple(R.id.car_widget_row3, R.id.car_widget_icon3, R.id.car_widget_text3),
  Triple(R.id.car_widget_row4, R.id.car_widget_icon4, R.id.car_widget_text4),
)

/**
 * The most urgent threads at a glance. Android refreshes it every 30 minutes at most; a tap on the title, and the
 * media card while it runs, refresh it sooner.
 */
class CloudroomWidget : AppWidgetProvider() {
  override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
    val pending = goAsync()
    io.execute {
      try {
        val result = runCatching { loadThreads(context.applicationContext) }
        showWidgets(context, result.getOrNull().orEmpty(), (result.exceptionOrNull() as? CarError)?.message)
      } finally {
        pending.finish()
      }
    }
  }
}

fun showWidgets(context: Context, threads: List<CarThread>, failure: String?) {
  val manager = AppWidgetManager.getInstance(context)
  val ids = manager.getAppWidgetIds(ComponentName(context, CloudroomWidget::class.java))
  if (ids.isEmpty()) return
  val views = RemoteViews(context.packageName, R.layout.car_widget)
  ROWS.forEachIndexed { index, (row, icon, text) ->
    val thread = threads.getOrNull(index)
    views.setViewVisibility(row, if (thread != null || index == 0) View.VISIBLE else View.INVISIBLE)
    views.setImageViewResource(icon, thread?.status?.icon ?: R.drawable.car_error)
    views.setTextViewText(text, thread?.title ?: failure ?: context.getString(R.string.car_no_threads))
  }
  val refresh = Intent(context, CloudroomWidget::class.java)
    .setAction(AppWidgetManager.ACTION_APPWIDGET_UPDATE)
    .putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
  views.setOnClickPendingIntent(R.id.car_widget_title, PendingIntent.getBroadcast(context, 0, refresh, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
  context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { open ->
    val intent = PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE)
    ROWS.forEach { views.setOnClickPendingIntent(it.first, intent) }
  }
  manager.updateAppWidget(ids, views)
}

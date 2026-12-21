package dev.cloudroom.car

import android.os.Handler
import android.os.Looper
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class ThreadsScreen(carContext: CarContext) : Screen(carContext), DefaultLifecycleObserver {
  private val main = Handler(Looper.getMainLooper())
  private var poller: ScheduledExecutorService? = null
  private var state: Threads? = null

  init {
    lifecycle.addObserver(this)
  }

  // Polls only while the screen is visible. Live updates (SSE/WebSocket) come later.
  override fun onStart(owner: LifecycleOwner) {
    poller = Executors.newSingleThreadScheduledExecutor().also { executor ->
      executor.scheduleWithFixedDelay({
        val next = loadThreads(carContext.applicationContext)
        main.post {
          if (next != state) {
            state = next
            invalidate()
          }
        }
      }, 0, 10, TimeUnit.SECONDS)
    }
  }

  override fun onStop(owner: LifecycleOwner) {
    poller?.shutdownNow()
    poller = null
  }

  override fun onGetTemplate(): Template {
    val header = Header.Builder().setTitle("Cloudroom").setStartHeaderAction(Action.APP_ICON).build()
    val template = ListTemplate.Builder().setHeader(header)
    val current = state ?: return template.setLoading(true).build()
    val items = ItemList.Builder()
    when (current) {
      is Threads.Failed -> items.setNoItemsMessage(current.message)
      is Threads.Loaded -> {
        items.setNoItemsMessage("Keine Threads")
        // The car decides how many rows it shows (often 6, while driving).
        val limit = carContext.getCarService(ConstraintManager::class.java)
          .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
        current.threads.take(limit).forEach {
          items.addItem(Row.Builder().setTitle(it.title).addText(it.status).build())
        }
      }
    }
    return template.setSingleList(items.build()).build()
  }
}

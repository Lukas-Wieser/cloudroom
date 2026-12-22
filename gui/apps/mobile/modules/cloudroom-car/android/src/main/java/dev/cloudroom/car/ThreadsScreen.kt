package dev.cloudroom.car

import android.os.Handler
import android.os.Looper
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.CarIcon
import androidx.car.app.model.GridItem
import androidx.car.app.model.GridTemplate
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

fun CarContext.icon(drawable: Int) = CarIcon.Builder(IconCompat.createWithResource(this, drawable)).build()

/** Start screen: one big status tile per thread, the ones that need a person first. */
class ThreadsScreen(carContext: CarContext) : Screen(carContext), DefaultLifecycleObserver {
  private val main = Handler(Looper.getMainLooper())
  private var poller: ScheduledExecutorService? = null
  private var threads: List<CarThread>? = null
  private var failure: String? = null
  private var director: CarThread? = null
  private var missed = 0

  init {
    lifecycle.addObserver(this)
  }

  // Polls only while the screen is visible. Live updates (SSE/WebSocket) come later.
  override fun onStart(owner: LifecycleOwner) {
    poller = Executors.newSingleThreadScheduledExecutor().also { executor ->
      executor.scheduleWithFixedDelay({
        val result = runCatching { loadThreads(carContext.applicationContext) }
        val found = if (result.isSuccess) loadDirector(carContext.applicationContext) else null
        main.post {
          // Stopped meanwhile: the interrupted request's error says nothing about the server.
          if (poller !== executor) return@post
          // One missed poll keeps what is shown (the list or the loading sign), the second one in a row is an error.
          missed = if ((result.exceptionOrNull() as? CarError)?.passing == true) missed + 1 else 0
          if (missed == 1) return@post
          val next = result.getOrNull()
          val error = result.exceptionOrNull()?.let { (it as? CarError)?.message ?: "Threads nicht lesbar" }
          if (next != threads || error != failure || found != director) {
            director = found
            threads = next
            failure = error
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
    val header = Header.Builder().setTitle("Cloudroom").setStartHeaderAction(Action.APP_ICON)
      .addEndHeaderAction(Action.Builder().setIcon(carContext.icon(R.drawable.car_play)).setOnClickListener { screenManager.push(PlayerScreen(carContext)) }.build())
      .build()
    val template = GridTemplate.Builder().setHeader(header)
    // Car API 7+: the biggest tiles the car offers.
    if (carContext.carAppApiLevel >= 7) template.setItemSize(GridTemplate.ITEM_SIZE_LARGE)
    val current = threads
    if (current == null && failure == null) return template.setLoading(true).build()
    val items = ItemList.Builder().setNoItemsMessage(failure ?: "Keine Threads")
    // The car decides how many tiles it shows.
    val limit = carContext.getCarService(ConstraintManager::class.java)
      .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_GRID)
    val call = director
    if (current != null && call != null) {
      items.addItem(
        GridItem.Builder()
          .setTitle("Director anrufen")
          .setImage(carContext.icon(R.drawable.car_director), GridItem.IMAGE_TYPE_LARGE)
          .setOnClickListener { CallService.start(carContext, call) }
          .build(),
      )
    }
    if (current != null) {
      items.addItem(
        GridItem.Builder()
          .setTitle("Neuer Thread")
          .setImage(carContext.icon(R.drawable.car_new), GridItem.IMAGE_TYPE_LARGE)
          .setOnClickListener { screenManager.push(ReplyScreen(carContext, null)) }
          .build(),
      )
    }
    current.orEmpty().take(limit - if (call == null) 1 else 2).forEach { thread ->
      items.addItem(
        GridItem.Builder()
          .setTitle(thread.title)
          .setText(thread.status.label)
          .setImage(carContext.icon(thread.status.icon), GridItem.IMAGE_TYPE_LARGE)
          .setOnClickListener { screenManager.push(ThreadScreen(carContext, thread)) }
          .build(),
      )
    }
    return template.setSingleList(items.build()).build()
  }
}

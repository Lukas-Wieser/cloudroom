package dev.cloudroom.car

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.messaging.model.CarMessage
import androidx.car.app.messaging.model.ConversationCallback
import androidx.car.app.messaging.model.ConversationItem
import androidx.car.app.model.Action
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.CarText
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Tab
import androidx.car.app.model.TabContents
import androidx.car.app.model.TabTemplate
import androidx.car.app.model.Template
import androidx.car.app.model.Toggle
import androidx.core.app.Person
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

fun carSettings(context: Context) = context.getSharedPreferences("cloudroom-car", Context.MODE_PRIVATE)

const val AS_LIST = "asList"
const val NOTIFY = "notify"
private const val MORE = "more"
private const val DIRECTOR_TAB = "director"

fun CarContext.icon(drawable: Int) = CarIcon.Builder(IconCompat.createWithResource(this, drawable)).build()

/**
 * Laid out like a chat app: projects as tabs on the left, their threads as conversations with the car's own
 * "read aloud" and "reply", the Director as the first tab with its call button on every list, and "Mehr" for the rest.
 * With [only] set it is the plain list of one further project.
 */
class MessagingScreen(carContext: CarContext, private val only: String? = null) : Screen(carContext), DefaultLifecycleObserver {
  private class State(
    val threads: List<CarThread>,
    val projects: List<Pair<String, String>>,
    val director: CarThread?,
    val texts: Map<String, String>,
  )

  private val main = Handler(Looper.getMainLooper())
  private var poller: ScheduledExecutorService? = null
  private var state: State? = null
  private var failure: String? = null
  @Volatile private var tab: String? = null

  init {
    lifecycle.addObserver(this)
  }

  // Polls only while the screen is visible.
  override fun onStart(owner: LifecycleOwner) {
    poller = Executors.newSingleThreadScheduledExecutor().also { executor ->
      executor.scheduleWithFixedDelay({ refresh(executor) }, 0, 10, TimeUnit.SECONDS)
    }
  }

  override fun onStop(owner: LifecycleOwner) {
    poller?.shutdownNow()
    poller = null
  }

  private fun refresh(executor: ScheduledExecutorService) {
    val context = carContext.applicationContext
    val result = runCatching {
      val found = loadDirector(context)
      val all = loadThreads(context, found?.id)
      // The Director has its own tab, with the real time of its last answer.
      val director = found?.let { d -> all.firstOrNull { it.id == d.id }?.copy(title = d.title) ?: d }
      val threads = all.filter { it.id != director?.id }
      val names = loadProjects(context)
      // Busiest project first.
      val projects = threads.groupBy { it.projectId }.entries.sortedByDescending { entry -> entry.value.maxOf { it.attentionAt } }
        .map { it.key to (names[it.key] ?: "Persönlich") }
      val shown = only ?: tab ?: projects.firstOrNull()?.first
      val visible = if (shown == DIRECTOR_TAB) listOfNotNull(director) else threads.filter { it.projectId == shown }.take(limit())
      val texts = visible
        .associate { it.id to (runCatching { loadOutput(context, it.id) }.getOrNull()?.take(500) ?: "Noch keine Antwort") }
      State(threads, projects, director, texts)
    }
    main.post {
      if (poller !== executor) return@post
      result.getOrNull()?.let { state = it }
      failure = result.exceptionOrNull()?.let { (it as? CarError)?.message ?: "Threads nicht lesbar" }
      invalidate()
    }
  }

  private fun limit() = carContext.getCarService(ConstraintManager::class.java)
    .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)

  private fun reload() {
    poller?.let { executor -> executor.execute { refresh(executor) } }
  }

  private fun conversation(thread: CarThread, text: String?): ConversationItem {
    val agent = Person.Builder().setName(thread.title).setKey(thread.id).build()
    val me = Person.Builder().setName("Ich").setKey("me").build()
    val message = CarMessage.Builder()
      .setSender(agent)
      .setBody(CarText.create("${thread.status.label}. ${text ?: ""}"))
      .setReceivedTimeEpochMillis(thread.attentionAt)
      .setRead(thread.status == Status.READY || thread.status == Status.WORKING)
      .build()
    val callback = object : ConversationCallback {
      override fun onMarkAsRead() {}
      override fun onTextReply(replyText: String) {
        val context = carContext.applicationContext
        io.execute {
          val error = runCatching { sendMessage(context, thread.id, replyText) }.exceptionOrNull()
          main.post {
            CarToast.makeText(carContext, if (error == null) "Gesendet" else error.message ?: "Nicht gesendet", CarToast.LENGTH_LONG).show()
          }
        }
      }
    }
    return ConversationItem.Builder()
      .setId(thread.id)
      .setTitle(CarText.create(thread.title))
      .setIcon(carContext.icon(thread.status.icon))
      .setSelf(me)
      .setMessages(listOf(message))
      .setConversationCallback(callback)
      .build()
  }

  private fun threadList(current: State, project: String?): ListTemplate.Builder {
    val items = ItemList.Builder().setNoItemsMessage("Keine Threads")
    val shown = if (project == DIRECTOR_TAB) listOfNotNull(current.director) else current.threads.filter { it.projectId == project }
    shown.take(limit()).forEach { items.addItem(conversation(it, current.texts[it.id])) }
    val list = ListTemplate.Builder().setSingleList(items.build())
    current.director?.let { director ->
      list.addAction(
        Action.Builder().setIcon(carContext.icon(R.drawable.car_call)).setBackgroundColor(CarColor.BLUE)
          .setOnClickListener { CallService.start(carContext, director) }.build(),
      )
    }
    return list
  }

  /** A car shows four tabs at most: the Director, projects and "Mehr". */
  private fun projectTabs(current: State) = if (current.director == null) 3 else 2

  private fun more(current: State): ListTemplate {
    val items = ItemList.Builder()
      .addItem(Row.Builder().setTitle("Neuer Thread").setImage(carContext.icon(R.drawable.car_new)).setBrowsable(true)
        .setOnClickListener { screenManager.push(ReplyScreen(carContext, null)) }.build())
      .addItem(Row.Builder().setTitle("Einstellungen").setImage(carContext.icon(R.drawable.car_more)).setBrowsable(true)
        .setOnClickListener { screenManager.push(SettingsScreen(carContext)) }.build())
    current.projects.drop(projectTabs(current)).take(limit() - 2).forEach { (id, name) ->
      items.addItem(Row.Builder().setTitle(name).setImage(carContext.icon(R.drawable.car_folder)).setBrowsable(true)
        .setOnClickListener { screenManager.push(MessagingScreen(carContext, id)) }.build())
    }
    return ListTemplate.Builder().setSingleList(items.build()).build()
  }

  override fun onGetTemplate(): Template {
    val current = state
    if (only != null) {
      val name = current?.projects?.firstOrNull { it.first == only }?.second ?: "Projekt"
      val header = Header.Builder().setTitle(name).setStartHeaderAction(Action.BACK).build()
      if (current == null) return ListTemplate.Builder().setHeader(header).setLoading(true).build()
      return threadList(current, only).setHeader(header).build()
    }
    if (current == null) {
      val header = Header.Builder().setTitle("Cloudroom").setStartHeaderAction(Action.APP_ICON).build()
      val error = failure ?: return ListTemplate.Builder().setHeader(header).setLoading(true).build()
      return ListTemplate.Builder().setHeader(header).setSingleList(ItemList.Builder().setNoItemsMessage(error).build()).build()
    }
    val projects = current.projects.take(projectTabs(current))
    val active = tab?.takeIf { id -> id == MORE || (id == DIRECTOR_TAB && current.director != null) || projects.any { it.first == id } }
      ?: projects.firstOrNull()?.first ?: MORE
    val template = TabTemplate.Builder(object : TabTemplate.TabCallback {
      override fun onTabSelected(tabContentId: String) {
        tab = tabContentId
        invalidate()
        reload()
      }
    }).setHeaderAction(Action.APP_ICON)
    if (current.director != null) {
      template.addTab(Tab.Builder().setTitle("Director").setIcon(carContext.icon(R.drawable.car_agent)).setContentId(DIRECTOR_TAB).build())
    }
    projects.forEach { (id, name) ->
      template.addTab(Tab.Builder().setTitle(name).setIcon(carContext.icon(R.drawable.car_folder)).setContentId(id).build())
    }
    template.addTab(Tab.Builder().setTitle("Mehr").setIcon(carContext.icon(R.drawable.car_more)).setContentId(MORE).build())
    val content = if (active == MORE) more(current) else threadList(current, active).build()
    return template.setTabContents(TabContents.Builder(content).build()).setActiveTabContentId(active).build()
  }
}

/** The car's own settings; everything else of Cloudroom stays on the phone. */
class SettingsScreen(carContext: CarContext) : Screen(carContext) {
  override fun onGetTemplate(): Template {
    val settings = carSettings(carContext)
    fun row(title: String, key: String, fallback: Boolean) = Row.Builder().setTitle(title)
      .setToggle(Toggle.Builder { settings.edit().putBoolean(key, it).apply() }.setChecked(settings.getBoolean(key, fallback)).build())
      .build()
    return ListTemplate.Builder()
      .setHeader(Header.Builder().setTitle("Einstellungen").setStartHeaderAction(Action.BACK).build())
      .setSingleList(
        ItemList.Builder()
          .addItem(row("Fertige Antworten melden", NOTIFY, true))
          .addItem(row("Medienansicht als Liste", AS_LIST, false))
          .build(),
      )
      .build()
  }
}

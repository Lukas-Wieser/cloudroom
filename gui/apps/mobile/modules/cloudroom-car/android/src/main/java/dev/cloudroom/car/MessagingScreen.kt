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
import androidx.car.app.model.MessageTemplate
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
private const val NEW_TAB = "new"
private const val MORE_TAB = "more"
private const val SETTINGS_TAB = "settings"
private const val DIRECTOR_TAB = "director"

fun CarContext.icon(drawable: Int) = CarIcon.Builder(IconCompat.createWithResource(this, drawable)).build()

/**
 * Laid out like a chat app: projects as tabs on the left, their threads as conversations with the car's own
 * "read aloud" and "reply", and on the left always the Director, "Neuer Thread", "Mehr" (the current projects) and the settings: a car shows four tabs at most.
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
  /** The project opened under "Mehr": shown in place, so the left column stays. */
  @Volatile private var picked: String? = null
  private var lastDirector: CarThread? = null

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
      // A missed lookup keeps the Director that was there.
      val found = loadDirector(context) ?: lastDirector
      lastDirector = found
      val all = loadThreads(context, found?.id)
      // The Director has its own tab, with the real time of its last answer.
      val director = found?.let { d -> all.firstOrNull { it.id == d.id }?.copy(title = d.title) ?: d }
      val threads = all.filter { it.id != director?.id }
      val names = loadProjects(context)
      // Busiest project first.
      val projects = threads.groupBy { it.projectId }.entries.sortedByDescending { entry -> entry.value.maxOf { it.attentionAt } }
        .map { it.key to (names[it.key] ?: "Persönlich") }
      val shown = only ?: if (tab == DIRECTOR_TAB) DIRECTOR_TAB else picked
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
    // A row as well as the round button: the car's rotary knob does not always reach the button.
    val director = current.director
    if (project == DIRECTOR_TAB && director != null) {
      items.addItem(Row.Builder().setTitle("Director anrufen").setImage(carContext.icon(R.drawable.car_director))
        .setOnClickListener { call(director) }.build())
    }
    val shown = if (project == DIRECTOR_TAB) listOfNotNull(current.director) else current.threads.filter { it.projectId == project }
    shown.take(limit() - 1).forEach { items.addItem(conversation(it, current.texts[it.id])) }
    val list = ListTemplate.Builder().setSingleList(items.build())
    current.director?.let { director ->
      list.addAction(
        Action.Builder().setIcon(carContext.icon(R.drawable.car_call)).setBackgroundColor(CarColor.BLUE)
          .setOnClickListener { call(director) }.build(),
      )
    }
    return list.addAction(settingsButton())
  }

  private fun settingsButton() = Action.Builder().setIcon(carContext.icon(R.drawable.car_settings)).setBackgroundColor(CarColor.SECONDARY)
    .setOnClickListener { screenManager.push(SettingsScreen(carContext)) }.build()

  private fun call(director: CarThread) {
    CallService.start(carContext, director)
    screenManager.push(CallScreen(carContext, director.title))
  }

  private fun projectList(current: State): ListTemplate {
    val items = ItemList.Builder().setNoItemsMessage("Keine Projekte")
    current.projects.take(limit()).forEach { (id, name) ->
      items.addItem(Row.Builder().setTitle(name).setImage(carContext.icon(R.drawable.car_folder)).setBrowsable(true)
        .setOnClickListener {
          picked = id
          invalidate()
          reload()
        }.build())
    }
    return ListTemplate.Builder().setSingleList(items.build()).addAction(settingsButton()).build()
  }

  private fun newThread() = MessageTemplate.Builder("Sag, was der Agent tun soll.")
    .setIcon(carContext.icon(R.drawable.car_new))
    .addAction(Action.Builder().setTitle("Sprechen").setOnClickListener { screenManager.push(ReplyScreen(carContext, null)) }.build())
    .build()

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
    val tabs = listOf(
      Triple(DIRECTOR_TAB, "Director", R.drawable.car_agent),
      Triple(NEW_TAB, "Neuer Thread", R.drawable.car_new),
      Triple(MORE_TAB, "Mehr", R.drawable.car_folder),
      Triple(SETTINGS_TAB, "Einstellungen", R.drawable.car_more),
    )
    val active = tab ?: MORE_TAB
    val template = TabTemplate.Builder(object : TabTemplate.TabCallback {
      override fun onTabSelected(tabContentId: String) {
        tab = tabContentId
        // Coming back to "Mehr" starts at the projects again.
        picked = null
        invalidate()
        reload()
      }
    }).setHeaderAction(Action.APP_ICON)
    tabs.forEach { (id, title, icon) ->
      template.addTab(Tab.Builder().setTitle(title).setIcon(carContext.icon(icon)).setContentId(id).build())
    }
    val content: Template = when (active) {
      NEW_TAB -> newThread()
      MORE_TAB -> picked?.let { threadList(current, it).build() } ?: projectList(current)
      SETTINGS_TAB -> settingsList(carContext).build()
      else -> if (current.director != null) threadList(current, DIRECTOR_TAB).build()
      else MessageTemplate.Builder("Director nicht gefunden. Bitte am Handy das Director-Plugin prüfen.").build()
    }
    return template.setTabContents(TabContents.Builder(content).build()).setActiveTabContentId(active).build()
  }
}

/** The car's own settings; everything else of Cloudroom stays on the phone. */
private fun settingsList(carContext: CarContext): ListTemplate.Builder {
  val settings = carSettings(carContext)
  fun row(title: String, key: String, fallback: Boolean) = Row.Builder().setTitle(title)
    .setToggle(Toggle.Builder { settings.edit().putBoolean(key, it).apply() }.setChecked(settings.getBoolean(key, fallback)).build())
    .build()
  return ListTemplate.Builder().setSingleList(
    ItemList.Builder()
      .addItem(row("Fertige Antworten melden", NOTIFY, true))
      .addItem(row("Medienansicht als Liste", AS_LIST, false))
      .build(),
  )
}

class SettingsScreen(carContext: CarContext) : Screen(carContext) {
  override fun onGetTemplate(): Template = settingsList(carContext)
    .setHeader(Header.Builder().setTitle("Einstellungen").setStartHeaderAction(Action.BACK).build())
    .build()
}

/** Shown while a call runs: a head unit without the car's phone link has no call screen of its own. */
class CallScreen(carContext: CarContext, private val name: String) : Screen(carContext), DefaultLifecycleObserver {
  private val closed: () -> Unit = { finish() }

  init {
    CallService.onEnd = closed
    lifecycle.addObserver(this)
  }

  override fun onDestroy(owner: LifecycleOwner) {
    if (CallService.onEnd === closed) CallService.onEnd = null
  }

  override fun onGetTemplate(): Template = MessageTemplate.Builder("Gespräch läuft. Sprich nach der Ansage.")
    .setHeader(Header.Builder().setTitle(name).setStartHeaderAction(Action.BACK).build())
    .setIcon(carContext.icon(R.drawable.car_director))
    .addAction(
      Action.Builder().setTitle("Auflegen").setBackgroundColor(CarColor.RED)
        .setOnClickListener { CallService.hangUp(carContext) }.build(),
    )
    .build()
}

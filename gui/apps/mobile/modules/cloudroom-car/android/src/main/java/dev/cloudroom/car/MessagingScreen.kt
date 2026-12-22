package dev.cloudroom.car

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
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
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

fun carSettings(context: Context) = context.getSharedPreferences("cloudroom-car", Context.MODE_PRIVATE)

const val AS_LIST = "asList"
const val NOTIFY = "notify"
const val PHONE_SPEECH = "phoneSpeech"
private const val MORE_TAB = "more"
private val JUST_YES_OR_NO = Regex("^\\W*(ja|nein|jo|ok|okay|yes|no|genau|gerne|klar)(\\W+(bitte|gerne|klar|danke))?\\W*$", RegexOption.IGNORE_CASE)
private const val DIRECTOR_TAB = "director"

fun CarContext.icon(drawable: Int) = CarIcon.Builder(IconCompat.createWithResource(this, drawable)).build()

/**
 * Laid out like a chat app: on the left the Director, the two projects used last and "Mehr" (all projects), on the
 * right their threads. A tap opens our own thread screen; a tap on a car "conversation" would start the assistant.
 */
class MessagingScreen(carContext: CarContext) : Screen(carContext), DefaultLifecycleObserver {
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
  private val opened = System.currentTimeMillis()
  /** Answers already read, so a thread is only asked again once something happened in it. */
  private val outputs = java.util.concurrent.ConcurrentHashMap<String, Pair<CarThread, String>>()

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
      // Every project, the one used last first.
      val used = threads.groupBy { it.projectId }.mapValues { entry -> entry.value.maxOf { it.attentionAt } }
      val projects = (names.keys + used.keys).sortedByDescending { used[it] ?: 0 }.map { it to (names[it] ?: "Persönlich") }
      val shown = when (tab) {
        DIRECTOR_TAB -> DIRECTOR_TAB
        MORE_TAB -> picked
        else -> tab ?: projects.firstOrNull()?.first
      }
      val visible = if (shown == DIRECTOR_TAB) listOfNotNull(director) else threads.filter { it.projectId == shown }.take(limit())
      val texts = visible.associate { thread ->
        val known = outputs[thread.id]?.takeIf { it.first == thread }?.second
        val text = known ?: runCatching { loadOutput(context, thread.id)?.take(500) ?: "Noch keine Antwort" }.getOrNull()
          ?.also { outputs[thread.id] = thread to it }
        thread.id to (text ?: "")
      }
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

  private fun threadRow(thread: CarThread, text: String?) = Row.Builder()
    .setTitle(thread.title)
    .addText("${thread.status.label}. ${text?.take(160) ?: ""}")
    .setImage(carContext.icon(thread.status.icon))
    .setOnClickListener { screenManager.push(ThreadScreen(carContext, thread)) }
    .build()

  private fun threadList(current: State, project: String?): ListTemplate.Builder {
    val items = ItemList.Builder().setNoItemsMessage("Keine Threads")
    // A row as well as the round button: the car's rotary knob does not always reach the button.
    val director = current.director
    if (project == DIRECTOR_TAB && director != null) {
      items.addItem(Row.Builder().setTitle("Director anrufen").setImage(carContext.icon(R.drawable.car_director))
        .setOnClickListener { call(director) }.build())
    }
    if (project != null && project != DIRECTOR_TAB) {
      val context = carContext.applicationContext
      // A conversation, not a button: only its "reply" lets the car's assistant take the text. It reads the body
      // aloud first. Cloudroom names the thread itself.
      items.addItem(
        conversation(carContext, "new-$project", "Neuer Thread", R.drawable.car_plus, "Was soll der Agent tun?", opened, true) {
          // The assistant may pass on a mere "yes" to its own question as the reply: never a thread of that.
          if (JUST_YES_OR_NO.matches(it)) throw CarError("Kein Auftrag verstanden. Bitte noch einmal.")
          createThread(context, it, project)
        },
      )
    }
    val shown = if (project == DIRECTOR_TAB) listOfNotNull(current.director) else current.threads.filter { it.projectId == project }
    shown.take(limit() - 1).forEach { items.addItem(threadRow(it, current.texts[it.id])) }
    // A car shows two round buttons at most; the first added sits at the bottom, so that is always the settings.
    val list = ListTemplate.Builder().setSingleList(items.build()).addAction(settingsButton())
    if (project == DIRECTOR_TAB) {
      director?.let { list.addAction(roundButton(R.drawable.car_call) { call(it) }) }
    }
    return list
  }

  private fun roundButton(icon: Int, onClick: () -> Unit) = Action.Builder().setIcon(carContext.icon(icon))
    .setBackgroundColor(CarColor.BLUE).setOnClickListener(onClick).build()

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

  override fun onGetTemplate(): Template {
    val current = state
    if (current == null) {
      val header = Header.Builder().setTitle("Cloudroom").setStartHeaderAction(Action.APP_ICON).build()
      val error = failure ?: return ListTemplate.Builder().setHeader(header).setLoading(true).build()
      return ListTemplate.Builder().setHeader(header).setSingleList(ItemList.Builder().setNoItemsMessage(error).build()).build()
    }
    // A car shows four tabs at most: the Director, two projects and "Mehr".
    val tabs = listOfNotNull(current.director?.let { Triple(DIRECTOR_TAB, "Director", R.drawable.car_agent) }) +
      current.projects.take(2).map { (id, name) -> Triple(id, name, R.drawable.car_folder) } +
      Triple(MORE_TAB, "Mehr", R.drawable.car_more)
    val active = tab?.takeIf { id -> tabs.any { it.first == id } } ?: current.projects.firstOrNull()?.first ?: MORE_TAB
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
    val content = when (active) {
      MORE_TAB -> picked?.let { threadList(current, it).build() } ?: projectList(current)
      else -> threadList(current, active).build()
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
      // Off: calls are understood by Cloudroom (or your OpenAI key), as in the phone app.
      .addItem(row("Anrufe: Spracherkennung des Handys", PHONE_SPEECH, true))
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

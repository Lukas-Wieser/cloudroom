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
private const val DIRECTOR_TAB = "director"

fun CarContext.icon(drawable: Int) = CarIcon.Builder(IconCompat.createWithResource(this, drawable)).build()

/**
 * Laid out like a chat app: on the left the Director, the two projects used last and carContext.getString(R.string.car_more_tab) (all projects), on the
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
  /** The project opened under carContext.getString(R.string.car_more_tab): shown in place, so the left column stays. */
  @Volatile private var picked: String? = null
  private var lastDirector: CarThread? = null
  /** Answers already read, so a thread is only asked again once something happened in it. */
  private val outputs = java.util.concurrent.ConcurrentHashMap<String, Pair<CarThread, String>>()

  init {
    lifecycle.addObserver(this)
  }

  // Polls only while the screen is visible.
  override fun onStart(owner: LifecycleOwner) {
    // Resumes a model download that Android Auto's disconnecting cut off.
    resumeDownloads(carContext.applicationContext)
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
      val projects = (names.keys + used.keys).sortedByDescending { used[it] ?: 0 }.map { it to (names[it] ?: context.getString(R.string.car_personal)) }
      val shown = when (tab) {
        DIRECTOR_TAB -> DIRECTOR_TAB
        MORE_TAB -> picked
        else -> tab ?: projects.firstOrNull()?.first
      }
      val visible = if (shown == DIRECTOR_TAB) listOfNotNull(director) else threads.filter { it.projectId == shown }.take(limit())
      val texts = visible.associate { thread ->
        val known = outputs[thread.id]?.takeIf { it.first == thread }?.second
        val text = known ?: runCatching { loadOutput(context, thread.id)?.take(500) ?: context.getString(R.string.car_no_answer) }.getOrNull()
          ?.also { outputs[thread.id] = thread to it }
        thread.id to (text ?: "")
      }
      State(threads, projects, director, texts)
    }
    main.post {
      if (poller !== executor) return@post
      result.getOrNull()?.let { state = it }
      failure = result.exceptionOrNull()?.let { (it as? CarError)?.message ?: carContext.getString(R.string.car_unreadable) }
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
    .addText("${carContext.getString(thread.status.label)}. ${text?.take(160) ?: ""}")
    .setImage(carContext.icon(thread.status.icon))
    .setOnClickListener { screenManager.push(ThreadScreen(carContext, thread)) }
    .build()

  private fun threadList(current: State, project: String?): ListTemplate.Builder {
    val items = ItemList.Builder().setNoItemsMessage(carContext.getString(R.string.car_no_threads))
    // A row as well as the round button: the car's rotary knob does not always reach the button.
    val director = current.director
    if (project == DIRECTOR_TAB && director != null) {
      items.addItem(Row.Builder().setTitle(carContext.getString(R.string.car_call_director)).setImage(carContext.icon(R.drawable.car_director))
        .setOnClickListener { call(director) }.build())
    }
    if (project != null && project != DIRECTOR_TAB) {
      // Listens at once. Cloudroom names the thread itself.
      items.addItem(Row.Builder().setTitle(carContext.getString(R.string.car_new_thread)).setImage(carContext.icon(R.drawable.car_plus))
        .setOnClickListener { screenManager.push(ReplyScreen(carContext, null, project)) }.build())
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
    val items = ItemList.Builder().setNoItemsMessage(carContext.getString(R.string.car_no_projects))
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
    // A car shows four tabs at most: the Director, two projects and carContext.getString(R.string.car_more_tab).
    val tabs = listOfNotNull(current.director?.let { Triple(DIRECTOR_TAB, "Director", R.drawable.car_agent) }) +
      current.projects.take(2).map { (id, name) -> Triple(id, name, R.drawable.car_folder) } +
      Triple(MORE_TAB, carContext.getString(R.string.car_more_tab), R.drawable.car_more)
    val active = tab?.takeIf { id -> tabs.any { it.first == id } } ?: current.projects.firstOrNull()?.first ?: MORE_TAB
    val template = TabTemplate.Builder(object : TabTemplate.TabCallback {
      override fun onTabSelected(tabContentId: String) {
        tab = tabContentId
        // Coming back to carContext.getString(R.string.car_more_tab) starts at the projects again.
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
private fun resumeDownloads(context: Context) {
  // An earlier build downloaded a voice that this speech engine cannot use.
  java.io.File(context.filesDir, "piper-de").deleteRecursively()
  for (model in listOf(Whisper, NaturalVoice)) if (model.enabled(context)) model.download(context)
}

private fun settingsList(carContext: CarContext, changed: () -> Unit): ListTemplate.Builder {
  val settings = carSettings(carContext)
  fun row(title: String, key: String, fallback: Boolean) = Row.Builder().setTitle(title)
    .setToggle(Toggle.Builder { settings.edit().putBoolean(key, it).apply() }.setChecked(settings.getBoolean(key, fallback)).build())
    .build()
  return ListTemplate.Builder().setSingleList(
    ItemList.Builder()
      // Off: Cloudroom first (or your OpenAI key), the phone only when that fails.
      .addItem(row(carContext.getString(R.string.car_phone_only), PHONE_SPEECH, false))
      .apply {
        // Nothing is downloaded before one of these is switched on.
        fun model(title: Int, key: String, model: ModelDownload) {
          if (!model.supported) return
          addItem(
            Row.Builder().setTitle(carContext.getString(title)).addText(model.status(carContext))
              .setToggle(
                Toggle.Builder {
                  settings.edit().putBoolean(key, it).apply()
                  if (it) model.download(carContext.applicationContext)
                  changed()
                }.setChecked(settings.getBoolean(key, false)).build(),
              )
              .build(),
          )
        }
        model(R.string.car_whisper, WHISPER, Whisper)
        model(R.string.car_natural_voice, NATURAL_VOICE, NaturalVoice)
      }
      .addItem(row(carContext.getString(R.string.car_notify), NOTIFY, true))
      .addItem(row(carContext.getString(R.string.car_media_list), AS_LIST, false))
      .build(),
  )
}

class SettingsScreen(carContext: CarContext) : Screen(carContext), DefaultLifecycleObserver {
  private val main = Handler(Looper.getMainLooper())
  private val refresh = object : Runnable {
    override fun run() {
      invalidate()
      main.postDelayed(this, 2_000)
    }
  }

  init {
    lifecycle.addObserver(this)
  }

  /** Picks up an interrupted download, and shows its progress. */
  override fun onStart(owner: LifecycleOwner) {
    resumeDownloads(carContext.applicationContext)
    main.postDelayed(refresh, 2_000)
  }

  override fun onStop(owner: LifecycleOwner) = main.removeCallbacks(refresh)

  override fun onGetTemplate(): Template = settingsList(carContext, ::invalidate)
    .setHeader(Header.Builder().setTitle(carContext.getString(R.string.car_settings_title)).setStartHeaderAction(Action.BACK).build())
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

  override fun onGetTemplate(): Template = MessageTemplate.Builder(carContext.getString(R.string.car_call_running))
    .setHeader(Header.Builder().setTitle(name).setStartHeaderAction(Action.BACK).build())
    .setIcon(carContext.icon(R.drawable.car_director))
    .addAction(
      Action.Builder().setTitle(carContext.getString(R.string.car_hang_up)).setBackgroundColor(CarColor.RED)
        .setOnClickListener { CallService.hangUp(carContext) }.build(),
    )
    .build()
}

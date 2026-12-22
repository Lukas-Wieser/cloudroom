package dev.cloudroom.car

import android.content.ComponentName
import android.support.v4.media.MediaBrowserCompat
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.media.MediaPlaybackManager
import androidx.car.app.media.model.MediaPlaybackTemplate
import androidx.car.app.model.Action
import androidx.car.app.model.Header
import androidx.car.app.model.Template
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner

/** Tells the car which media session is this app's, so the player and the card beside navigation show it. [session]'s end lets the service stop. */
fun registerPlayer(carContext: CarContext, session: Lifecycle) {
  var browser: MediaBrowserCompat? = null
  browser = MediaBrowserCompat(
    carContext.applicationContext,
    ComponentName(carContext, CloudroomMediaService::class.java),
    object : MediaBrowserCompat.ConnectionCallback() {
      override fun onConnected() {
        runCatching {
          (carContext.getCarService(CarContext.MEDIA_PLAYBACK_SERVICE) as MediaPlaybackManager)
            .registerMediaPlaybackToken(browser!!.sessionToken)
        }.onFailure { android.util.Log.w("CloudroomCar", "no media playback", it) }
      }
    },
    null,
  ).also { it.connect() }
  session.addObserver(object : DefaultLifecycleObserver {
    override fun onDestroy(owner: LifecycleOwner) = browser.disconnect()
  })
}

/** The car draws title, status and buttons from the media session. */
class PlayerScreen(carContext: CarContext) : Screen(carContext) {
  override fun onGetTemplate(): Template =
    MediaPlaybackTemplate.Builder()
      .setHeader(Header.Builder().setTitle("Cloudroom").setStartHeaderAction(Action.BACK).build())
      .build()
}

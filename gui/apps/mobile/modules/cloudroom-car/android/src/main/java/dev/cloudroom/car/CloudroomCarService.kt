package dev.cloudroom.car

import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.Screen
import androidx.car.app.ScreenManager
import androidx.car.app.Session
import androidx.car.app.validation.HostValidator

class CloudroomCarService : CarAppService() {
  // Only Google's hosts (Android Auto, the DHU through it, Automotive OS): the screen shows thread titles.
  override fun createHostValidator(): HostValidator =
    HostValidator.Builder(applicationContext)
      .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
      .build()

  override fun onCreateSession(): Session = object : Session() {
    override fun onCreateScreen(intent: Intent): Screen {
      registerPlayer(carContext, lifecycle)
      return ThreadsScreen(carContext)
    }

    override fun onNewIntent(intent: Intent) {
      if (intent.action == "androidx.car.app.media.action.SHOW_MEDIA_PLAYBACK") {
        carContext.getCarService(ScreenManager::class.java).push(PlayerScreen(carContext))
      }
    }
  }
}

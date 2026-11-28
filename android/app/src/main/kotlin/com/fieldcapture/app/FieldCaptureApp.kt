package com.fieldcapture.app

import android.app.Application
import android.content.Context
import com.fieldcapture.app.data.FieldCaptureDatabase
import com.fieldcapture.app.session.TtsAnnouncer
import com.fieldcapture.app.session.WalkthroughController
import com.fieldcapture.app.session.WalkthroughService
import com.fieldcapture.glasses.DatGlassesDevice
import com.fieldcapture.glasses.DatPlatform
import com.fieldcapture.glasses.MockGlassesController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class FieldCaptureApp : Application() {
  lateinit var container: AppContainer
    private set

  override fun onCreate() {
    super.onCreate()
    container = AppContainer(this)
  }
}

/** Hand-wired dependencies. Small enough that a DI framework would add more than it saves. */
class AppContainer(private val context: Context) {
  /** Outlives screens: the glasses session must survive navigation and rotation. */
  val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

  val useMockGlasses: Boolean = BuildConfig.USE_MOCK_GLASSES

  val database: FieldCaptureDatabase by lazy { FieldCaptureDatabase.create(context) }

  val mockGlasses: MockGlassesController by lazy { MockGlassesController(context) }

  val glasses: DatGlassesDevice by lazy { DatGlassesDevice(appScope) }

  val announcer: TtsAnnouncer by lazy { TtsAnnouncer(context) }

  val walkthrough: WalkthroughController by lazy {
    WalkthroughController(appScope, glasses, database.sessionDao(), announcer)
  }

  private var platformReady = false

  /** Call once the Bluetooth/camera permissions are granted. Idempotent. */
  fun initializeGlassesPlatform() {
    if (platformReady) return
    platformReady = true
    if (useMockGlasses) mockGlasses.enable() else DatPlatform.initialize(context)
    glasses.startObserving()
    // Keep the foreground service up exactly while a walk-through is open.
    appScope.launch {
      walkthrough.state.map { it.isOpen }.distinctUntilChanged().collect { open ->
        if (open) WalkthroughService.start(context)
      }
    }
    appScope.launch { walkthrough.restoreUnfinished() }
  }
}

val Context.appContainer: AppContainer
  get() = (applicationContext as FieldCaptureApp).container

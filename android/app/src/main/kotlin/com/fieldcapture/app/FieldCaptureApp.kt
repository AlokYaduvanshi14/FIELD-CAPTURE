package com.fieldcapture.app

import android.app.Application
import android.content.Context
import com.fieldcapture.glasses.DatGlassesDevice
import com.fieldcapture.glasses.DatPlatform
import com.fieldcapture.glasses.MockGlassesController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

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

  val mockGlasses: MockGlassesController by lazy { MockGlassesController(context) }

  val glasses: DatGlassesDevice by lazy { DatGlassesDevice(appScope) }

  private var platformReady = false

  /** Call once the Bluetooth permissions are granted. Idempotent. */
  fun initializeGlassesPlatform() {
    if (platformReady) return
    platformReady = true
    if (useMockGlasses) mockGlasses.enable() else DatPlatform.initialize(context)
    glasses.startObserving()
  }
}

val Context.appContainer: AppContainer
  get() = (applicationContext as FieldCaptureApp).container

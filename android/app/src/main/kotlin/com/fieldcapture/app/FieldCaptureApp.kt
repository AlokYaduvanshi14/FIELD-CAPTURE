package com.fieldcapture.app

import android.app.Application
import android.content.Context
import android.Manifest
import android.content.pm.PackageManager
import com.fieldcapture.app.capture.CaptureCoordinator
import com.fieldcapture.app.capture.EvidenceStore
import com.fieldcapture.app.data.FieldCaptureDatabase
import com.fieldcapture.app.voice.AndroidSpeechSource
import com.fieldcapture.app.voice.InjectedSpeechSource
import com.fieldcapture.app.voice.VoiceRouter
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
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

  val evidence: EvidenceStore by lazy { EvidenceStore(File(context.filesDir, "evidence")) }

  val captures: CaptureCoordinator by lazy {
    CaptureCoordinator(glasses, walkthrough, database.captureDao(), evidence, announcer)
  }

  /** Phone microphone. See AndroidSpeechSource for why not the glasses mic. */
  val speech: AndroidSpeechSource by lazy { AndroidSpeechSource(context, appScope) }

  /** Typed commands from the debug panel; also used by instrumented tests. */
  val typedCommands = InjectedSpeechSource()

  val voice: VoiceRouter by lazy {
    VoiceRouter(
        appScope,
        listOf(speech, typedCommands),
        walkthrough,
        captures,
        database.captureDao(),
        announcer,
        canStartWalkthrough = { glasses.isCameraPermitted() },
    )
  }

  /** True while an activity of ours is visible. */
  val inForeground = MutableStateFlow(false)

  fun hasMicPermission(): Boolean =
      context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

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
    startVoice()
  }

  /**
   * Listen while the app is on screen (so "start walk-through" works hands-free) or while a
   * walk-through is open (the foreground service keeps the mic allowed). Never otherwise: nobody
   * should have an always-on microphone in their pocket after the job is done.
   */
  private fun startVoice() {
    voice // create the router so it subscribes to the speech sources
    appScope.launch {
      combine(inForeground, walkthrough.state) { visible, walk -> visible || walk.isOpen }
          .distinctUntilChanged()
          .collect { listen -> if (listen && hasMicPermission()) speech.start() else speech.stop() }
    }
    appScope.launch { announcer.speaking.collect { speech.setMuted(it) } }
  }
}

val Context.appContainer: AppContainer
  get() = (applicationContext as FieldCaptureApp).container

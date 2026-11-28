package com.fieldcapture.app

import android.Manifest
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.RadioButtonChecked
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.compose.runtime.collectAsState
import com.fieldcapture.app.ui.CapturesScreen
import com.fieldcapture.app.ui.DeviceConnectionScreen
import com.fieldcapture.app.ui.DiagnosticsScreen
import com.fieldcapture.app.ui.InsightsViewModel
import com.fieldcapture.app.ui.JobScreen
import com.fieldcapture.app.ui.SyncPill
import com.fieldcapture.app.ui.DeviceViewModel
import com.fieldcapture.app.ui.HomeScreen
import com.fieldcapture.app.ui.SessionScreen
import com.fieldcapture.app.ui.SessionViewModel
import com.fieldcapture.glasses.DatPlatform
import com.fieldcapture.glasses.GlassesCameraPermissionContract
import kotlinx.coroutines.launch

private enum class Tab(val label: String, val icon: ImageVector) {
  HOME("Home", Icons.Filled.Home),
  SESSION("Session", Icons.Filled.RadioButtonChecked),
  CAPTURES("Captures", Icons.Filled.PhotoLibrary),
  DEVICE("Device", Icons.Filled.Settings),
  DIAGNOSTICS("Diagnostics", Icons.Filled.Insights),
}

class MainActivity : ComponentActivity() {
  private val container by lazy { appContainer }

  private val factory =
      object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            when (modelClass) {
              DeviceViewModel::class.java -> DeviceViewModel(container)
              SessionViewModel::class.java -> SessionViewModel(container)
              InsightsViewModel::class.java -> InsightsViewModel(container)
              else -> error("Unknown ViewModel $modelClass")
            } as T
      }
  private val deviceViewModel by lazy { ViewModelProvider(this, factory)[DeviceViewModel::class.java] }
  private val sessionViewModel by lazy { ViewModelProvider(this, factory)[SessionViewModel::class.java] }
  private val insightsViewModel by lazy { ViewModelProvider(this, factory)[InsightsViewModel::class.java] }
  private var openJobId by mutableStateOf<String?>(null)

  private var selectedTab by mutableStateOf(Tab.HOME)

  // Android runtime permissions: Bluetooth for DAT; camera because Mock Device Kit feeds the phone
  // camera in as the glasses camera; notifications for the walk-through's ongoing notification.
  private val androidPermissions =
      registerForActivityResult(RequestMultiplePermissions()) { results ->
        val optional = setOf(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.RECORD_AUDIO)
        val denied = results.filterValues { !it }.keys - optional
        if (denied.isEmpty()) container.initializeGlassesPlatform()
        else deviceViewModel.addLog("permissions denied: ${denied.joinToString()}")
      }

  // DAT camera permission (Meta AI app on real glasses; simulated by MDK).
  private val glassesCameraPermission =
      registerForActivityResult(GlassesCameraPermissionContract()) { granted ->
        if (granted) beginWalkthrough() else deviceViewModel.addLog("glasses camera permission denied")
      }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    // A tech walking a site never touches the phone, and DAT pauses raw frames when the app is
    // backgrounded, so keep the screen on while FieldCapture is in front.
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    setContent {
      MaterialTheme {
        Scaffold(
            modifier = Modifier.fillMaxSize().safeDrawingPadding(),
            bottomBar = {
              NavigationBar {
                Tab.entries.forEach { tab ->
                  NavigationBarItem(
                      selected = selectedTab == tab,
                      onClick = { selectedTab = tab },
                      icon = { Icon(tab.icon, contentDescription = tab.label) },
                      label = { Text(tab.label) },
                  )
                }
              }
            },
        ) { padding ->
          Box(Modifier.padding(padding)) {
            val jobId = openJobId
            if (jobId != null) {
              JobScreen(insightsViewModel, onBack = {
                openJobId = null
                insightsViewModel.closeRecord()
              })
              return@Box
            }
            when (selectedTab) {
              Tab.HOME ->
                  HomeScreen(
                      sessionViewModel,
                      onStartWalkthrough = ::startWalkthrough,
                      onOpenSession = { selectedTab = Tab.SESSION },
                      onOpenJob = { id ->
                        openJobId = id
                        insightsViewModel.loadRecord(id)
                      },
                      syncStatus = {
                        val counts = insightsViewModel.counts.collectAsState().value
                        val online = insightsViewModel.online.collectAsState().value
                        SyncPill(online, counts?.pending ?: 0, counts?.failed ?: 0)
                      },
                  )
              Tab.CAPTURES -> CapturesScreen(insightsViewModel)
              Tab.DIAGNOSTICS -> DiagnosticsScreen(insightsViewModel)
              Tab.SESSION -> SessionScreen(sessionViewModel, onStartWalkthrough = ::startWalkthrough)
              Tab.DEVICE -> DeviceConnectionScreen(deviceViewModel, onRegister = { DatPlatform.startRegistration(this@MainActivity) })
            }
          }
        }
      }
    }
  }

  override fun onStop() {
    container.inForeground.value = false
    super.onStop()
  }

  override fun onStart() {
    super.onStart()
    container.inForeground.value = true
    androidPermissions.launch(
        DatPlatform.requiredAndroidPermissions +
            Manifest.permission.CAMERA +
            Manifest.permission.RECORD_AUDIO +
            Manifest.permission.POST_NOTIFICATIONS,
    )
  }

  private fun startWalkthrough() {
    lifecycleScope.launch {
      if (container.glasses.isCameraPermitted()) beginWalkthrough() else glassesCameraPermission.launch(Unit)
    }
  }

  private fun beginWalkthrough() {
    container.walkthrough.start()
    selectedTab = Tab.SESSION
  }
}

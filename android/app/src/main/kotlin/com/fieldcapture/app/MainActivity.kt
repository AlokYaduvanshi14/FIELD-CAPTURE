package com.fieldcapture.app

import android.Manifest
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.fieldcapture.app.ui.DeviceConnectionScreen
import com.fieldcapture.app.ui.DeviceViewModel
import com.fieldcapture.glasses.DatPlatform
import com.fieldcapture.glasses.GlassesCameraPermissionContract
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
  private val container by lazy { appContainer }

  private val viewModel: DeviceViewModel by lazy {
    ViewModelProvider(
        this,
        object : ViewModelProvider.Factory {
          @Suppress("UNCHECKED_CAST")
          override fun <T : ViewModel> create(modelClass: Class<T>): T = DeviceViewModel(container) as T
        },
    )[DeviceViewModel::class.java]
  }

  // Step 1: Android runtime permissions. Bluetooth for DAT; camera because Mock Device Kit feeds
  // the phone camera in as the glasses camera.
  private val androidPermissions =
      registerForActivityResult(RequestMultiplePermissions()) { results ->
        val denied = results.filterValues { !it }.keys
        if (denied.isEmpty()) {
          container.initializeGlassesPlatform()
        } else {
          viewModel.addLog("permissions denied: ${denied.joinToString()}")
        }
      }

  // Step 2: DAT camera permission (Meta AI app on real glasses; simulated by MDK).
  private val glassesCameraPermission =
      registerForActivityResult(GlassesCameraPermissionContract()) { granted ->
        if (granted) viewModel.startSession() else viewModel.addLog("glasses camera permission denied")
      }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    // A tech walking a site never touches the phone, and DAT pauses raw frames when the app is
    // backgrounded, so keep the screen on while FieldCapture is in front.
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    setContent {
      MaterialTheme {
        Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
          DeviceConnectionScreen(
              viewModel = viewModel,
              onStartSession = ::startSessionWithPermission,
              onRegister = { DatPlatform.startRegistration(this) },
          )
        }
      }
    }
  }

  override fun onStart() {
    super.onStart()
    androidPermissions.launch(DatPlatform.requiredAndroidPermissions + Manifest.permission.CAMERA)
  }

  private fun startSessionWithPermission() {
    lifecycleScope.launch {
      if (viewModel.isCameraPermitted()) viewModel.startSession()
      else glassesCameraPermission.launch(Unit)
    }
  }
}

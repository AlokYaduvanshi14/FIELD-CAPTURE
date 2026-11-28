package com.fieldcapture.glasses

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContract
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus

/** App-level DAT entry points, so the app module never imports Meta SDK types. */
object DatPlatform {
  /** Android runtime permissions DAT needs before `Wearables.initialize`. */
  val requiredAndroidPermissions =
      arrayOf(android.Manifest.permission.BLUETOOTH, android.Manifest.permission.BLUETOOTH_CONNECT)

  /** Real-glasses path. With Mock Device Kit, [MockGlassesController.enable] initializes instead. */
  fun initialize(context: Context) {
    Wearables.initialize(context)
  }

  /** Opens the Meta AI app to connect FieldCapture (real glasses, Developer Mode). */
  fun startRegistration(activity: Activity) {
    Wearables.startRegistration(activity)
  }
}

/**
 * Asks for the DAT camera permission through the Meta AI app (or MDK's simulated grant).
 * Output: true when granted.
 */
class GlassesCameraPermissionContract : ActivityResultContract<Unit, Boolean>() {
  private val delegate = Wearables.RequestPermissionContract()

  override fun createIntent(context: Context, input: Unit): Intent =
      delegate.createIntent(context, Permission.CAMERA)

  override fun parseResult(resultCode: Int, intent: Intent?): Boolean =
      delegate.parseResult(resultCode, intent).getOrDefault(PermissionStatus.Denied) ==
          PermissionStatus.Granted
}

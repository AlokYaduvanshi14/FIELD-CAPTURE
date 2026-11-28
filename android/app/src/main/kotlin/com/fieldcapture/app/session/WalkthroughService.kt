package com.fieldcapture.app.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import com.fieldcapture.app.MainActivity
import com.fieldcapture.app.appContainer
import com.fieldcapture.core.session.WalkPhase
import com.fieldcapture.core.session.WalkState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps the process (session state machine, reconnect timers, and in the
 * next phase the microphone) alive while a walk-through is open and the screen is off or another
 * app is in front. The ongoing notification doubles as a glove-friendly remote: pause, resume and
 * end from the lock screen.
 *
 * Not covered: DAT stops delivering *raw* frames in the background whatever we do, so live quality
 * checks need the app in front. See docs/decisions.md.
 */
class WalkthroughService : Service() {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

  override fun onCreate() {
    super.onCreate()
    val manager = getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(
        NotificationChannel(CHANNEL_ID, "Walk-through", NotificationManager.IMPORTANCE_LOW),
    )
    val controller = appContainer.walkthrough
    startForeground(NOTIFICATION_ID, notification(controller.state.value), serviceTypes())
    scope.launch {
      controller.state.collect { state ->
        if (state.phase == WalkPhase.STOPPED) {
          stopForeground(STOP_FOREGROUND_REMOVE)
          stopSelf()
        } else {
          manager.notify(NOTIFICATION_ID, notification(state))
        }
      }
    }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val controller = appContainer.walkthrough
    when (intent?.action) {
      ACTION_PAUSE -> controller.pause()
      ACTION_RESUME -> controller.resume()
      ACTION_STOP -> controller.stop()
    }
    // If the process dies, don't restart silently; the next launch restores from the journal.
    return START_NOT_STICKY
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onDestroy() {
    scope.cancel()
    super.onDestroy()
  }

  private fun serviceTypes(): Int {
    var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
    // Mock Device Kit reads the phone camera inside our process.
    if (appContainer.useMockGlasses) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
    // Voice commands keep working with the screen off. Only declared when granted, or
    // startForeground throws.
    if (appContainer.hasMicPermission()) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    return types
  }

  private fun notification(state: WalkState): Notification {
    val open =
        PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
    val builder =
        Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("FieldCapture · ${label(state)}")
            .setContentText(detail(state))
            .setOngoing(true)
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_SERVICE)
    when (state.phase) {
      WalkPhase.ACTIVE,
      WalkPhase.CONNECTING,
      WalkPhase.RECONNECTING -> builder.addAction(action("Pause", ACTION_PAUSE))
      WalkPhase.PAUSED,
      WalkPhase.SUSPENDED -> builder.addAction(action("Resume", ACTION_RESUME))
      else -> Unit
    }
    builder.addAction(action("End", ACTION_STOP))
    return builder.build()
  }

  private fun action(title: String, action: String): Notification.Action {
    val intent =
        PendingIntent.getService(
            this, action.hashCode(), Intent(this, WalkthroughService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE,
        )
    return Notification.Action.Builder(null, title, intent).build()
  }

  companion object {
    private const val CHANNEL_ID = "walkthrough"
    private const val NOTIFICATION_ID = 1
    private const val ACTION_PAUSE = "com.fieldcapture.PAUSE"
    private const val ACTION_RESUME = "com.fieldcapture.RESUME"
    private const val ACTION_STOP = "com.fieldcapture.STOP"

    fun start(context: Context) {
      context.startForegroundService(Intent(context, WalkthroughService::class.java))
    }

    fun label(state: WalkState): String =
        when (state.phase) {
          WalkPhase.IDLE -> "Idle"
          WalkPhase.CONNECTING -> "Connecting"
          WalkPhase.ACTIVE -> "Recording"
          WalkPhase.PAUSED -> "Paused"
          WalkPhase.RECONNECTING -> "Reconnecting"
          WalkPhase.SUSPENDED -> "Waiting to resume"
          WalkPhase.STOPPED -> "Ended"
        }

    fun detail(state: WalkState): String =
        when (state.phase) {
          WalkPhase.RECONNECTING -> "Glasses lost (${state.lastDropReason}). Attempt ${state.reconnectAttempt}."
          WalkPhase.PAUSED -> "Paused from the ${state.pausedBy?.name?.lowercase() ?: "app"}."
          WalkPhase.SUSPENDED -> "Say resume or tap Resume."
          WalkPhase.ACTIVE -> "Glasses streaming."
          else -> ""
        }
  }
}

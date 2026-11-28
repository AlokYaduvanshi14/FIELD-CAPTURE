package com.fieldcapture.app.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.fieldcapture.app.appContainer
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * WorkManager runs sync passes only when there's a network, survives process death, and wakes the
 * app for retries scheduled hours later. Two unique work names: "now" (KEEP: never stack) and
 * "later" (REPLACE: always the latest retry time).
 */
class SyncScheduler(private val context: Context) : SyncKicker {
  private val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

  override fun kick() {
    WorkManager.getInstance(context)
        .enqueueUniqueWork(
            NOW,
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build(),
        )
  }

  fun later(delayMs: Long) {
    WorkManager.getInstance(context)
        .enqueueUniqueWork(
            LATER,
            ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(constraints)
                .setInitialDelay(delayMs.coerceAtLeast(1_000), TimeUnit.MILLISECONDS)
                .build(),
        )
  }

  private companion object {
    const val NOW = "fieldcapture-sync-now"
    const val LATER = "fieldcapture-sync-later"
  }
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
  override suspend fun doWork(): Result {
    val container = applicationContext.appContainer
    container.sync.runOnce()
    container.sync.nextDueAt()?.let { next ->
      val delay = next - System.currentTimeMillis()
      Log.i("FieldCapture:Sync", "Next retry in ${delay / 1000}s")
      container.syncScheduler.later(delay)
    }
    return Result.success()
  }
}

/** Online/offline indicator for the UI. (WorkManager does its own gating for uploads.) */
class NetworkMonitor(context: Context) {
  private val manager = context.getSystemService(ConnectivityManager::class.java)
  private val _online = MutableStateFlow(isOnlineNow())
  val online: StateFlow<Boolean> = _online.asStateFlow()

  init {
    manager.registerDefaultNetworkCallback(
        object : ConnectivityManager.NetworkCallback() {
          override fun onAvailable(network: Network) {
            _online.value = true
          }

          override fun onLost(network: Network) {
            _online.value = isOnlineNow()
          }

          override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            _online.value = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
          }
        },
    )
  }

  private fun isOnlineNow(): Boolean =
      manager.getNetworkCapabilities(manager.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
}

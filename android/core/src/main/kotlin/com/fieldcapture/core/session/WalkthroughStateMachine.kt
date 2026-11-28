package com.fieldcapture.core.session

import com.fieldcapture.core.glasses.GlassesSessionStatus
import com.fieldcapture.core.glasses.SessionPhase
import com.fieldcapture.core.glasses.StopReason

/**
 * A walk-through is the technician's job visit. It outlives individual glasses sessions: DAT
 * sessions are terminal once STOPPED, so every disconnect ends one DAT session, and recovery starts
 * a new one inside the same walk-through.
 *
 * This is a pure reducer: (state, event) -> (state, effects). It does no I/O, so every lifecycle
 * edge case (drop during connect, pause while reconnecting, tap-and-hold on the glasses, process
 * death) is a plain unit test. `WalkthroughController` in the app executes the effects.
 */
object WalkthroughStateMachine {

  fun reduce(state: WalkState, event: WalkEvent): Transition {
    // Track the glasses' own state and link, whatever phase we are in.
    val tracked =
        when (event) {
          is WalkEvent.GlassesChanged -> state.copy(glassesPhase = event.status.phase)
          is WalkEvent.AvailabilityChanged -> state.copy(deviceConnected = event.connected)
          else -> state
        }
    return when (tracked.phase) {
      WalkPhase.IDLE -> idle(tracked, event)
      WalkPhase.CONNECTING -> connecting(tracked, event)
      WalkPhase.ACTIVE -> active(tracked, event)
      WalkPhase.PAUSED -> paused(tracked, event)
      WalkPhase.RECONNECTING -> reconnecting(tracked, event)
      WalkPhase.SUSPENDED -> suspended(tracked, event)
      WalkPhase.STOPPED -> Transition(tracked) // terminal
    }
  }

  private fun idle(s: WalkState, e: WalkEvent): Transition =
      when (e) {
        WalkEvent.StartRequested ->
            Transition(
                s.copy(phase = WalkPhase.CONNECTING, connectReason = ConnectReason.INITIAL),
                WalkEffect.StartGlasses,
                WalkEffect.Record(JournalType.WALK_STARTED),
            )
        // App relaunched with an unfinished walk-through. Never restart the camera on its own:
        // wait for the technician to say "resume".
        WalkEvent.Restored ->
            Transition(
                s.copy(phase = WalkPhase.SUSPENDED),
                WalkEffect.Record(JournalType.APP_RESTORED),
                WalkEffect.Announce(Messages.RESTORED),
            )
        else -> Transition(s)
      }

  private fun connecting(s: WalkState, e: WalkEvent): Transition =
      when (e) {
        is WalkEvent.GlassesChanged ->
            when (e.status.phase) {
              SessionPhase.STREAMING -> becomeActive(s)
              // DAT ignores resume() until the session has confirmed PAUSED. If a quick
              // pause-then-resume beat the confirmation, the late PAUSED lands here: resume again
              // instead of reading it as a pause from the glasses.
              SessionPhase.PAUSED ->
                  if (s.connectReason == ConnectReason.RESUME) Transition(s, WalkEffect.ResumeGlasses)
                  else pausedByGlasses(s)
              SessionPhase.STOPPED -> glassesStopped(s, e.status)
              else -> Transition(s)
            }
        WalkEvent.PauseRequested ->
            Transition(
                s.copy(phase = WalkPhase.PAUSED, pausedBy = PauseSource.USER),
                WalkEffect.StopGlasses,
                WalkEffect.Record(JournalType.PAUSED, "user"),
            )
        WalkEvent.StopRequested -> stop(s)
        else -> Transition(s)
      }

  private fun active(s: WalkState, e: WalkEvent): Transition =
      when (e) {
        WalkEvent.PauseRequested ->
            Transition(
                s.copy(phase = WalkPhase.PAUSED, pausedBy = PauseSource.USER),
                WalkEffect.PauseGlasses,
                WalkEffect.Record(JournalType.PAUSED, "user"),
                WalkEffect.Announce(Messages.PAUSED),
            )
        is WalkEvent.GlassesChanged ->
            when (e.status.phase) {
              SessionPhase.PAUSED -> pausedByGlasses(s)
              SessionPhase.STOPPED -> glassesStopped(s, e.status)
              else -> Transition(s)
            }
        WalkEvent.StopRequested -> stop(s)
        else -> Transition(s)
      }

  private fun paused(s: WalkState, e: WalkEvent): Transition =
      when (e) {
        WalkEvent.ResumeRequested ->
            Transition(
                s.copy(phase = WalkPhase.CONNECTING, pausedBy = null, connectReason = ConnectReason.RESUME),
                if (s.glassesPhase == SessionPhase.PAUSED) WalkEffect.ResumeGlasses else WalkEffect.StartGlasses,
                WalkEffect.Record(JournalType.RESUMED, "user"),
            )
        is WalkEvent.GlassesChanged ->
            when (e.status.phase) {
              // A tap on the glasses resumes, whoever paused.
              SessionPhase.STREAMING ->
                  Transition(
                      s.copy(phase = WalkPhase.ACTIVE, pausedBy = null),
                      WalkEffect.Record(JournalType.RESUMED, "glasses"),
                      WalkEffect.Announce(Messages.RESUMED),
                  )
              // Stopped while paused: our own stop (pause during connect) is expected; a drop is
              // logged, and the next resume opens a new session.
              SessionPhase.STOPPED ->
                  if (e.status.stopReason == StopReason.REQUESTED) Transition(s)
                  else
                      Transition(
                          s.copy(lastDropReason = e.status.stopReason),
                          WalkEffect.Record(JournalType.DEVICE_LOST, e.status.stopReason?.name),
                          WalkEffect.Announce(Messages.dropWhilePaused(e.status.stopReason)),
                      )
              else -> Transition(s)
            }
        WalkEvent.StopRequested -> stop(s)
        else -> Transition(s)
      }

  private fun reconnecting(s: WalkState, e: WalkEvent): Transition =
      when (e) {
        is WalkEvent.AvailabilityChanged ->
            if (e.connected) retryNow(s) else Transition(s)
        WalkEvent.ReconnectTimer ->
            if (s.deviceConnected) retryNow(s)
            else {
              // Glasses still unreachable: wait longer before checking again.
              val attempt = s.reconnectAttempt + 1
              Transition(
                  s.copy(reconnectAttempt = attempt),
                  WalkEffect.ScheduleReconnect(ReconnectBackoff.delayMs(attempt)),
              )
            }
        WalkEvent.PauseRequested ->
            Transition(
                s.copy(phase = WalkPhase.PAUSED, pausedBy = PauseSource.USER, reconnectAttempt = 0),
                WalkEffect.CancelReconnect,
                WalkEffect.Record(JournalType.PAUSED, "user"),
                WalkEffect.Announce(Messages.PAUSED),
            )
        WalkEvent.StopRequested -> stop(s)
        else -> Transition(s)
      }

  private fun suspended(s: WalkState, e: WalkEvent): Transition =
      when (e) {
        WalkEvent.ResumeRequested ->
            Transition(
                s.copy(phase = WalkPhase.CONNECTING, connectReason = ConnectReason.RESUME),
                WalkEffect.StartGlasses,
                WalkEffect.Record(JournalType.RESUMED, "user"),
            )
        WalkEvent.StopRequested -> stop(s)
        else -> Transition(s)
      }

  private fun becomeActive(s: WalkState): Transition {
    val (type, message) =
        when (s.connectReason) {
          ConnectReason.INITIAL -> JournalType.GLASSES_CONNECTED to Messages.CONNECTED
          ConnectReason.RESUME -> JournalType.GLASSES_CONNECTED to Messages.RESUMED
          ConnectReason.RECONNECT -> JournalType.RECONNECTED to Messages.RECONNECTED
        }
    return Transition(
        s.copy(phase = WalkPhase.ACTIVE, reconnectAttempt = 0),
        WalkEffect.Record(type, if (s.connectReason == ConnectReason.RECONNECT) "attempt ${s.reconnectAttempt}" else null),
        WalkEffect.Announce(message),
    )
  }

  private fun pausedByGlasses(s: WalkState) =
      Transition(
          s.copy(phase = WalkPhase.PAUSED, pausedBy = PauseSource.GLASSES),
          WalkEffect.Record(JournalType.PAUSED, "glasses"),
          WalkEffect.Announce(Messages.PAUSED_ON_GLASSES),
      )

  private fun glassesStopped(s: WalkState, status: GlassesSessionStatus): Transition =
      when (status.stopReason) {
        // Only our own stop() reports REQUESTED, and we leave ACTIVE/CONNECTING before calling it.
        StopReason.REQUESTED -> stop(s)
        // Tap-and-hold, or another experience took the camera. Could be deliberate, so don't
        // fight it with automatic reconnects; keep the walk open and wait for "resume".
        StopReason.ENDED_ON_GLASSES ->
            Transition(
                s.copy(phase = WalkPhase.SUSPENDED, lastDropReason = status.stopReason),
                WalkEffect.Record(JournalType.SUSPENDED, status.stopReason.name),
                WalkEffect.Announce(Messages.SUSPENDED),
            )
        else -> {
          val attempt = s.reconnectAttempt + 1
          val firstDrop = s.phase != WalkPhase.CONNECTING || s.connectReason != ConnectReason.RECONNECT
          val effects =
              buildList {
                if (firstDrop) {
                  add(WalkEffect.Record(JournalType.DEVICE_LOST, status.stopReason?.name ?: status.detail))
                  add(WalkEffect.Announce(Messages.drop(status.stopReason)))
                } else {
                  add(WalkEffect.Record(JournalType.RECONNECT_FAILED, "attempt ${s.reconnectAttempt}: ${status.stopReason}"))
                }
                add(WalkEffect.ScheduleReconnect(ReconnectBackoff.delayMs(attempt)))
              }
          Transition(
              s.copy(phase = WalkPhase.RECONNECTING, reconnectAttempt = attempt, lastDropReason = status.stopReason),
              effects,
          )
        }
      }

  private fun retryNow(s: WalkState) =
      Transition(
          s.copy(phase = WalkPhase.CONNECTING, connectReason = ConnectReason.RECONNECT),
          WalkEffect.CancelReconnect,
          WalkEffect.StartGlasses,
          WalkEffect.Record(JournalType.RECONNECT_ATTEMPT, "attempt ${s.reconnectAttempt}"),
      )

  private fun stop(s: WalkState) =
      Transition(
          s.copy(phase = WalkPhase.STOPPED, pausedBy = null),
          buildList {
            if (s.phase == WalkPhase.RECONNECTING) add(WalkEffect.CancelReconnect)
            if (s.glassesPhase.isAlive()) add(WalkEffect.StopGlasses)
            add(WalkEffect.Record(JournalType.WALK_STOPPED))
            add(WalkEffect.Announce(Messages.STOPPED))
          },
      )

  private fun SessionPhase.isAlive() =
      this == SessionPhase.CONNECTING || this == SessionPhase.STREAMING || this == SessionPhase.PAUSED
}

enum class WalkPhase { IDLE, CONNECTING, ACTIVE, PAUSED, RECONNECTING, SUSPENDED, STOPPED }

enum class PauseSource { USER, GLASSES }

enum class ConnectReason { INITIAL, RESUME, RECONNECT }

data class WalkState(
    val phase: WalkPhase = WalkPhase.IDLE,
    val pausedBy: PauseSource? = null,
    val connectReason: ConnectReason = ConnectReason.INITIAL,
    /** Consecutive failed reconnect checks; drives the backoff. 0 when connected. */
    val reconnectAttempt: Int = 0,
    val lastDropReason: StopReason? = null,
    /** Last phase reported by the glasses adapter. */
    val glassesPhase: SessionPhase = SessionPhase.IDLE,
    val deviceConnected: Boolean = false,
) {
  /** A walk-through that is open: captures and notes belong to it. */
  val isOpen: Boolean
    get() = phase != WalkPhase.IDLE && phase != WalkPhase.STOPPED

  /** The glasses camera is usable right now. */
  val canCapturePhoto: Boolean
    get() = phase == WalkPhase.ACTIVE
}

sealed interface WalkEvent {
  data object StartRequested : WalkEvent

  data object PauseRequested : WalkEvent

  data object ResumeRequested : WalkEvent

  data object StopRequested : WalkEvent

  data object ReconnectTimer : WalkEvent

  /** The app restarted and found this walk-through unfinished in the journal. */
  data object Restored : WalkEvent

  data class GlassesChanged(val status: GlassesSessionStatus) : WalkEvent

  data class AvailabilityChanged(val connected: Boolean) : WalkEvent
}

sealed interface WalkEffect {
  data object StartGlasses : WalkEffect

  data object PauseGlasses : WalkEffect

  data object ResumeGlasses : WalkEffect

  data object StopGlasses : WalkEffect

  data class ScheduleReconnect(val delayMs: Long) : WalkEffect

  data object CancelReconnect : WalkEffect

  /** Spoken to the technician (TTS). They are not looking at the phone. */
  data class Announce(val message: String) : WalkEffect

  /** Appended to the session journal; becomes `session.pauses/disconnects` in the job record. */
  data class Record(val type: JournalType, val detail: String? = null) : WalkEffect
}

enum class JournalType {
  WALK_STARTED,
  GLASSES_CONNECTED,
  PAUSED,
  RESUMED,
  DEVICE_LOST,
  RECONNECT_ATTEMPT,
  RECONNECT_FAILED,
  RECONNECTED,
  SUSPENDED,
  APP_RESTORED,
  WALK_STOPPED,
}

data class Transition(val state: WalkState, val effects: List<WalkEffect> = emptyList()) {
  constructor(state: WalkState, vararg effects: WalkEffect) : this(state, effects.toList())
}

/** 1 s, 2 s, 4 s, 8 s, 16 s, then every 30 s. Fast first retries cover brief Bluetooth blips. */
object ReconnectBackoff {
  const val MAX_DELAY_MS = 30_000L

  fun delayMs(attempt: Int): Long {
    require(attempt >= 1) { "attempt starts at 1" }
    val shift = (attempt - 1).coerceAtMost(15)
    return (1_000L shl shift).coerceAtMost(MAX_DELAY_MS)
  }
}

/** Short, spoken. Written for someone in gloves in an attic, not for a screen. */
object Messages {
  const val CONNECTED = "Glasses connected. Ready to capture."
  const val RESUMED = "Resumed."
  const val RECONNECTED = "Glasses reconnected. Ready to capture."
  const val PAUSED = "Paused."
  const val PAUSED_ON_GLASSES = "Paused from the glasses."
  const val SUSPENDED = "The glasses ended the session. Say resume to continue."
  const val RESTORED = "Your unfinished walk-through was restored. Say resume to continue."
  const val STOPPED = "Walk-through ended."

  fun drop(reason: StopReason?): String =
      when (reason) {
        StopReason.HINGE_CLOSED -> "Glasses folded or taken off. Put them back on to continue."
        StopReason.THERMAL -> "Glasses are too hot. Capture resumes when they cool down."
        StopReason.BATTERY -> "Glasses battery is low. Reconnecting."
        else -> "Glasses disconnected. Reconnecting. You can still dictate notes."
      }

  fun dropWhilePaused(reason: StopReason?): String =
      if (reason == StopReason.HINGE_CLOSED) "Glasses folded. Say resume when they are back on."
      else "Glasses disconnected while paused."
}

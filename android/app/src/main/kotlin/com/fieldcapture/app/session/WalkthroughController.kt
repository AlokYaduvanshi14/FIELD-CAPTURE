package com.fieldcapture.app.session

import android.util.Log
import com.fieldcapture.app.data.JobEntity
import com.fieldcapture.app.data.SessionDao
import com.fieldcapture.app.data.SessionEventEntity
import com.fieldcapture.app.data.WalkthroughEntity
import com.fieldcapture.core.glasses.DeviceAvailability
import com.fieldcapture.core.glasses.GlassesDevice
import com.fieldcapture.core.session.WalkEffect
import com.fieldcapture.core.session.WalkEvent
import com.fieldcapture.core.session.WalkPhase
import com.fieldcapture.core.session.WalkState
import com.fieldcapture.core.session.WalkthroughStateMachine
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Told after the journal for a job has been written (so sync can upload it). */
fun interface WalkthroughListener {
  suspend fun onJournalWritten(jobId: String, phase: WalkPhase)
}

/** Spoken feedback. TTS in the app; a recorder in tests. */
fun interface Announcer {
  fun say(message: String)
}

/**
 * Runs [WalkthroughStateMachine] against the real world: the glasses, the journal and the
 * speaker. Every input (button, voice command later, glasses event, timer) goes through one
 * channel and is reduced one at a time, so glasses callbacks can never re-enter a transition
 * halfway through.
 */
class WalkthroughController(
    private val scope: CoroutineScope,
    private val glasses: GlassesDevice,
    private val dao: SessionDao,
    private val announcer: Announcer,
    private val clock: () -> Long = System::currentTimeMillis,
    private val listener: WalkthroughListener? = null,
) {
  data class Ids(val jobId: String, val walkthroughId: String)

  private sealed interface Command {
    data class Event(val event: WalkEvent) : Command

    data class Begin(val title: String) : Command

    data class Restore(val walkthrough: WalkthroughEntity) : Command
  }

  private val _state = MutableStateFlow(WalkState())
  val state: StateFlow<WalkState> = _state.asStateFlow()

  private val _ids = MutableStateFlow<Ids?>(null)
  val ids: StateFlow<Ids?> = _ids.asStateFlow()

  private val _lastAnnouncement = MutableStateFlow<String?>(null)
  val lastAnnouncement: StateFlow<String?> = _lastAnnouncement.asStateFlow()

  private val commands = Channel<Command>(Channel.UNLIMITED)
  // Journal writes run in order on one IO coroutine: the walk-through row must exist before its
  // events (foreign key), and event order is the record of what happened.
  private val writes = Channel<suspend () -> Unit>(Channel.UNLIMITED)
  private var reconnectJob: Job? = null

  init {
    scope.launch { for (command in commands) process(command) }
    scope.launch(Dispatchers.IO) {
      for (write in writes) {
        try {
          write()
        } catch (e: Exception) {
          Log.e(TAG, "Journal write failed", e)
        }
      }
    }
    scope.launch { glasses.session.collect { send(WalkEvent.GlassesChanged(it)) } }
    scope.launch {
      glasses.availability.collect { send(WalkEvent.AvailabilityChanged(it is DeviceAvailability.Connected)) }
    }
  }

  /** Opens a new job and walk-through, then connects the glasses. No-op if one is open. */
  fun start(title: String = defaultTitle()) {
    commands.trySend(Command.Begin(title))
  }

  fun pause() = send(WalkEvent.PauseRequested)

  fun resume() = send(WalkEvent.ResumeRequested)

  fun stop() = send(WalkEvent.StopRequested)

  /** On launch: reopen the most recent unfinished walk-through, if any. Returns true if found. */
  suspend fun restoreUnfinished(): Boolean {
    val unfinished = withContext(Dispatchers.IO) { dao.latestUnfinished() } ?: return false
    commands.trySend(Command.Restore(unfinished))
    return true
  }

  private fun send(event: WalkEvent) {
    commands.trySend(Command.Event(event))
  }

  private fun process(command: Command) {
    when (command) {
      is Command.Begin -> {
        if (_state.value.isOpen) return
        val now = clock()
        val ids = Ids(jobId = UUID.randomUUID().toString(), walkthroughId = UUID.randomUUID().toString())
        _ids.value = ids
        // Keep what we know about the glasses; forget the previous walk-through.
        _state.value = WalkState(glassesPhase = _state.value.glassesPhase, deviceConnected = _state.value.deviceConnected)
        writes.trySend {
          dao.createJobWithWalkthrough(
              JobEntity(ids.jobId, now, command.title),
              WalkthroughEntity(ids.walkthroughId, ids.jobId, now, null, WalkPhase.IDLE.name, now),
          )
        }
        apply(WalkEvent.StartRequested)
      }
      is Command.Restore -> {
        if (_state.value.isOpen) return
        _ids.value = Ids(command.walkthrough.jobId, command.walkthrough.id)
        apply(WalkEvent.Restored)
      }
      is Command.Event -> apply(command.event)
    }
  }

  private fun apply(event: WalkEvent) {
    val before = _state.value
    val transition = WalkthroughStateMachine.reduce(before, event)
    _state.value = transition.state
    if (transition.state.phase != before.phase) {
      Log.i(TAG, "${before.phase} -> ${transition.state.phase} on $event")
      persistPhase(transition.state.phase)
    }
    transition.effects.forEach(::execute)
    val ids = _ids.value
    if (listener != null && ids != null && (transition.state.phase != before.phase || transition.effects.any { it is WalkEffect.Record })) {
      val phase = transition.state.phase
      // Queued behind the journal writes above, so the listener sees them on disk.
      writes.trySend { listener.onJournalWritten(ids.jobId, phase) }
    }
  }

  private fun execute(effect: WalkEffect) {
    when (effect) {
      WalkEffect.StartGlasses -> glasses.startSession()
      WalkEffect.PauseGlasses -> glasses.pause()
      WalkEffect.ResumeGlasses -> glasses.resume()
      WalkEffect.StopGlasses -> glasses.stop()
      is WalkEffect.ScheduleReconnect -> {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
          delay(effect.delayMs)
          send(WalkEvent.ReconnectTimer)
        }
      }
      WalkEffect.CancelReconnect -> {
        reconnectJob?.cancel()
        reconnectJob = null
      }
      is WalkEffect.Announce -> {
        _lastAnnouncement.value = effect.message
        announcer.say(effect.message)
      }
      is WalkEffect.Record -> {
        val walkthroughId = _ids.value?.walkthroughId ?: return
        val at = clock()
        writes.trySend { dao.insertEvent(SessionEventEntity(walkthroughId = walkthroughId, at = at, type = effect.type.name, detail = effect.detail)) }
      }
    }
  }

  private fun persistPhase(phase: WalkPhase) {
    val walkthroughId = _ids.value?.walkthroughId ?: return
    val at = clock()
    writes.trySend { dao.updatePhase(walkthroughId, phase.name, at, if (phase == WalkPhase.STOPPED) at else null) }
  }

  private fun defaultTitle(): String =
      "Walk-through " + SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(clock()))

  private companion object {
    const val TAG = "FieldCapture:Walk"
  }
}

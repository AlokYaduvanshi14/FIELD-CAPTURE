package com.fieldcapture.core.session

import com.fieldcapture.core.glasses.GlassesSessionStatus
import com.fieldcapture.core.glasses.SessionPhase
import com.fieldcapture.core.glasses.StopReason
import com.fieldcapture.core.session.WalkEffect.Announce
import com.fieldcapture.core.session.WalkEffect.CancelReconnect
import com.fieldcapture.core.session.WalkEffect.PauseGlasses
import com.fieldcapture.core.session.WalkEffect.Record
import com.fieldcapture.core.session.WalkEffect.ResumeGlasses
import com.fieldcapture.core.session.WalkEffect.ScheduleReconnect
import com.fieldcapture.core.session.WalkEffect.StartGlasses
import com.fieldcapture.core.session.WalkEffect.StopGlasses
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WalkthroughStateMachineTest {

  // --- helpers -------------------------------------------------------------------------------

  private class Run(var state: WalkState = WalkState()) {
    val effects = mutableListOf<WalkEffect>()

    fun send(vararg events: WalkEvent): Run {
      events.forEach {
        val t = WalkthroughStateMachine.reduce(state, it)
        state = t.state
        effects += t.effects
      }
      return this
    }

    fun last(): List<WalkEffect> {
      val copy = effects.toList()
      effects.clear()
      return copy
    }
  }

  private fun glasses(phase: SessionPhase, reason: StopReason? = null) =
      WalkEvent.GlassesChanged(GlassesSessionStatus(phase, reason))

  private val streaming = glasses(SessionPhase.STREAMING)
  private val glassesPaused = glasses(SessionPhase.PAUSED)
  private fun stopped(reason: StopReason) = glasses(SessionPhase.STOPPED, reason)
  private val linkUp = WalkEvent.AvailabilityChanged(true)
  private val linkDown = WalkEvent.AvailabilityChanged(false)

  /** Walk-through started, glasses linked and streaming. */
  private fun activeRun(): Run =
      Run().send(linkUp, WalkEvent.StartRequested, glasses(SessionPhase.CONNECTING), streaming).also { it.last() }

  private fun List<WalkEffect>.records() = filterIsInstance<Record>().map { it.type }

  // --- start ---------------------------------------------------------------------------------

  @Test
  fun startOpensGlassesSessionAndAnnouncesWhenStreaming() {
    val run = Run().send(linkUp, WalkEvent.StartRequested)
    assertEquals(WalkPhase.CONNECTING, run.state.phase)
    assertEquals(listOf(StartGlasses, Record(JournalType.WALK_STARTED)), run.last())

    run.send(streaming)
    assertEquals(WalkPhase.ACTIVE, run.state.phase)
    assertTrue(run.state.canCapturePhoto)
    val effects = run.last()
    assertEquals(listOf(JournalType.GLASSES_CONNECTED), effects.records())
    assertTrue(Announce(Messages.CONNECTED) in effects)
  }

  @Test
  fun eventsBeforeStartAreIgnored() {
    val run = Run().send(WalkEvent.PauseRequested, WalkEvent.ResumeRequested, streaming)
    assertEquals(WalkPhase.IDLE, run.state.phase)
    assertTrue(run.last().isEmpty())
  }

  // --- pause / resume ------------------------------------------------------------------------

  @Test
  fun userPauseThenResumeReusesTheLiveGlassesSession() {
    val run = activeRun().send(WalkEvent.PauseRequested)
    assertEquals(WalkPhase.PAUSED, run.state.phase)
    assertEquals(PauseSource.USER, run.state.pausedBy)
    assertTrue(PauseGlasses in run.last())

    // The glasses confirm the pause; that must not be read as a second, glasses-side pause.
    run.send(glassesPaused)
    assertTrue(run.last().isEmpty())

    run.send(WalkEvent.ResumeRequested)
    assertEquals(WalkPhase.CONNECTING, run.state.phase)
    assertTrue(ResumeGlasses in run.last())

    run.send(streaming)
    assertEquals(WalkPhase.ACTIVE, run.state.phase)
    assertTrue(Announce(Messages.RESUMED) in run.last())
  }

  @Test
  fun quickPauseResumeReissuesResumeWhenThePauseConfirmationArrivesLate() {
    // Found on device: resume() sent before DAT confirmed PAUSED is ignored by the SDK.
    val run = activeRun().send(WalkEvent.PauseRequested, WalkEvent.ResumeRequested).also { it.last() }
    run.send(glassesPaused)
    assertEquals(WalkPhase.CONNECTING, run.state.phase)
    assertEquals(listOf<WalkEffect>(ResumeGlasses), run.last())
    run.send(streaming)
    assertEquals(WalkPhase.ACTIVE, run.state.phase)
  }

  @Test
  fun capTouchTapPausesAndSecondTapResumes() {
    val run = activeRun().send(glassesPaused)
    assertEquals(PauseSource.GLASSES, run.state.pausedBy)
    assertTrue(Announce(Messages.PAUSED_ON_GLASSES) in run.last())

    run.send(streaming)
    assertEquals(WalkPhase.ACTIVE, run.state.phase)
    assertEquals(listOf(JournalType.RESUMED), run.last().records())
  }

  @Test
  fun resumeAfterDropWhilePausedStartsANewGlassesSession() {
    val run = activeRun().send(WalkEvent.PauseRequested, glassesPaused).also { it.last() }
    run.send(stopped(StopReason.DEVICE_LOST))
    assertEquals(WalkPhase.PAUSED, run.state.phase)
    assertEquals(listOf(JournalType.DEVICE_LOST), run.last().records())

    run.send(WalkEvent.ResumeRequested)
    // The old session is dead (STOPPED is terminal): resume must create a new one.
    assertTrue(StartGlasses in run.last())
  }

  @Test
  fun pauseWhileConnectingStopsTheHalfOpenSession() {
    val run = Run().send(linkUp, WalkEvent.StartRequested, WalkEvent.PauseRequested)
    assertEquals(WalkPhase.PAUSED, run.state.phase)
    assertTrue(StopGlasses in run.last())
    // Our own stop arriving afterwards is not a drop.
    run.send(stopped(StopReason.REQUESTED))
    assertEquals(WalkPhase.PAUSED, run.state.phase)
    assertTrue(run.last().isEmpty())
  }

  // --- disconnects ---------------------------------------------------------------------------

  @Test
  fun deviceLostKeepsWalkOpenAndSchedulesReconnect() {
    val run = activeRun().send(linkDown, stopped(StopReason.DEVICE_LOST))
    assertEquals(WalkPhase.RECONNECTING, run.state.phase)
    assertTrue(run.state.isOpen)
    assertFalse(run.state.canCapturePhoto)
    val effects = run.last()
    assertEquals(listOf(JournalType.DEVICE_LOST), effects.records())
    assertTrue(ScheduleReconnect(1_000) in effects)
    assertTrue(Announce(Messages.drop(StopReason.DEVICE_LOST)) in effects)
  }

  @Test
  fun timerWhileGlassesUnreachableBacksOffWithoutStartingSessions() {
    val run = activeRun().send(linkDown, stopped(StopReason.DEVICE_LOST)).also { it.last() }
    run.send(WalkEvent.ReconnectTimer)
    assertEquals(listOf<WalkEffect>(ScheduleReconnect(2_000)), run.last())
    run.send(WalkEvent.ReconnectTimer)
    assertEquals(listOf<WalkEffect>(ScheduleReconnect(4_000)), run.last())
    assertEquals(WalkPhase.RECONNECTING, run.state.phase)
  }

  @Test
  fun linkComingBackReconnectsImmediatelyWithANewSession() {
    val run = activeRun().send(linkDown, stopped(StopReason.DEVICE_LOST), WalkEvent.ReconnectTimer).also { it.last() }
    run.send(linkUp)
    assertEquals(WalkPhase.CONNECTING, run.state.phase)
    val effects = run.last()
    assertTrue(CancelReconnect in effects)
    assertTrue(StartGlasses in effects)

    run.send(streaming)
    assertEquals(WalkPhase.ACTIVE, run.state.phase)
    assertEquals(0, run.state.reconnectAttempt)
    val connected = run.last()
    assertEquals(listOf(JournalType.RECONNECTED), connected.records())
    assertTrue(Announce(Messages.RECONNECTED) in connected)
  }

  @Test
  fun failedReconnectIsRecordedQuietlyAndRetriedWithBackoff() {
    val run = activeRun().send(stopped(StopReason.ERROR)).also { it.last() } // link still up
    run.send(WalkEvent.ReconnectTimer) // link up -> retry now
    assertTrue(StartGlasses in run.last())
    run.send(stopped(StopReason.ERROR)) // the retry fails too
    val effects = run.last()
    assertEquals(WalkPhase.RECONNECTING, run.state.phase)
    assertEquals(listOf(JournalType.RECONNECT_FAILED), effects.records())
    assertTrue("no second spoken alert", effects.none { it is Announce })
    assertTrue(ScheduleReconnect(2_000) in effects)
  }

  @Test
  fun hingeClosedGetsItsOwnInstruction() {
    val run = activeRun().send(stopped(StopReason.HINGE_CLOSED))
    assertTrue(Announce(Messages.drop(StopReason.HINGE_CLOSED)) in run.last())
    assertEquals(WalkPhase.RECONNECTING, run.state.phase)
  }

  @Test
  fun tapAndHoldOnGlassesSuspendsWithoutAutoReconnect() {
    val run = activeRun().send(stopped(StopReason.ENDED_ON_GLASSES))
    assertEquals(WalkPhase.SUSPENDED, run.state.phase)
    val effects = run.last()
    assertTrue(effects.none { it is ScheduleReconnect })
    // Link changes don't restart anything while suspended.
    run.send(linkDown, linkUp)
    assertTrue(run.last().none { it is StartGlasses })
    run.send(WalkEvent.ResumeRequested)
    assertTrue(StartGlasses in run.last())
  }

  @Test
  fun pauseWhileReconnectingCancelsTheTimer() {
    val run = activeRun().send(linkDown, stopped(StopReason.DEVICE_LOST)).also { it.last() }
    run.send(WalkEvent.PauseRequested)
    assertEquals(WalkPhase.PAUSED, run.state.phase)
    assertTrue(CancelReconnect in run.last())
    run.send(linkUp)
    assertTrue("no reconnect while paused", run.last().isEmpty())
  }

  // --- stop ----------------------------------------------------------------------------------

  @Test
  fun stopWhileActiveStopsGlassesAndIsTerminal() {
    val run = activeRun().send(WalkEvent.StopRequested)
    assertEquals(WalkPhase.STOPPED, run.state.phase)
    val effects = run.last()
    assertTrue(StopGlasses in effects)
    assertEquals(listOf(JournalType.WALK_STOPPED), effects.records())

    run.send(WalkEvent.ResumeRequested, WalkEvent.StartRequested, streaming)
    assertEquals(WalkPhase.STOPPED, run.state.phase)
    assertTrue(run.last().isEmpty())
  }

  @Test
  fun stopWhileReconnectingCancelsTimerAndDoesNotTouchDeadGlasses() {
    val run = activeRun().send(linkDown, stopped(StopReason.DEVICE_LOST)).also { it.last() }
    run.send(WalkEvent.StopRequested)
    val effects = run.last()
    assertTrue(CancelReconnect in effects)
    assertFalse(StopGlasses in effects)
    assertEquals(WalkPhase.STOPPED, run.state.phase)
  }

  // --- process death -------------------------------------------------------------------------

  @Test
  fun restoredWalkWaitsForResumeInsteadOfStartingTheCamera() {
    val run = Run().send(WalkEvent.Restored)
    assertEquals(WalkPhase.SUSPENDED, run.state.phase)
    val effects = run.last()
    assertTrue(effects.none { it is StartGlasses })
    assertEquals(listOf(JournalType.APP_RESTORED), effects.records())
    run.send(linkUp, WalkEvent.ResumeRequested, streaming)
    assertEquals(WalkPhase.ACTIVE, run.state.phase)
  }

  // --- backoff -------------------------------------------------------------------------------

  @Test
  fun backoffDoublesThenCaps() {
    assertEquals(
        listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L),
        (1..7).map { ReconnectBackoff.delayMs(it) },
    )
    assertEquals(30_000L, ReconnectBackoff.delayMs(1_000))
  }
}

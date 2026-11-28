package com.fieldcapture.core.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncPolicyTest {
  @Test
  fun successCodes() {
    assertEquals(SyncDecision.Done, SyncPolicy.classify(200))
    assertEquals(SyncDecision.Done, SyncPolicy.classify(201))
  }

  @Test
  fun networkAndServerTroubleIsRetried() {
    assertTrue(SyncPolicy.classify(null, ioError = "timeout") is SyncDecision.Retry)
    assertTrue(SyncPolicy.classify(500) is SyncDecision.Retry)
    assertTrue(SyncPolicy.classify(503) is SyncDecision.Retry)
    assertTrue(SyncPolicy.classify(429) is SyncDecision.Retry)
    assertTrue(SyncPolicy.classify(408) is SyncDecision.Retry)
  }

  @Test
  fun configurationProblemsAreRetriedNotDropped() {
    assertTrue(SyncPolicy.classify(401) is SyncDecision.Retry)
    assertTrue(SyncPolicy.classify(404) is SyncDecision.Retry)
  }

  @Test
  fun captureBeforeJobIsRetried() {
    assertTrue(SyncPolicy.classify(409, """{"detail":"unknown job; upload the job first"}""") is SyncDecision.Retry)
  }

  @Test
  fun conflictingBytesAndBadDataFail() {
    assertTrue(SyncPolicy.classify(409, """{"detail":"capture id already stored with different image bytes"}""") is SyncDecision.Fail)
    assertTrue(SyncPolicy.classify(422, "bad metadata") is SyncDecision.Fail)
    assertTrue(SyncPolicy.classify(400) is SyncDecision.Fail)
  }

  @Test
  fun backoffGrowsAndCaps() {
    assertEquals(5_000L, SyncPolicy.backoffMs(1))
    assertEquals(10_000L, SyncPolicy.backoffMs(2))
    assertEquals(20_000L, SyncPolicy.backoffMs(3))
    assertEquals(SyncPolicy.MAX_BACKOFF_MS, SyncPolicy.backoffMs(50))
    assertEquals(4_000L, SyncPolicy.backoffMs(1, random = 0.0))
    assertEquals(6_000L, SyncPolicy.backoffMs(1, random = 1.0))
  }
}

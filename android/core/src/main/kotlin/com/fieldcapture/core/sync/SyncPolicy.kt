package com.fieldcapture.core.sync

/** What to do with an outbox item after one upload attempt. */
sealed interface SyncDecision {
  data object Done : SyncDecision

  /** Try again later: no signal, server down, rate limited, or a dependency not uploaded yet. */
  data class Retry(val reason: String) : SyncDecision

  /** The server rejected the data itself. Retrying won't help; keep it and show it to a human. */
  data class Fail(val reason: String) : SyncDecision
}

/**
 * Upload rules, kept pure so they're unit tested. The guiding rule is that a capture is only ever
 * marked failed when the server has explicitly said the data is wrong. Everything else (no
 * network, timeouts, 5xx, auth misconfiguration) is retried, because giving up would lose evidence.
 */
object SyncPolicy {
  fun classify(httpCode: Int?, body: String? = null, ioError: String? = null): SyncDecision =
      when {
        ioError != null -> SyncDecision.Retry("network: $ioError")
        httpCode == null -> SyncDecision.Retry("no response")
        httpCode in 200..299 -> SyncDecision.Done
        // The server needs the job before its captures; it will be there after the next pass.
        httpCode == 409 && body?.contains("unknown job") == true -> SyncDecision.Retry("job not uploaded yet")
        // Same capture id, different bytes: never overwrite evidence.
        httpCode == 409 -> SyncDecision.Fail("conflict: ${body?.take(200)}")
        // Wrong token or URL is a settings problem; keep retrying so nothing is lost meanwhile.
        httpCode == 401 || httpCode == 403 || httpCode == 404 -> SyncDecision.Retry("server config ($httpCode)")
        httpCode == 408 || httpCode == 429 -> SyncDecision.Retry("server busy ($httpCode)")
        httpCode >= 500 -> SyncDecision.Retry("server error ($httpCode)")
        else -> SyncDecision.Fail("rejected ($httpCode): ${body?.take(200)}")
      }

  /** 5 s, 10 s, 20 s ... capped at 10 min, with ±20% jitter so a fleet doesn't retry in lockstep. */
  fun backoffMs(attempts: Int, random: Double = 0.5): Long {
    val base = 5_000L shl (attempts - 1).coerceIn(0, 10)
    val capped = base.coerceAtMost(MAX_BACKOFF_MS)
    val jitter = 0.8 + 0.4 * random.coerceIn(0.0, 1.0)
    return (capped * jitter).toLong()
  }

  const val MAX_BACKOFF_MS = 10 * 60_000L
}

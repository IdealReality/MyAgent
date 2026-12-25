package me.rerere.myagent.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A generation can outlive one wake-lock lease (a long tool-heavy turn). The lease is always
 * time-boxed so a missed release() cannot hold the CPU forever, which means a live run only
 * stays awake if the service renews it. These tests pin the two invariants that decision rests
 * on: never renew for a run that is being stopped, and never let the lease be shorter than the
 * renewal interval (otherwise the lock lapses between ticks and the CPU may sleep mid-stream).
 */
class ChatGenerationForegroundServiceTest {

    @Test
    fun `the lease outlives the renewal interval`() {
        assertTrue(
            "a lease <= the renewal interval would lapse between ticks",
            WAKE_LOCK_TIMEOUT_MS > WAKE_LOCK_RENEW_INTERVAL_MS,
        )
        // The ticket's long-run number: one lease must cover a 15-minute turn without a renewal,
        // and renewal keeps a longer turn alive.
        assertTrue(WAKE_LOCK_TIMEOUT_MS >= 15 * 60 * 1000L)
    }

    @Test
    fun `renewal only happens while a run is wanted`() {
        assertTrue(shouldRenewWakeLock(desiredRun = true))
        assertFalse(
            "a stop request must release, not renew",
            shouldRenewWakeLock(desiredRun = false),
        )
    }

    @Test
    fun `a misconfigured lease never renews`() {
        // Guard against a future edit shrinking the lease below the tick: renewing there would
        // look healthy while leaving a real sleep window every interval.
        assertFalse(shouldRenewWakeLock(desiredRun = true, leaseMs = 60_000L, intervalMs = 300_000L))
        assertFalse(shouldRenewWakeLock(desiredRun = true, leaseMs = 300_000L, intervalMs = 300_000L))
    }
}

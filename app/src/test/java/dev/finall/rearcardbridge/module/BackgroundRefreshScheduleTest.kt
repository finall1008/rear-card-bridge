package dev.finall.rearcardbridge.module

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BackgroundRefreshScheduleTest {
    @Test
    fun `five minutes is accepted and shorter intervals are rejected`() {
        assertEquals(5, BackgroundRefreshSchedule(5).intervalMinutes)
        assertThrows(IllegalArgumentException::class.java) { BackgroundRefreshSchedule(4) }
    }

    @Test
    fun `first refresh is due immediately and every completed attempt waits the chosen interval`() {
        assertEquals(0L, BackgroundRefreshSchedule(5).nextAttemptAt)
        val failed = BackgroundRefreshSchedule(30, lastAttemptAt = 1_000L, error = "请求失败")
        assertEquals(1_801_000L, failed.nextAttemptAt)
        // Changing the user interval recalculates the next attempt, including after a failure.
        assertEquals(301_000L, failed.copy(intervalMinutes = 5).nextAttemptAt)
    }

    @Test
    fun `provider sync uses short debounce when idle and enforces cooldown after recent sync`() {
        assertEquals(
            ProviderSyncPolicy.DEBOUNCE_MS,
            ProviderSyncPolicy.latencyMs(nowMs = 100_000L, lastSyncFinishedAtMs = 0L),
        )
        assertEquals(
            ProviderSyncPolicy.DEBOUNCE_MS,
            ProviderSyncPolicy.latencyMs(nowMs = 100_000L, lastSyncFinishedAtMs = 50_000L),
        )
        assertEquals(
            29_000L,
            ProviderSyncPolicy.latencyMs(nowMs = 101_000L, lastSyncFinishedAtMs = 100_000L),
        )
        assertEquals(
            ProviderSyncPolicy.DEBOUNCE_MS,
            ProviderSyncPolicy.latencyMs(nowMs = 129_500L, lastSyncFinishedAtMs = 100_000L),
        )
        // Clock skew backward must stay bounded by cooldown instead of underflowing.
        assertEquals(
            ProviderSyncPolicy.COOLDOWN_MS,
            ProviderSyncPolicy.latencyMs(nowMs = 90_000L, lastSyncFinishedAtMs = 100_000L),
        )
        assertEquals(
            37_000L,
            ProviderSyncPolicy.overrideDeadlineMs(29_000L),
        )
    }
}

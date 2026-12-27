package dev.finall.rearcardbridge.module

/** Saved timing for one module; failed attempts also wait a full interval. */
data class BackgroundRefreshSchedule(
    val intervalMinutes: Int,
    val lastAttemptAt: Long = 0L,
    val lastRefreshAt: Long? = null,
    val error: String? = null,
) {
    init {
        require(intervalMinutes >= MIN_INTERVAL_MINUTES) { "后台刷新间隔不能少于 5 分钟。" }
    }

    val nextAttemptAt: Long
        get() = if (lastAttemptAt == 0L) 0L else lastAttemptAt + intervalMinutes.toLong() * 60_000L

    companion object {
        const val MIN_INTERVAL_MINUTES = 5
    }
}

/** Pure delay policy for external provider push syncs (debounce + minimum cooldown). */
internal object ProviderSyncPolicy {
    const val DEBOUNCE_MS = 2_000L
    const val COOLDOWN_MS = 30_000L
    const val DEADLINE_SLACK_MS = 8_000L

    fun latencyMs(nowMs: Long, lastSyncFinishedAtMs: Long): Long {
        if (lastSyncFinishedAtMs <= 0L) return DEBOUNCE_MS
        val elapsed = (nowMs - lastSyncFinishedAtMs).coerceAtLeast(0L)
        return (COOLDOWN_MS - elapsed).coerceAtLeast(DEBOUNCE_MS)
    }

    fun overrideDeadlineMs(latencyMs: Long): Long = latencyMs + DEADLINE_SLACK_MS
}

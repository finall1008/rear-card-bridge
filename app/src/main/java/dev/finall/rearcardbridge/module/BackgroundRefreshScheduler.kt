package dev.finall.rearcardbridge.module

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** One deferrable job for the next due modules, with no service running between attempts. */
object BackgroundRefreshScheduler {
    private const val JOB_ID = 1001
    internal const val PROVIDER_SYNC_JOB_ID = 1002
    private const val PREFERENCES = "background_refresh"
    private const val ENABLED = "enabled"
    private const val DUE_AT = "due_at"
    private const val PENDING_PROVIDER_AUTHORITIES = "pending_provider_authorities"
    private const val LAST_PROVIDER_SYNC_AT = "last_provider_sync_at"
    private val providerSyncLock = Any()
    private val providerSyncRunning = AtomicBoolean(false)
    private val mutableState = MutableStateFlow(BackgroundRefreshState())
    val state = mutableState.asStateFlow()

    private fun preferences(context: Context) = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = preferences(context).getBoolean(ENABLED, false)

    fun restorePreference(context: Context) {
        val enabled = isEnabled(context)
        if (mutableState.value.enabled != enabled) {
            mutableState.update { it.copy(enabled = enabled,
                message = if (enabled) "后台刷新已开启，等待系统安排" else "后台刷新未开启") }
        }
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean(ENABLED, enabled).apply()
        if (!enabled) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            scheduler.cancel(JOB_ID)
            scheduler.cancel(PROVIDER_SYNC_JOB_ID)
            synchronized(providerSyncLock) {
                preferences(context).edit().remove(PENDING_PROVIDER_AUTHORITIES).apply()
            }
        }
        mutableState.update { it.copy(enabled = enabled,
            message = if (enabled) "后台刷新已开启，等待系统安排" else "后台刷新未开启") }
    }

    fun scheduleFor(context: Context, moduleId: String, defaultMinutes: Int): BackgroundRefreshSchedule {
        val prefs = preferences(context)
        return BackgroundRefreshSchedule(
            intervalMinutes = prefs.getInt("interval.$moduleId",
                defaultMinutes.coerceAtLeast(BackgroundRefreshSchedule.MIN_INTERVAL_MINUTES)),
            lastAttemptAt = prefs.getLong("attempt.$moduleId", 0L),
            lastRefreshAt = prefs.getLong("success.$moduleId", 0L).takeIf { it != 0L },
            error = prefs.getString("error.$moduleId", null),
        )
    }

    fun setInterval(context: Context, moduleId: String, minutes: Int) {
        require(minutes >= BackgroundRefreshSchedule.MIN_INTERVAL_MINUTES) { "后台刷新间隔不能少于 5 分钟。" }
        preferences(context).edit().putInt("interval.$moduleId", minutes).apply()
    }

    fun removeModule(context: Context, moduleId: String) {
        preferences(context).edit().remove("interval.$moduleId").remove("attempt.$moduleId")
            .remove("success.$moduleId").remove("error.$moduleId").apply()
    }

    /** Record before starting too, so a killed/interrupted task does not cause an immediate retry. */
    fun recordAttempt(context: Context, moduleId: String, error: String? = null, success: Boolean = false) {
        val now = System.currentTimeMillis()
        preferences(context).edit().putLong("attempt.$moduleId", now).apply {
            if (error == null) remove("error.$moduleId") else putString("error.$moduleId", error)
            if (success) putLong("success.$moduleId", now)
        }.apply()
    }

    fun publish(running: Boolean, message: String) {
        mutableState.update { it.copy(running = running, message = message) }
    }

    /** Called after module/settings changes and after a job finishes. Never replaces a running job. */
    fun schedule(context: Context, modules: List<InstalledModule>, replacePending: Boolean = false) {
        restorePreference(context)
        if (!isEnabled(context) || state.value.running) return
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val next = modules.mapNotNull { module ->
            module.manifest.backgroundIntervalMinutes?.let { minutes ->
                scheduleFor(context, module.manifest.id, minutes).nextAttemptAt
            }
        }.minOrNull()
        if (next == null) {
            scheduler.cancel(JOB_ID)
            publish(false, "没有提供后台刷新入口的模块")
            return
        }
        // Opening the app must not keep postponing an already queued job.
        if (!replacePending && scheduler.getPendingJob(JOB_ID)?.extras?.getLong(DUE_AT) == next) {
            publish(false, "已安排后台刷新，实际执行时间由系统决定")
            return
        }
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, BackgroundRefreshService::class.java))
            .setMinimumLatency((next - System.currentTimeMillis()).coerceAtLeast(0L))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setBackoffCriteria(5 * 60_000L, JobInfo.BACKOFF_POLICY_LINEAR)
            .setPersisted(true)
            .setExtras(PersistableBundle().apply { putLong(DUE_AT, next) })
            .build()
        try {
            val scheduled = scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
            publish(false, if (scheduled) "已安排后台刷新，实际执行时间由系统决定" else "系统未接受后台刷新任务")
        } catch (error: Exception) {
            publish(false, "无法安排后台刷新：${error.message ?: error.javaClass.simpleName}")
        }
    }

    /**
     * Coalesces external provider change notifications into one throttled sync job.
     * Never cancels an already-running or already-pending sync job; late arrivals stay
     * queued and are scheduled once the current run completes (subject to cooldown).
     */
    fun scheduleProviderSync(context: Context, authority: String): Boolean {
        val cleanAuthority = authority.trim()
        if (cleanAuthority.isEmpty() || !isEnabled(context)) return false
        synchronized(providerSyncLock) {
            val prefs = preferences(context)
            val updated = HashSet(prefs.getStringSet(PENDING_PROVIDER_AUTHORITIES, emptySet()).orEmpty())
            updated.add(cleanAuthority)
            prefs.edit().putStringSet(PENDING_PROVIDER_AUTHORITIES, updated).apply()
            schedulePendingProviderSyncLocked(context)
        }
        return true
    }

    internal fun setProviderSyncRunning(running: Boolean) {
        providerSyncRunning.set(running)
    }

    internal fun recordProviderSyncFinished(context: Context) {
        synchronized(providerSyncLock) {
            preferences(context).edit().putLong(LAST_PROVIDER_SYNC_AT, System.currentTimeMillis()).apply()
            providerSyncRunning.set(false)
            if (isEnabled(context)) {
                schedulePendingProviderSyncLocked(context)
            }
        }
    }

    internal fun takePendingProviderAuthorities(context: Context): List<String> =
        synchronized(providerSyncLock) {
            val prefs = preferences(context)
            val authorities = prefs.getStringSet(PENDING_PROVIDER_AUTHORITIES, emptySet())
                .orEmpty()
                .filter { it.isNotBlank() }
                .sorted()
            if (authorities.isNotEmpty()) {
                prefs.edit().remove(PENDING_PROVIDER_AUTHORITIES).apply()
            }
            authorities
        }

    private fun schedulePendingProviderSyncLocked(context: Context) {
        if (providerSyncRunning.get()) return
        val prefs = preferences(context)
        val pending = prefs.getStringSet(PENDING_PROVIDER_AUTHORITIES, emptySet()).orEmpty()
        if (pending.isEmpty()) return
        val scheduler = context.getSystemService(JobScheduler::class.java)
        // Do not cancel/reset an already queued provider sync job.
        if (scheduler.getPendingJob(PROVIDER_SYNC_JOB_ID) != null) return
        val lastRunAt = prefs.getLong(LAST_PROVIDER_SYNC_AT, 0L)
        val latency = ProviderSyncPolicy.latencyMs(System.currentTimeMillis(), lastRunAt)
        val job = JobInfo.Builder(
            PROVIDER_SYNC_JOB_ID,
            ComponentName(context, BackgroundRefreshService::class.java),
        )
            .setMinimumLatency(latency)
            .setOverrideDeadline(ProviderSyncPolicy.overrideDeadlineMs(latency))
            .build()
        runCatching { scheduler.schedule(job) }
    }
}

data class BackgroundRefreshState(
    val enabled: Boolean = false,
    val running: Boolean = false,
    val message: String = "后台刷新未开启",
)

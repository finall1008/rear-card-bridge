package dev.finall.rearcardbridge.module

import android.app.job.JobParameters
import android.app.job.JobService
import dev.finall.rearcardbridge.live.ContentOperations
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Runs only due work. JobScheduler owns wakefulness; no service or timer waits between runs. */
class BackgroundRefreshService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val jobs = ConcurrentHashMap<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        if (params.jobId == BackgroundRefreshScheduler.PROVIDER_SYNC_JOB_ID) {
            return startProviderSync(params)
        }
        BackgroundRefreshScheduler.restorePreference(this)
        if (!BackgroundRefreshScheduler.isEnabled(this)) return false
        BackgroundRefreshScheduler.publish(true, "正在执行后台刷新")
        val job = scope.launch {
            try {
                executionMutex.withLock {
                    val runner = BackgroundModuleRunner(this@BackgroundRefreshService)
                    val modules = installedModules()
                    for (module in modules) {
                        val minutes = module.manifest.backgroundIntervalMinutes ?: continue
                        val id = module.manifest.id
                        val schedule = BackgroundRefreshScheduler.scheduleFor(this@BackgroundRefreshService, id, minutes)
                        if (System.currentTimeMillis() < schedule.nextAttemptAt) continue
                        BackgroundRefreshScheduler.recordAttempt(this@BackgroundRefreshService, id)
                        BackgroundRefreshScheduler.publish(true, "正在刷新：${module.manifest.name}")
                        try {
                            runner.run(module)
                            BackgroundRefreshScheduler.recordAttempt(this@BackgroundRefreshService, id, success = true)
                            BackgroundRefreshScheduler.publish(true, "已刷新：${module.manifest.name}")
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            val message = error.message ?: error.javaClass.simpleName
                            BackgroundRefreshScheduler.recordAttempt(this@BackgroundRefreshService, id, error = message)
                            android.util.Log.e("CardBackgroundRefresh", "${module.manifest.name} 刷新失败：$message", error)
                            BackgroundRefreshScheduler.publish(true, "${module.manifest.name} 刷新失败：$message")
                        }
                    }
                    // Re-read after execution: a module may have been installed/removed while this job ran.
                    val current = installedModules()
                    jobs.remove(params.jobId)
                    BackgroundRefreshScheduler.publish(false, "等待下次后台刷新")
                    jobFinished(params, false)
                    BackgroundRefreshScheduler.schedule(this@BackgroundRefreshService, current, replacePending = true)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                jobs.remove(params.jobId)
                BackgroundRefreshScheduler.publish(false, "后台刷新失败：${error.message ?: error.javaClass.simpleName}")
                jobFinished(params, true)
            }
        }
        jobs[params.jobId] = job
        return true
    }

    private fun startProviderSync(params: JobParameters): Boolean {
        BackgroundRefreshScheduler.restorePreference(this)
        if (!BackgroundRefreshScheduler.isEnabled(this)) {
            BackgroundRefreshScheduler.takePendingProviderAuthorities(this)
            return false
        }
        val authorities = BackgroundRefreshScheduler.takePendingProviderAuthorities(this)
        if (authorities.isEmpty()) return false
        BackgroundRefreshScheduler.setProviderSyncRunning(true)
        val job = scope.launch {
            var cancelled = false
            try {
                executionMutex.withLock {
                    val runner = BackgroundModuleRunner(this@BackgroundRefreshService)
                    val modules = installedModules().filter { module ->
                        module.manifest.backgroundIntervalMinutes != null &&
                            "provider" in module.manifest.capabilities
                    }
                    for (module in modules) {
                        val id = module.manifest.id
                        for (authority in authorities) {
                            val trigger = JSONObject()
                                .put("trigger", "provider_updated")
                                .put("authority", authority)
                            try {
                                val outcome = runner.run(module, trigger)
                                if (outcome.didSync) {
                                    BackgroundRefreshScheduler.recordAttempt(this@BackgroundRefreshService, id, success = true)
                                }
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                val message = error.message ?: error.javaClass.simpleName
                                BackgroundRefreshScheduler.recordAttempt(this@BackgroundRefreshService, id, error = message)
                                android.util.Log.e("CardBackgroundRefresh", "${module.manifest.name} 推送同步失败：$message", error)
                            }
                        }
                    }
                }
            } catch (error: CancellationException) {
                cancelled = true
                throw error
            } catch (_: Exception) {
                // Individual module failures are recorded above; never tight-loop JobScheduler retries.
            } finally {
                jobs.remove(params.jobId)
                if (!cancelled) {
                    jobFinished(params, false)
                }
                BackgroundRefreshScheduler.recordProviderSyncFinished(this@BackgroundRefreshService)
            }
        }
        jobs[params.jobId] = job
        return true
    }

    private suspend fun installedModules() = withContext(Dispatchers.IO) {
        synchronized(ContentOperations.lock) { ModuleStore(this@BackgroundRefreshService).list() }
    }

    override fun onStopJob(params: JobParameters): Boolean {
        jobs.remove(params.jobId)?.cancel()
        if (params.jobId == BackgroundRefreshScheduler.PROVIDER_SYNC_JOB_ID) {
            BackgroundRefreshScheduler.setProviderSyncRunning(false)
            return false
        }
        val enabled = BackgroundRefreshScheduler.isEnabled(this)
        BackgroundRefreshScheduler.publish(false,
            if (enabled) "系统已暂停任务，等待重新安排" else "后台刷新未开启")
        // Retry is deferred by JobScheduler's backoff, never a local restart loop.
        return enabled
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private val executionMutex = Mutex()
    }
}

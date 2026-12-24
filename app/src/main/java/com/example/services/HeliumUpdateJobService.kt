package com.example.services

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.example.BuildConfig
import com.example.HeliumApplication
import com.example.notifications.HeliumNotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Lightweight daily GitHub release checker powered by Android's built-in JobScheduler
 * (zero extra WorkManager dependency, keeping APK ultra-compact).
 */
class HeliumUpdateJobService : JobService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var currentJob: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val app = applicationContext as? HeliumApplication ?: return false
        if (!app.prefs.dailyUpdateChecksEnabled) {
            return false
        }
        currentJob = scope.launch {
            try {
                val result = GitHubUpdateChecker.checkLatestRelease(BuildConfig.VERSION_NAME)
                result.onSuccess { info ->
                    if (info.isUpdateAvailable && app.prefs.lastNotifiedUpdateTag != info.latestTag) {
                        app.prefs.lastNotifiedUpdateTag = info.latestTag
                        val apkUrl = info.apkDownloadUrl
                        if (!apkUrl.isNullOrBlank()) {
                            app.downloadManager.enqueue(
                                url = apkUrl,
                                mimeType = com.example.downloads.HeliumDownloadManager.APK_MIME_TYPE,
                                suggestedFileName = "helium-${info.latestVersion}.apk",
                                autoInstallIfApk = true
                            )
                        } else {
                            HeliumNotificationHelper.showUpdateAvailable(
                                context = applicationContext,
                                latestTag = info.latestTag,
                                currentVersion = info.currentVersion,
                                releaseUrl = info.htmlUrl
                            )
                        }
                    }
                }
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        currentJob?.cancel()
        return true
    }

    companion object {
        private const val JOB_ID = 4101
        private const val ONE_DAY_MS = 24L * 60L * 60L * 1000L

        fun scheduleDailyCheck(context: Context, enabled: Boolean) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            if (!enabled) {
                scheduler.cancel(JOB_ID)
                return
            }
            // Avoid rescheduling identically if already active
            val existing = scheduler.allPendingJobs.firstOrNull { it.id == JOB_ID }
            if (existing != null) return

            val component = ComponentName(context, HeliumUpdateJobService::class.java)
            val jobInfo = JobInfo.Builder(JOB_ID, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(ONE_DAY_MS)
                .setPersisted(true)
                .build()
            runCatching { scheduler.schedule(jobInfo) }
        }
    }
}

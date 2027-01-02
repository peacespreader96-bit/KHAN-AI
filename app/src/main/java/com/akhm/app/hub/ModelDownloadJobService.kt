package com.akhm.app.hub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobParameters
import android.app.job.JobService
import android.os.Build
import com.akhm.app.R
import com.akhm.app.data.db.AkhmDb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Android 14+ User-Initiated Data Transfer (UIDT) JobService for reliable background model downloads.
 */
class ModelDownloadJobService : JobService() {
    companion object {
        const val JOB_ID = 3401
        private const val CHANNEL_ID = "khan_model_downloads"
        private const val NOTIFICATION_ID = 3402
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        ensureNotificationChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val notif = buildNotification("Downloading AI model in background")
            setNotification(
                params,
                NOTIFICATION_ID,
                notif,
                JOB_END_NOTIFICATION_POLICY_REMOVE
            )
        }

        monitorJob = serviceScope.launch {
            val db = AkhmDb(applicationContext)
            // Resume any queued jobs
            db.listDownloadJobs()
                .filter { it.status == "QUEUED" }
                .forEach { ModelDownloadManager.startJob(applicationContext, it.id) }

            // Keep UIDT job alive while downloads are actively running
            while (true) {
                delay(1500L)
                val active = db.listDownloadJobs().any { it.status == "RUNNING" || it.status == "QUEUED" }
                if (!active) break
            }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        monitorJob?.cancel()
        // Return true so system reschedules if downloads were still running
        val active = AkhmDb(applicationContext).listDownloadJobs().any { it.status == "RUNNING" || it.status == "QUEUED" }
        return active
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Model Downloads",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Progress for Hugging Face GGUF model downloads"
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .build()
    }
}

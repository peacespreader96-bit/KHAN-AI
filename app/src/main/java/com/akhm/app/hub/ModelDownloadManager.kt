package com.akhm.app.hub

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import com.akhm.app.data.db.AkhmDb
import com.akhm.app.data.db.DownloadJobRecord
import com.akhm.app.data.models.LocalModel
import com.akhm.app.util.AkhmLogger
import com.akhm.app.util.AkhmValidators
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages persisted Hugging Face GGUF download jobs across app restarts.
 * Supports pause/resume/cancel/retry, multi-part shard groups, auto-registration into AkhmDb,
 * and Android 14+ User-Initiated Data Transfer (UIDT) JobService scheduling.
 */
object ModelDownloadManager {
    private const val DB_PROGRESS_FLUSH_INTERVAL_MS = 2_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pauseFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val cancelFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val runningJobs = ConcurrentHashMap<String, Boolean>()
    private val groupRegistrationLock = Any()

    private val _jobs = MutableStateFlow<List<DownloadJobRecord>>(emptyList())
    val jobs: StateFlow<List<DownloadJobRecord>> = _jobs.asStateFlow()

    private val _speeds = MutableStateFlow<Map<String, Long>>(emptyMap())
    val speeds: StateFlow<Map<String, Long>> = _speeds.asStateFlow()

    @Volatile private var onModelRegisteredCallback: (() -> Unit)? = null

    fun setOnModelRegistered(callback: (() -> Unit)?) {
        onModelRegisteredCallback = callback
    }

    /** Lock-free in-memory check safe to call on Main (e.g. from JobService.onStopJob). */
    fun hasActiveJobs(): Boolean {
        if (runningJobs.isNotEmpty()) return true
        return _jobs.value.any { it.status == "RUNNING" || it.status == "QUEUED" }
    }

    fun isMeteredNetwork(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return runCatching { cm.isActiveNetworkMetered }.getOrDefault(false)
    }

    fun refreshFromDb(context: Context) {
        val db = AkhmDb.getInstance(context.applicationContext)
        val loaded = db.listDownloadJobs().map { job ->
            // If the app was killed mid-download, mark previously RUNNING jobs as PAUSED so user can resume
            if (job.status == "RUNNING" && runningJobs[job.id] != true) {
                val partLen = File(job.partPath).takeIf { it.exists() }?.length() ?: job.downloadedBytes
                val updated = job.copy(
                    status = "PAUSED",
                    downloadedBytes = partLen,
                    errorMessage = "Paused after app restart. Tap Resume to continue.",
                    updatedAt = System.currentTimeMillis()
                )
                db.upsertDownloadJob(updated)
                updated
            } else {
                job
            }
        }
        _jobs.value = loaded
    }

    fun enqueueDownloadItem(
        context: Context,
        repoId: String,
        commitSha: String,
        item: HfDownloadableItem,
        includeMmproj: Boolean = false
    ): List<DownloadJobRecord> {
        val appCtx = context.applicationContext
        val db = AkhmDb.getInstance(appCtx)
        val modelsDir = File(appCtx.filesDir, "models").apply { mkdirs() }
        val modelsDirCanonical = modelsDir.canonicalPath
        val groupId = UUID.randomUUID().toString()
        val created = mutableListOf<DownloadJobRecord>()

        val filesToQueue = mutableListOf<Pair<HfRepoFile, String>>()
        for (shard in item.shards) {
            filesToQueue.add(shard to if (item.isMmproj) "MMPROJ" else "GGUF")
        }
        if (includeMmproj && item.suggestedMmproj != null && !item.isMmproj) {
            filesToQueue.add(item.suggestedMmproj to "MMPROJ")
        }

        val now = System.currentTimeMillis()
        for ((file, type) in filesToQueue) {
            val safeName = AkhmValidators.sanitizeModelFileName(file.fileName)
            val destFile = File(modelsDir, safeName)
            val partFile = File(modelsDir, "$safeName.part")
            require(destFile.canonicalPath.startsWith(modelsDirCanonical + File.separator)) {
                "Invalid destination path for $safeName"
            }
            val job = DownloadJobRecord(
                id = UUID.randomUUID().toString(),
                repoId = repoId,
                revision = commitSha.ifBlank { "main" },
                remotePath = file.remotePath,
                fileName = safeName,
                modelType = type,
                expectedSize = file.sizeBytes,
                expectedSha256 = file.sha256,
                downloadedBytes = if (partFile.exists()) partFile.length() else 0L,
                status = "QUEUED",
                errorMessage = "",
                partPath = partFile.absolutePath,
                destPath = destFile.absolutePath,
                groupId = groupId,
                updatedAt = now
            )
            db.upsertDownloadJob(job)
            created.add(job)
        }

        refreshFromDb(appCtx)
        scheduleUidtIfSupported(appCtx)
        created.forEach { startJob(appCtx, it.id) }
        return created
    }

    fun startJob(context: Context, jobId: String) {
        val appCtx = context.applicationContext
        if (runningJobs.putIfAbsent(jobId, true) != null) return

        val pauseFlag = AtomicBoolean(false)
        val cancelFlag = AtomicBoolean(false)
        pauseFlags[jobId] = pauseFlag
        cancelFlags[jobId] = cancelFlag

        scope.launch {
            val db = AkhmDb.getInstance(appCtx)
            try {
                val job = db.listDownloadJobs().firstOrNull { it.id == jobId } ?: return@launch
                if (job.status == "COMPLETED") return@launch

                val running = job.copy(status = "RUNNING", errorMessage = "", updatedAt = System.currentTimeMillis())
                db.upsertDownloadJob(running)
                _jobs.value = db.listDownloadJobs()

                val api = HfApiClient()
                val downloadUrl = api.buildDownloadUrl(job.repoId, job.revision, job.remotePath)
                val token = HfTokenStore.loadToken(appCtx)
                var lastDbFlushMs = System.currentTimeMillis()

                val result = DownloadEngine.downloadFile(
                    url = downloadUrl,
                    partFile = File(job.partPath),
                    destFile = File(job.destPath),
                    expectedSize = job.expectedSize,
                    expectedSha256 = job.expectedSha256,
                    token = token,
                    verifyGgufMagic = true,
                    checkStorage = true,
                    pauseFlag = pauseFlag,
                    cancelFlag = cancelFlag,
                    onProgress = { progress ->
                        _speeds.update { it + (jobId to progress.speedBytesPerSec) }
                        val nowMs = System.currentTimeMillis()
                        val updated = running.copy(
                            downloadedBytes = progress.downloadedBytes,
                            expectedSize = if (progress.totalBytes > 0L) progress.totalBytes else running.expectedSize,
                            updatedAt = nowMs
                        )
                        // Fast in-memory UI update; flush to SQLite at a calm 2s cadence to avoid Flash I/O contention
                        _jobs.update { current ->
                            current.map { if (it.id == jobId) updated else it }
                        }
                        if (nowMs - lastDbFlushMs >= DB_PROGRESS_FLUSH_INTERVAL_MS) {
                            lastDbFlushMs = nowMs
                            db.upsertDownloadJob(updated)
                        }
                    }
                )

                _speeds.update { it - jobId }

                when (result) {
                    is DownloadResult.Success -> {
                        val done = running.copy(
                            status = "COMPLETED",
                            downloadedBytes = result.sizeBytes,
                            expectedSize = result.sizeBytes,
                            expectedSha256 = result.sha256,
                            errorMessage = "",
                            updatedAt = System.currentTimeMillis()
                        )
                        db.upsertDownloadJob(done)
                        registerCompletedGroupIfReady(db, done)
                        AkhmLogger.logInfo("ModelHub", "Download verified & completed: ${done.fileName}")
                    }
                    is DownloadResult.Paused -> {
                        val paused = running.copy(
                            status = "PAUSED",
                            downloadedBytes = result.downloadedBytes,
                            errorMessage = "",
                            updatedAt = System.currentTimeMillis()
                        )
                        db.upsertDownloadJob(paused)
                    }
                    is DownloadResult.Cancelled -> {
                        db.deleteDownloadJob(jobId)
                    }
                    is DownloadResult.Failed -> {
                        val failed = running.copy(
                            status = "FAILED",
                            downloadedBytes = File(job.partPath).takeIf { it.exists() }?.length() ?: running.downloadedBytes,
                            errorMessage = result.message,
                            updatedAt = System.currentTimeMillis()
                        )
                        db.upsertDownloadJob(failed)
                        AkhmLogger.logError("ModelHub", "Download failed for ${job.fileName}: ${result.message}")
                    }
                }
                _jobs.value = db.listDownloadJobs()
            } finally {
                runningJobs.remove(jobId)
                pauseFlags.remove(jobId)
                cancelFlags.remove(jobId)
            }
        }
    }

    fun pauseJob(jobId: String) {
        pauseFlags[jobId]?.set(true)
    }

    fun cancelJob(context: Context, jobId: String) {
        cancelFlags[jobId]?.set(true)
        if (runningJobs[jobId] != true) {
            val appCtx = context.applicationContext
            scope.launch {
                val db = AkhmDb.getInstance(appCtx)
                db.listDownloadJobs().firstOrNull { it.id == jobId }?.let { job ->
                    runCatching { File(job.partPath).delete() }
                }
                db.deleteDownloadJob(jobId)
                _jobs.value = db.listDownloadJobs()
            }
        }
    }

    fun removeCompletedJob(context: Context, jobId: String) {
        val appCtx = context.applicationContext
        scope.launch {
            val db = AkhmDb.getInstance(appCtx)
            db.deleteDownloadJob(jobId)
            _jobs.value = db.listDownloadJobs()
        }
    }

    private fun registerCompletedGroupIfReady(db: AkhmDb, completedJob: DownloadJobRecord) {
        var registered = false
        synchronized(groupRegistrationLock) {
            val allJobs = db.listDownloadJobs()
            val groupJobs = allJobs.filter { it.groupId == completedJob.groupId }
            val ggufJobs = groupJobs.filter { it.modelType == "GGUF" }.sortedBy { it.fileName }
            val mmprojJobs = groupJobs.filter { it.modelType == "MMPROJ" }

            // Register completed mmproj immediately
            if (completedJob.modelType == "MMPROJ") {
                db.upsertModel(
                    LocalModel(
                        name = completedJob.fileName.substringBeforeLast('.'),
                        path = completedJob.destPath,
                        sizeBytes = completedJob.expectedSize,
                        type = "MMPROJ",
                        repoId = completedJob.repoId,
                        sha256 = completedJob.expectedSha256
                    )
                )
                // If the paired GGUF in this group is already registered, auto-pair them
                val primaryGguf = ggufJobs.firstOrNull { it.status == "COMPLETED" }
                if (primaryGguf != null) {
                    db.listModels().firstOrNull { it.path == primaryGguf.destPath }?.let { model ->
                        db.updateModelMmproj(model.id, completedJob.destPath)
                    }
                }
                registered = true
            } else if (ggufJobs.isNotEmpty() && ggufJobs.all { it.status == "COMPLETED" }) {
                // For GGUF (single or multi-part shards), wait until all GGUF shards in the group are completed
                val primaryShard = ggufJobs.first()
                val totalSize = ggufJobs.sumOf { it.expectedSize }
                val modelId = db.upsertModel(
                    LocalModel(
                        name = primaryShard.fileName.substringBeforeLast('.'),
                        path = primaryShard.destPath,
                        sizeBytes = totalSize,
                        type = "GGUF",
                        repoId = primaryShard.repoId,
                        sha256 = primaryShard.expectedSha256
                    )
                )
                val completedMmproj = mmprojJobs.firstOrNull { it.status == "COMPLETED" }
                if (completedMmproj != null && modelId > 0L) {
                    db.updateModelMmproj(modelId, completedMmproj.destPath)
                }
                registered = true
            }
        }
        if (registered) {
            onModelRegisteredCallback?.invoke()
        }
    }

    private fun scheduleUidtIfSupported(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        runCatching {
            val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val jobInfo = JobInfo.Builder(
                ModelDownloadJobService.JOB_ID,
                ComponentName(context, ModelDownloadJobService::class.java)
            )
                .setUserInitiated(true)
                .setRequiredNetwork(req)
                .setEstimatedNetworkBytes(512L * 1024L * 1024L, 1024L * 1024L)
                .build()
            js.schedule(jobInfo)
        }.onFailure {
            AkhmLogger.logError("ModelHub", "UIDT JobScheduler registration skipped", it)
        }
    }
}

package com.akhm.app.engine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * UI-process client for the isolated :engine process.
 * - Automatically binds and restarts :engine if it crashes or is OOM-killed.
 * - Crash-loop guard: records any model fingerprint that was actively loading when :engine died,
 *   preventing automatic reload loops.
 */
class EngineClient(
    private val context: Context,
    private val onEngineDied: (crashedWhileLoadingFingerprint: String?) -> Unit
) {
    private val appContext = context.applicationContext
    private val serviceRef = AtomicReference<IEngineService?>(null)
    private val binding = AtomicBoolean(false)
    private var connectDeferred = CompletableDeferred<IEngineService?>()

    @Volatile
    private var loadingFingerprint: String? = null

    private val crashLoopPrefs = appContext.getSharedPreferences("akhm_crash_guard", Context.MODE_PRIVATE)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = IEngineService.Stub.asInterface(binder)
            serviceRef.set(svc)
            binding.set(false)
            runCatching {
                binder?.linkToDeath({
                    handleRemoteDeath()
                }, 0)
            }
            if (!connectDeferred.isCompleted) connectDeferred.complete(svc)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            handleRemoteDeath()
        }

        override fun onBindingDied(name: ComponentName?) {
            handleRemoteDeath()
        }
    }

    private fun handleRemoteDeath() {
        serviceRef.set(null)
        binding.set(false)
        val culprit = loadingFingerprint
        loadingFingerprint = null
        if (!culprit.isNullOrBlank()) {
            markCrashLoopBlocked(culprit)
        }
        connectDeferred = CompletableDeferred()
        onEngineDied(culprit)
    }

    fun markLoadingStart(fingerprint: String) {
        loadingFingerprint = fingerprint
    }

    fun markLoadingFinished() {
        loadingFingerprint = null
    }

    fun isCrashLoopBlocked(fingerprint: String): Boolean {
        if (fingerprint.isBlank()) return false
        return crashLoopPrefs.getBoolean("blocked_$fingerprint", false)
    }

    fun markCrashLoopBlocked(fingerprint: String) {
        if (fingerprint.isBlank()) return
        crashLoopPrefs.edit().putBoolean("blocked_$fingerprint", true).apply()
    }

    fun clearCrashLoopBlock(fingerprint: String) {
        if (fingerprint.isBlank()) return
        crashLoopPrefs.edit().remove("blocked_$fingerprint").apply()
    }

    suspend fun ensureConnected(timeoutMs: Long = 10_000L): IEngineService? {
        serviceRef.get()?.let { existing ->
            if (runCatching { existing.ping() }.getOrDefault(false)) return existing
            serviceRef.set(null)
        }
        if (binding.compareAndSet(false, true)) {
            if (connectDeferred.isCompleted) connectDeferred = CompletableDeferred()
            val intent = Intent(appContext, EngineService::class.java)
            runCatching { appContext.startService(intent) }
            val ok = runCatching {
                appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            }.getOrDefault(false)
            if (!ok) {
                binding.set(false)
                if (!connectDeferred.isCompleted) connectDeferred.complete(null)
            }
        }
        return withTimeoutOrNull(timeoutMs) { connectDeferred.await() }
    }

    fun currentServiceOrNull(): IEngineService? = serviceRef.get()

    suspend fun <T> withService(block: (IEngineService) -> T): T? {
        val svc = ensureConnected() ?: return null
        return try {
            block(svc)
        } catch (_: DeadObjectException) {
            handleRemoteDeath()
            null
        } catch (_: Exception) {
            null
        }
    }

    fun unbind() {
        runCatching { appContext.unbindService(connection) }
        serviceRef.set(null)
        binding.set(false)
    }
}

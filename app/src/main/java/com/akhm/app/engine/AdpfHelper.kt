package com.akhm.app.engine

import android.content.Context
import android.os.Build
import android.os.PerformanceHintManager
import android.os.Process

/**
 * Optional Android Performance Hint (ADPF) wrapper (API 31+).
 * Switchable per model by the idle speed tuner.
 */
class AdpfHelper(private val context: Context) {
    private var session: PerformanceHintManager.Session? = null

    val isSupported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.getSystemService(Context.PERFORMANCE_HINT_SERVICE) != null

    fun startSession(targetWorkDurationNs: Long = 16_000_000L): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        stopSession()
        return runCatching {
            val mgr = context.getSystemService(Context.PERFORMANCE_HINT_SERVICE) as? PerformanceHintManager
                ?: return false
            val tids = intArrayOf(Process.myTid())
            session = mgr.createHintSession(tids, targetWorkDurationNs)
            session != null
        }.getOrDefault(false)
    }

    fun reportActualWork(actualDurationNs: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        runCatching {
            if (actualDurationNs > 0L) session?.reportActualWorkDuration(actualDurationNs)
        }
    }

    fun stopSession() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        runCatching { session?.close() }
        session = null
    }
}

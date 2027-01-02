package com.akhm.app.engine

import android.content.Context
import android.os.Build
import android.os.PowerManager

/**
 * Watches Android thermal status (API 29+) and scales thread count down when hot,
 * restoring to the tuned baseline when cool.
 */
class ThermalGovernor(
    context: Context,
    private val onThermalChanged: (scale: Float, statusLabel: String) -> Unit
) {
    private val powerManager: PowerManager? =
        context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private var listener: Any? = null

    @Volatile
    var currentScale: Float = 1.0f
        private set

    @Volatile
    var currentStatusLabel: String = "Nominal"
        private set

    fun start() {
        val pm = powerManager ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        updateFromStatus(pm.currentThermalStatus)
        val l = PowerManager.OnThermalStatusChangedListener { status ->
            updateFromStatus(status)
            onThermalChanged(currentScale, currentStatusLabel)
        }
        listener = l
        runCatching { pm.addThermalStatusListener(l) }
    }

    fun stop() {
        val pm = powerManager ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val l = listener as? PowerManager.OnThermalStatusChangedListener ?: return
        runCatching { pm.removeThermalStatusListener(l) }
        listener = null
    }

    private fun updateFromStatus(status: Int) {
        val (scale, label) = scaleForThermalStatus(status)
        currentScale = scale
        currentStatusLabel = label
    }

    companion object {
        fun scaleForThermalStatus(status: Int): Pair<Float, String> = when (status) {
            PowerManager.THERMAL_STATUS_NONE,
            PowerManager.THERMAL_STATUS_LIGHT -> 1.0f to "Nominal"
            PowerManager.THERMAL_STATUS_MODERATE -> 0.75f to "Warm"
            PowerManager.THERMAL_STATUS_SEVERE -> 0.50f to "Hot"
            PowerManager.THERMAL_STATUS_CRITICAL,
            PowerManager.THERMAL_STATUS_EMERGENCY,
            PowerManager.THERMAL_STATUS_SHUTDOWN -> 0.35f to "Critical"
            else -> 1.0f to "Nominal"
        }

        fun applyScale(baseThreads: Int, scale: Float): Int =
            (baseThreads * scale).toInt().coerceIn(1, baseThreads.coerceAtLeast(1))
    }
}

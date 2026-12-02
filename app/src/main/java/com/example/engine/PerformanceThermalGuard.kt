package com.example.engine

import android.content.Context
import android.os.Build
import android.os.PerformanceHintManager
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import com.example.model.FlowScale
import java.io.Closeable

/**
 * Manages an ADPF PerformanceHintSession pinned to the GPU render thread
 * and rate-limited PowerManager thermal headroom / status polling.
 * Must be created, polled, and closed on the render thread.
 */
class PerformanceThermalGuard(
    context: Context,
    private val requestedFlowScale: FlowScale,
    targetFps: Float,
) : Closeable {

    private val powerManager: PowerManager? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        context.getSystemService(PowerManager::class.java)
    } else {
        null
    }

    private val hintSession: PerformanceHintManager.Session? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        runCatching {
            val mgr = context.getSystemService(PerformanceHintManager::class.java)
            val targetNs = (1_000_000_000.0 / targetFps.coerceIn(12f, 240f).toDouble()).toLong()
                .coerceIn(4_000_000L, 83_333_333L)
            mgr?.createHintSession(intArrayOf(Process.myTid()), targetNs)
        }.getOrNull()
    } else {
        null
    }

    @Volatile
    private var thermalStatus: Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        runCatching { powerManager?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE }
            .getOrDefault(PowerManager.THERMAL_STATUS_NONE)
    } else {
        PowerManager.THERMAL_STATUS_NONE
    }

    private var thermalListener: Any? = null
    private var lastHeadroomCheckMs: Long = 0L
    private var lastHeadroom: Float = Float.NaN
    var currentFlowScale: FlowScale = requestedFlowScale
        private set

    init {
        val pm = powerManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pm != null) {
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                thermalStatus = status
            }
            val registered = runCatching {
                pm.addThermalStatusListener(listener)
                true
            }.getOrDefault(false)
            if (registered) {
                thermalListener = listener
            }
        }
        currentFlowScale = resolveEffectiveFlowScale(
            requested = requestedFlowScale,
            currentEffective = requestedFlowScale,
            thermalStatus = thermalStatus,
            thermalHeadroom = lastHeadroom,
        )
    }

    fun reportFrameWorkDuration(durationNanos: Long) {
        val session = hintSession
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && session != null && durationNanos > 0L) {
            runCatching {
                session.reportActualWorkDuration(durationNanos)
            }
        }
        refreshThermalScaleIfDue()
    }

    private fun refreshThermalScaleIfDue() {
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastHeadroomCheckMs < HEADROOM_POLL_INTERVAL_MS) {
            return
        }
        lastHeadroomCheckMs = nowMs

        val pm = powerManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pm != null) {
            runCatching {
                thermalStatus = pm.currentThermalStatus
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && pm != null) {
            runCatching {
                val headroom = pm.getThermalHeadroom(HEADROOM_FORECAST_SECONDS)
                lastHeadroom = if (headroom.isNaN() || headroom <= 0f) Float.NaN else headroom
            }
        }

        currentFlowScale = resolveEffectiveFlowScale(
            requested = requestedFlowScale,
            currentEffective = currentFlowScale,
            thermalStatus = thermalStatus,
            thermalHeadroom = lastHeadroom,
        )
    }

    override fun close() {
        val pm = powerManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pm != null) {
            val listener = thermalListener as? PowerManager.OnThermalStatusChangedListener
            if (listener != null) {
                runCatching { pm.removeThermalStatusListener(listener) }
            }
        }
        thermalListener = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { hintSession?.close() }
        }
    }

    companion object {
        private const val HEADROOM_POLL_INTERVAL_MS = 10_000L
        private const val HEADROOM_FORECAST_SECONDS = 10

        fun resolveEffectiveFlowScale(
            requested: FlowScale,
            currentEffective: FlowScale,
            thermalStatus: Int,
            thermalHeadroom: Float,
        ): FlowScale {
            val validHeadroom = !thermalHeadroom.isNaN() && thermalHeadroom > 0f
            val severeThermal = thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE ||
                (validHeadroom && thermalHeadroom >= 1.0f)
            val moderateThermal = thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE ||
                (validHeadroom && thermalHeadroom >= 0.95f)
            val coolEnoughToRecover = thermalStatus <= PowerManager.THERMAL_STATUS_LIGHT &&
                (!validHeadroom || thermalHeadroom <= 0.85f)

            return when {
                severeThermal -> FlowScale.TURBO_QUARTER
                moderateThermal -> when (requested) {
                    FlowScale.FULL -> FlowScale.HALF
                    FlowScale.HALF, FlowScale.TURBO_QUARTER -> FlowScale.TURBO_QUARTER
                }
                coolEnoughToRecover -> requested
                else -> currentEffective
            }
        }
    }
}

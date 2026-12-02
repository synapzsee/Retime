package com.example.engine

import android.content.Context
import android.os.Build
import android.os.PerformanceHintManager
import android.os.Process
import java.io.Closeable

/**
 * Lightweight Android ADPF PerformanceHintManager session wrapper.
 * Requests full-performance CPU/GPU scheduling without thermal throttling or power-efficiency caps.
 */
class AdpfBoostSessionHelper(
    context: Context,
    threadIds: IntArray = intArrayOf(Process.myTid()),
    targetWorkDurationNanos: Long = DEFAULT_TARGET_WORK_DURATION_NS,
) : Closeable {

    private var hintSession: PerformanceHintManager.Session? = null

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && threadIds.isNotEmpty()) {
            hintSession = runCatching {
                val mgr = context.getSystemService(PerformanceHintManager::class.java)
                val boundedTarget = targetWorkDurationNanos.coerceIn(2_000_000L, 83_333_333L)
                mgr?.createHintSession(threadIds, boundedTarget)?.also { session ->
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                        runCatching { session.setPreferPowerEfficiency(false) }
                    }
                }
            }.getOrNull()
        }
    }

    fun notifyWorkloadIncrease(reason: String = "retime_export") {
        val session = hintSession ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            runCatching {
                session.setPreferPowerEfficiency(false)
            }
            // Use reflective lookup where OEM Android 15/16 Java Session exposes notifyWorkloadIncrease
            runCatching {
                val method = session::class.java.getMethod(
                    "notifyWorkloadIncrease",
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    String::class.java,
                )
                method.invoke(session, true, true, reason)
            }
        }
    }

    fun reportWorkDuration(durationNanos: Long) {
        val session = hintSession ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && durationNanos > 0L) {
            runCatching {
                session.reportActualWorkDuration(durationNanos)
            }
        }
    }

    override fun close() {
        val session = hintSession ?: return
        hintSession = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { session.close() }
        }
    }

    companion object {
        const val DEFAULT_TARGET_WORK_DURATION_NS = 8_333_333L

        fun targetDurationForFps(targetFps: Float): Long {
            val clampedFps = targetFps.coerceIn(12f, 240f).toDouble()
            return (1_000_000_000.0 / clampedFps).toLong().coerceIn(4_000_000L, 83_333_333L)
        }
    }
}

package com.topaz.enhancer.video

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.annotation.RequiresApi
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class ThermalSnapshot(
    val thermalStatus: Int,
    val isSevereStatus: Boolean,
    val batteryTempC: Float?,
    val isOverheating: Boolean,
    val isCooledDown: Boolean
)

class ThermalMonitor(private val context: Context) {

    companion object {
        const val TEMP_PAUSE_THRESHOLD_C = 44.0f
        const val TEMP_RESUME_THRESHOLD_C = 40.5f
    }

    private val powerManager: PowerManager? =
        context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager

    private val latestThermalStatus = AtomicInteger(0)
    private val listenerRegistered = AtomicBoolean(false)
    private var api29Listener: Any? = null

    fun startMonitoring() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && powerManager != null) {
            if (listenerRegistered.compareAndSet(false, true)) {
                api29Listener = Api29ThermalHelper.register(powerManager) { status ->
                    latestThermalStatus.set(status)
                }
                latestThermalStatus.set(Api29ThermalHelper.currentStatus(powerManager))
            }
        }
    }

    fun stopMonitoring() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && powerManager != null) {
            if (listenerRegistered.compareAndSet(true, false)) {
                Api29ThermalHelper.unregister(powerManager, api29Listener)
                api29Listener = null
            }
        }
    }

    fun readSnapshot(): ThermalSnapshot {
        val status = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && powerManager != null) {
            val current = Api29ThermalHelper.currentStatus(powerManager)
            latestThermalStatus.set(current)
            current
        } else {
            0
        }

        val isSevereStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Api29ThermalHelper.isSevereOrAbove(status)
        } else {
            false
        }

        val batteryTempC = readBatteryTempC()
        val isTempHigh = batteryTempC != null && batteryTempC >= TEMP_PAUSE_THRESHOLD_C
        val isTempSafe = batteryTempC == null || batteryTempC <= TEMP_RESUME_THRESHOLD_C

        val isOverheating = isSevereStatus || isTempHigh
        val isCooledDown = !isSevereStatus && isTempSafe

        return ThermalSnapshot(
            thermalStatus = status,
            isSevereStatus = isSevereStatus,
            batteryTempC = batteryTempC,
            isOverheating = isOverheating,
            isCooledDown = isCooledDown
        )
    }

    private fun readBatteryTempC(): Float? {
        return try {
            val intent = context.applicationContext.registerReceiver(
                null,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            )
            val tenthsC = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                ?: Int.MIN_VALUE
            if (tenthsC != Int.MIN_VALUE && tenthsC > -1000 && tenthsC < 2000) {
                tenthsC / 10.0f
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private object Api29ThermalHelper {
        fun currentStatus(pm: PowerManager): Int {
            return try {
                pm.currentThermalStatus
            } catch (_: Throwable) {
                PowerManager.THERMAL_STATUS_NONE
            }
        }

        fun isSevereOrAbove(status: Int): Boolean {
            return status >= PowerManager.THERMAL_STATUS_SEVERE
        }

        fun register(pm: PowerManager, onStatusChanged: (Int) -> Unit): PowerManager.OnThermalStatusChangedListener? {
            return try {
                val listener = PowerManager.OnThermalStatusChangedListener { status ->
                    onStatusChanged(status)
                }
                pm.addThermalStatusListener(Executor { command -> command.run() }, listener)
                listener
            } catch (_: Throwable) {
                null
            }
        }

        fun unregister(pm: PowerManager, listenerObj: Any?) {
            val listener = listenerObj as? PowerManager.OnThermalStatusChangedListener ?: return
            try {
                pm.removeThermalStatusListener(listener)
            } catch (_: Throwable) {
            }
        }
    }
}

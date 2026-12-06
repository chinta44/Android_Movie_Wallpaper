package com.example.videowallpaper

import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager

/**
 * 端末のバッテリー状態に応じた動的スロットリング管理
 *
 * VideoWallpaperService の Engine から実際に呼び出され、
 * 評価結果（目標フレームレートと一時停止要否）が再生制御に反映される。
 */
class BatteryOptimizationManager(private val context: Context) {

    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager

    data class PowerProfile(
        val targetFrameRate: Float,
        val pausePlayback: Boolean,
        val muteAudio: Boolean = true
    )

    /** 現在のバッテリー残量（%）。取得できない場合は -1 */
    fun currentBatteryPct(): Int {
        return batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }

    fun isPowerSaveMode(): Boolean = powerManager.isPowerSaveMode

    fun evaluateCurrentProfile(): PowerProfile {
        val isPowerSave = powerManager.isPowerSaveMode
        val batteryPct = currentBatteryPct()

        return when {
            isPowerSave || (batteryPct in 0..LOW_BATTERY_THRESHOLD_PCT) -> PowerProfile(
                targetFrameRate = 15f,
                pausePlayback = true
            )
            batteryPct in (LOW_BATTERY_THRESHOLD_PCT + 1)..30 -> PowerProfile(
                targetFrameRate = 24f,
                pausePlayback = false
            )
            else -> PowerProfile(
                targetFrameRate = 30f,
                pausePlayback = false
            )
        }
    }

    companion object {
        /** この残量以下では「バッテリー低下」として扱い、再生を止める */
        const val LOW_BATTERY_THRESHOLD_PCT = 15
    }
}

package com.chinta44.moviewallpaper

import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager

/**
 * バッテリー状態に応じた再生プロファイルの評価。
 *
 * MovieWallpaperService の Engine から実際に呼び出され、
 * 「目標フレームレート」と「一時停止すべきか」が再生制御へ反映される。
 */
class PowerPolicy(context: Context) {

    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager

    data class Profile(
        /** Surface.setFrameRate へ渡す目標フレームレート */
        val targetFrameRate: Float,
        /** true の間は再生を止める（省電力モード / バッテリー低下） */
        val shouldPause: Boolean
    )

    /** 現在のバッテリー残量（%）。取得できない場合は -1 */
    fun currentBatteryPct(): Int =
        batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)

    fun isPowerSaveMode(): Boolean = powerManager.isPowerSaveMode

    fun evaluate(): Profile {
        val pct = currentBatteryPct()
        return when {
            isPowerSaveMode() || pct in 0..LOW_BATTERY_THRESHOLD_PCT ->
                Profile(targetFrameRate = 15f, shouldPause = true)
            pct in (LOW_BATTERY_THRESHOLD_PCT + 1)..30 ->
                Profile(targetFrameRate = 24f, shouldPause = false)
            else ->
                Profile(targetFrameRate = 30f, shouldPause = false)
        }
    }

    companion object {
        /** この残量以下では「バッテリー低下」として扱う */
        const val LOW_BATTERY_THRESHOLD_PCT = 15
    }
}

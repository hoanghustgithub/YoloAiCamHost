package com.tontonyuta.yoloaicam

data class BatterySnapshot(
    val tempCelsius: Float,
    val batteryPercent: Int,
    val isCharging: Boolean
)

/**
 * Thermal and battery guard with hysteresis.
 * Throttles to ECO (1 FPS) when temp >= 42.0C or battery <= 15% (not charging),
 * and automatically restores the user's selected mode once temp <= 38.0C and battery >= 20% (or charging).
 */
class ThermalBatteryGuard(
    private val hotTriggerC: Float = 42.0f,
    private val coolRestoreC: Float = 38.0f,
    private val lowBatteryPct: Int = 15,
    private val restoreBatteryPct: Int = 20
) {
    @Volatile
    var isThrottled: Boolean = false
        private set

    @Volatile
    var throttleReason: String? = null
        private set

    fun evaluate(userMode: ScanMode, snapshot: BatterySnapshot): ScanMode {
        val tempHot = snapshot.tempCelsius >= hotTriggerC
        val battLow = snapshot.batteryPercent in 1..lowBatteryPct && !snapshot.isCharging

        if (!isThrottled) {
            if (tempHot) {
                isThrottled = true
                throttleReason = "Quá nhiệt (${String.format(java.util.Locale.US, "%.1f", snapshot.tempCelsius)}°C)"
            } else if (battLow) {
                isThrottled = true
                throttleReason = "Pin yếu (${snapshot.batteryPercent}%)"
            }
        } else {
            val tempCooled = snapshot.tempCelsius <= coolRestoreC
            val battOk = snapshot.batteryPercent >= restoreBatteryPct || snapshot.isCharging
            if (tempCooled && battOk) {
                isThrottled = false
                throttleReason = null
            }
        }

        return if (isThrottled) ScanMode.ECO else userMode
    }
}

package com.tontonyuta.yoloaicam

enum class ScanMode(
    val intervalMs: Long,
    val useMotionGate: Boolean,
    val label: String
) {
    ECO(intervalMs = 1000L, useMotionGate = true, label = "Siêu tiết kiệm (1 FPS)"),
    BALANCED(intervalMs = 480L, useMotionGate = true, label = "Mát (2 FPS)"),
    MAX(intervalMs = 0L, useMotionGate = false, label = "Mượt (Max)");

    fun next(): ScanMode {
        val all = entries
        return all[(ordinal + 1) % all.size]
    }
}

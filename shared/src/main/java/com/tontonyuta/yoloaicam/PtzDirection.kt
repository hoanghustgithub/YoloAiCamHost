package com.tontonyuta.yoloaicam

enum class PtzDirection(val pan: Float, val tilt: Float, val label: String) {
    LEFT(-0.5f, 0.0f, "Trái"),
    RIGHT(0.5f, 0.0f, "Phải"),
    UP(0.0f, 0.5f, "Lên"),
    DOWN(0.0f, -0.5f, "Xuống")
}

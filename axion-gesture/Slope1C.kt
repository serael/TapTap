package com.axion.axgolive.util

/**
 * 1축 미분(Slope) 계산
 * 센서 값의 변화율을 계산
 */
class Slope1C {

    private var xDelta = 0.0f
    private var xRawLast = 0f

    fun init(x: Float) {
        xRawLast = x
    }

    fun update(value: Float, d: Float): Float {
        val x = value * d
        val delta = x - xRawLast
        xDelta = delta
        xRawLast = x
        return delta
    }
}

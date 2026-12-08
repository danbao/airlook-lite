package com.airlook.lite.protocol

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.sqrt

/**
 * Pure-Kotlin port of the accelerometer gyro-rotation logic in
 * `StreamSelf.doExecuteMJPEG()` and `MySurfaceView1.setRotate()`.
 */
class GyroStabilizer(private val windowSize: Int = 20) {
    private val dataX = LongArray(windowSize)
    private val dataY = LongArray(windowSize)
    private val dataZ = LongArray(windowSize)
    private var idx = 0
    private var sampleCount = 0
    private var lastAngleDeg = 0f

    fun update(accelRaw: Int, firmwareVersion: Int = 0): Float {
        val regX = (accelRaw ushr 20) and 0x3FF
        val regY = (accelRaw ushr 10) and 0x3FF
        val regZ = accelRaw and 0x3FF

        var x = regX.toLong()
        var y = regY.toLong()
        var z = regZ.toLong()
        if (x >= 512L) x = 1024L - x
        if (y >= 512L) y = 1024L - y
        if (z >= 512L) z = 1024L - z

        var angleRad = if (z == 0L) PI / 2.0 else atan(y.toDouble() / z.toDouble())
        if (regZ > 512) {
            angleRad = PI - angleRad
        }
        if (regY > 512) {
            angleRad = 2.0 * PI - angleRad
        }

        dataX[idx] = x
        dataY[idx] = y
        dataZ[idx] = z
        idx = (idx + 1) % windowSize
        if (sampleCount < windowSize) sampleCount++

        val count = if (sampleCount < windowSize) sampleCount else windowSize
        val stdX = stdDev(dataX, count)
        val stdY = stdDev(dataY, count)
        val stdZ = stdDev(dataZ, count)
        val isStill = sampleCount >= windowSize && stdX <= 3.0f && stdY <= 3.0f && stdZ <= 3.0f

        if (!isStill) {
            val baseDeg = if (abs(angleRad) > 0.01) {
                (angleRad * (180.0 / PI)).toFloat()
            } else {
                0f
            }
            lastAngleDeg = applyFirmwareOffset(baseDeg, firmwareVersion)
        }
        return lastAngleDeg
    }

    fun reset() {
        dataX.fill(0L)
        dataY.fill(0L)
        dataZ.fill(0L)
        idx = 0
        sampleCount = 0
        lastAngleDeg = 0f
    }

    companion object {
        fun applyFirmwareOffset(angleDeg: Float, firmwareVersion: Int): Float {
            val ver = firmwareVersion.toString()
            return when {
                ver.contains("865") || ver.contains("899") || ver.contains("866") ||
                    (890..897).any { ver.contains(it.toString()) } -> angleDeg + 180f
                (880..889).any { ver.contains(it.toString()) } -> angleDeg + 90f
                else -> angleDeg
            }
        }

        internal fun stdDev(arr: LongArray, count: Int): Float {
            if (count <= 0) return 0f
            var sum = 0.0
            for (i in 0 until count) sum += arr[i]
            val mean = sum / count
            var sq = 0.0
            for (i in 0 until count) {
                val diff = arr[i] - mean
                sq += diff * diff
            }
            return sqrt(sq / count).toFloat()
        }
    }
}

package com.airlook.lite.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GyroStabilizerTest {

    @Test
    fun firmwareVersionOffsets_matchExpectedAngles() {
        assertEquals(180f, GyroStabilizer.applyFirmwareOffset(0f, 86610), 0.01f)
        assertEquals(225f, GyroStabilizer.applyFirmwareOffset(45f, 89501), 0.01f)
        assertEquals(135f, GyroStabilizer.applyFirmwareOffset(45f, 88502), 0.01f)
        assertEquals(45f, GyroStabilizer.applyFirmwareOffset(45f, 10200), 0.01f)
    }

    @Test
    fun update_computesAngleAndStillnessHold() {
        val gyro = GyroStabilizer()
        // Pack regX=100, regY=100, regZ=100 -> atan(100/100)=45 deg
        val sample45 = (100 shl 20) or (100 shl 10) or 100
        val deg1 = gyro.update(sample45, firmwareVersion = 100)
        assertEquals(45f, deg1, 1.0f)

        // Feed 25 identical samples -> stillness filter holds angle, then a sudden small move
        // while window stdDev <= 3.0 should stay locked at 45 deg
        repeat(20) {
            gyro.update(sample45, firmwareVersion = 100)
        }
        val sampleTinyShift = (100 shl 20) or (101 shl 10) or 100
        val degStill = gyro.update(sampleTinyShift, firmwareVersion = 100)
        assertEquals(45f, degStill, 1.0f)

        // Large jump breaks stillness threshold
        val sampleZeroY = (100 shl 20) or (0 shl 10) or 100
        val degMoved = gyro.update(sampleZeroY, firmwareVersion = 100)
        assertTrue(degMoved < 10f)
    }
}

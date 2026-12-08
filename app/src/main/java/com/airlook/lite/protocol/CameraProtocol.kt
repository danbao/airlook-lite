package com.airlook.lite.protocol

import kotlin.math.roundToInt

enum class StreamTransport(val label: String) {
    UDP_FMT1("UDP-F1"),
    UDP_FMT2("UDP-F2"),
    UDP_FMT3("UDP-F3"),
    TCP_BOUNDARY("TCP-B"),
    TCP_RAW("TCP-RAW")
}

data class BatteryStatus(
    val percent: Int,
    val isCharging: Boolean,
    val isFull: Boolean,
    val isLowPower: Boolean,
    val isNewEquipment: Boolean
)

data class BoardInfo(
    val rawJson: String,
    val model: String?,
    val ssidHead: String?
)

data class CameraFrame(
    val jpegBytes: ByteArray,
    val width: Int,
    val height: Int,
    val accelerometer: Int,
    val transport: StreamTransport,
    val timestampMs: Long = System.currentTimeMillis()
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CameraFrame) return false
        return jpegBytes.contentEquals(other.jpegBytes) &&
            width == other.width &&
            height == other.height &&
            accelerometer == other.accelerometer &&
            transport == other.transport
    }

    override fun hashCode(): Int {
        var result = jpegBytes.contentHashCode()
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + accelerometer
        result = 31 * result + transport.hashCode()
        return result
    }
}

object CameraProtocol {
    const val DEFAULT_IP = "192.168.0.10"
    const val CMD_PORT = 50000
    const val UDP_STREAM_PORT = 8032
    const val TCP_STREAM_PORT = 7060

    const val MAGIC: Int = 0x9999
    const val CMD_GET_REMOTE_VERSION: Int = 0x1002
    const val CMD_GET_PWM: Int = 0x1015
    const val CMD_SET_PWM: Int = 0x1016
    const val CMD_GET_BATTERY: Int = 0x1017
    const val CMD_GET_BOARD_INFO: Int = 0x1060

    const val STREAM_CMD_START: Int = 1
    const val STREAM_CMD_STOP: Int = 2

    const val VIDEO_FORMAT_MJPEG = 1
    const val VIDEO_FORMAT_YUYV = 4

    fun readU16Le(buf: ByteArray, offset: Int): Int {
        return (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8)
    }

    fun readI32Le(buf: ByteArray, offset: Int): Int {
        return (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or
            ((buf[offset + 2].toInt() and 0xFF) shl 16) or
            ((buf[offset + 3].toInt() and 0xFF) shl 24)
    }

    fun readU32Le(buf: ByteArray, offset: Int): Long {
        return readI32Le(buf, offset).toLong() and 0xFFFFFFFFL
    }

    fun writeU16Le(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    fun writeU32Le(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    /**
     * Exact port of `encode_index` at 0xcbee8 in libmlcamera-2.5.so.
     * Unsigned 32-bit math is required to match ARM64 `udiv`/`msub` for large timestamps.
     */
    fun encodeIndex(seed: UInt, length: UInt): Int {
        if (length == 0u) return 0
        val parity = length.inv() and 1u
        val mixed = (((seed xor length) + length + parity) xor length)
        return (mixed % length).toInt()
    }

    fun xorChecksum(data: ByteArray, offset: Int, length: Int): Int {
        var acc = 0
        for (i in 0 until length) {
            acc = acc xor (data[offset + i].toInt() and 0xFF)
        }
        return acc and 0xFF
    }

    fun estimateBatteryMinutes(percent: Int, model: String?): Int {
        if (percent <= 0) return 0
        val m = model.orEmpty()
        val isLargeModel = m.contains("P5") || m.contains("H6") ||
            m.contains("H9") || m.contains("H5Pro") || m.contains("H5")
        return when {
            isLargeModel -> {
                if (percent >= 20) ((percent - 20) * 0.875 + 20.0).toInt() else percent
            }
            m.contains("P4") -> {
                if (percent >= 20) ((percent - 20) * 0.4375 + 15.0).toInt() else (percent * 15) / 20
            }
            else -> {
                if (percent >= 20) ((percent - 20) * 0.63 + 15.0).toInt() else (percent * 15) / 20
            }
        }.coerceAtLeast(0)
    }
}

package com.airlook.lite.protocol

import java.io.ByteArrayOutputStream

/**
 * Stateful parser for TCP port 7060 (`ML_PORT_SERIES5`) camera streams.
 * Supports both `"BoundaryS"..."BoundaryE"` framed packets (32-byte header + mid-byte XOR)
 * and raw MJPEG streams (`FF D8` ... `FF D9`).
 */
class TcpFrameParser {
    private enum class Mode {
        UNDETERMINED,
        BOUNDARY,
        RAW_MJPEG
    }

    private var mode = Mode.UNDETERMINED

    // BoundaryS / BoundaryE state
    private val boundaryAcc = ByteArrayOutputStream(65536)
    private var collectingFrame = false
    private var startMatchIdx = 0
    private var endMatchIdx = 0

    // Raw MJPEG state
    private val rawAcc = ByteArrayOutputStream(65536)
    private var rawState = 0 // 0=idle, 1=saw FF before D8, 2=in frame, 3=saw FF inside frame

    fun reset() {
        mode = Mode.UNDETERMINED
        boundaryAcc.reset()
        collectingFrame = false
        startMatchIdx = 0
        endMatchIdx = 0
        rawAcc.reset()
        rawState = 0
    }

    fun feed(chunk: ByteArray, length: Int = chunk.size): List<CameraFrame> {
        if (length <= 0 || length > chunk.size) return emptyList()

        if (mode == Mode.UNDETERMINED) {
            mode = if (length >= BOUNDARY_START.size && startsWith(chunk, BOUNDARY_START)) {
                Mode.BOUNDARY
            } else {
                Mode.RAW_MJPEG
            }
        }

        return when (mode) {
            Mode.BOUNDARY -> parseBoundary(chunk, length)
            Mode.RAW_MJPEG -> parseRawMjpeg(chunk, length)
            Mode.UNDETERMINED -> emptyList()
        }
    }

    private fun parseBoundary(chunk: ByteArray, length: Int): List<CameraFrame> {
        val frames = mutableListOf<CameraFrame>()
        for (i in 0 until length) {
            val b = chunk[i]
            if (collectingFrame) {
                if (boundaryAcc.size() >= MAX_FRAME_BYTES) {
                    collectingFrame = false
                    boundaryAcc.reset()
                    startMatchIdx = 0
                    endMatchIdx = 0
                    continue
                }
                boundaryAcc.write(b.toInt() and 0xFF)
            }

            // Match "BoundaryS"
            if (b == BOUNDARY_START[startMatchIdx]) {
                startMatchIdx++
                if (startMatchIdx == BOUNDARY_START.size) {
                    collectingFrame = true
                    boundaryAcc.reset()
                    startMatchIdx = 0
                    endMatchIdx = 0
                    continue
                }
            } else {
                startMatchIdx = if (b == BOUNDARY_START[0]) 1 else 0
            }

            if (collectingFrame) {
                // Match "BoundaryE"
                if (b == BOUNDARY_END[endMatchIdx]) {
                    endMatchIdx++
                    if (endMatchIdx == BOUNDARY_END.size) {
                        val raw = boundaryAcc.toByteArray()
                        collectingFrame = false
                        boundaryAcc.reset()
                        endMatchIdx = 0
                        decodeBoundaryFrame(raw)?.let { frames.add(it) }
                    }
                } else {
                    endMatchIdx = if (b == BOUNDARY_END[0]) 1 else 0
                }
            }
        }
        return frames
    }

    private fun decodeBoundaryFrame(rawWithEndMarker: ByteArray): CameraFrame? {
        val frameLen = rawWithEndMarker.size - BOUNDARY_END.size
        if (frameLen <= 32) return null

        val passFlag = rawWithEndMarker[1].toInt() and 0xFF
        val payloadLen = CameraProtocol.readI32Le(rawWithEndMarker, 4)
        val accel = CameraProtocol.readI32Le(rawWithEndMarker, 20)
        val width = CameraProtocol.readI32Le(rawWithEndMarker, 24)
        val height = CameraProtocol.readI32Le(rawWithEndMarker, 28)

        if (passFlag != 0) return null
        if (payloadLen <= 0 || payloadLen != frameLen - 32) return null

        val jpeg = rawWithEndMarker.copyOfRange(32, 32 + payloadLen)
        val mid = payloadLen ushr 1
        jpeg[mid] = (jpeg[mid].toInt() xor 0xFF).toByte()

        if (jpeg.size < 4 || (jpeg[0].toInt() and 0xFF) != 0xFF || (jpeg[1].toInt() and 0xFF) != 0xD8) {
            return null
        }

        // Trim trailing padding after EOI (FF D9) within the last 16 bytes (0xc81c8..0xc840c)
        val trimmedLen = findTrimmedJpegLength(jpeg)
        if (trimmedLen <= 0) return null
        val cleanJpeg = if (trimmedLen == jpeg.size) jpeg else jpeg.copyOf(trimmedLen)

        return CameraFrame(
            jpegBytes = cleanJpeg,
            width = width,
            height = height,
            accelerometer = accel,
            transport = StreamTransport.TCP_BOUNDARY
        )
    }

    private fun findTrimmedJpegLength(jpeg: ByteArray): Int {
        val startSearch = (jpeg.size - 16).coerceAtLeast(0)
        for (i in startSearch..jpeg.size - 2) {
            if ((jpeg[i].toInt() and 0xFF) == 0xFF && (jpeg[i + 1].toInt() and 0xFF) == 0xD9) {
                return i + 2
            }
        }
        return -1
    }

    private fun parseRawMjpeg(chunk: ByteArray, length: Int): List<CameraFrame> {
        val frames = mutableListOf<CameraFrame>()
        for (i in 0 until length) {
            val b = chunk[i].toInt() and 0xFF
            when (rawState) {
                0 -> {
                    if (b == 0xFF) {
                        rawAcc.reset()
                        rawAcc.write(b)
                        rawState = 1
                    }
                }
                1 -> {
                    if (b == 0xD8) {
                        rawAcc.write(b)
                        rawState = 2
                    } else if (b != 0xFF) {
                        rawAcc.reset()
                        rawState = 0
                    }
                }
                2 -> {
                    if (rawAcc.size() >= MAX_FRAME_BYTES) {
                        rawAcc.reset()
                        rawState = 0
                    } else {
                        rawAcc.write(b)
                        if (b == 0xFF) {
                            rawState = 3
                        }
                    }
                }
                3 -> {
                    if (rawAcc.size() >= MAX_FRAME_BYTES) {
                        rawAcc.reset()
                        rawState = 0
                    } else {
                        rawAcc.write(b)
                        when (b) {
                            0xD9 -> {
                                val bytes = rawAcc.toByteArray()
                                rawAcc.reset()
                                rawState = 0
                                frames.add(
                                    CameraFrame(
                                        jpegBytes = bytes,
                                        width = 0,
                                        height = 0,
                                        accelerometer = 0,
                                        transport = StreamTransport.TCP_RAW
                                    )
                                )
                            }
                            0xFF -> {
                                // Stay in state 3
                            }
                            else -> {
                                rawState = 2
                            }
                        }
                    }
                }
            }
        }
        return frames
    }

    private fun startsWith(buf: ByteArray, prefix: ByteArray): Boolean {
        for (i in prefix.indices) {
            if (buf[i] != prefix[i]) return false
        }
        return true
    }

    companion object {
        private val BOUNDARY_START = "BoundaryS".toByteArray(Charsets.US_ASCII)
        private val BOUNDARY_END = "BoundaryE".toByteArray(Charsets.US_ASCII)
        private const val MAX_FRAME_BYTES = 2 * 1024 * 1024
    }
}

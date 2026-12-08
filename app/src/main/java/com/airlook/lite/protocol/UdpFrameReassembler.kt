package com.airlook.lite.protocol

/**
 * Stateful reassembler for UDP port 8032 (`ML_PORT_SERIES3`) camera streams.
 * Supports Format 3 (51-byte header, double-buffered out-of-order slices + 1-byte obfuscation),
 * Format 1 (0x66 24-byte header), and Format 2 (1472-byte 0x5C0 lock-in 8-byte header).
 */
class UdpFrameReassembler {
    private class FrameSlot {
        var active = false
        var frameSeq = 0L
        var totalSize = 0
        var totalSlices = 0
        var receivedSlices = 0
        var encryptFlag = 0L
        var videoFormat = CameraProtocol.VIDEO_FORMAT_MJPEG
        var width = 0
        var height = 0
        var accel = 0
        var timestamp = 0L
        var slicesPresent = BooleanArray(0)
        var data = ByteArray(MAX_FRAME_BYTES)

        fun reset() {
            active = false
            frameSeq = 0L
            totalSize = 0
            totalSlices = 0
            receivedSlices = 0
            encryptFlag = 0L
            width = 0
            height = 0
            accel = 0
            timestamp = 0L
        }

        fun initFor(
            seq: Long,
            size: Int,
            slices: Int,
            encFlag: Long,
            fmt: Int,
            w: Int,
            h: Int,
            acc: Int,
            ts: Long
        ) {
            active = true
            frameSeq = seq
            totalSize = size
            totalSlices = slices
            receivedSlices = 0
            encryptFlag = encFlag
            videoFormat = fmt
            width = w
            height = h
            accel = acc
            timestamp = ts
            if (slicesPresent.size < slices) {
                slicesPresent = BooleanArray(slices)
            } else {
                slicesPresent.fill(false, 0, slices)
            }
        }
    }

    private val slotA = FrameSlot()
    private val slotB = FrameSlot()
    private var chunkSize: Int = DEFAULT_CHUNK_SIZE
    private var chunkMismatchCount = 0

    // Format 1 state
    private val fmt1Buf = ByteArray(MAX_FRAME_BYTES)
    private var fmt1Offset = 0
    private var fmt1FrameId = -1
    private var fmt1LastSeq = 0

    // Format 2 state
    private var isFormat2Locked = false
    private val fmt2Buf = ByteArray(MAX_FRAME_BYTES)
    private var fmt2Offset = 0
    private var fmt2PktCount = 0
    private var fmt2FrameId = 0
    private var fmt2SameIdInvalid = false

    fun reset() {
        slotA.reset()
        slotB.reset()
        chunkSize = DEFAULT_CHUNK_SIZE
        chunkMismatchCount = 0
        fmt1Offset = 0
        fmt1FrameId = -1
        fmt1LastSeq = 0
        isFormat2Locked = false
        fmt2Offset = 0
        fmt2PktCount = 0
        fmt2FrameId = 0
        fmt2SameIdInvalid = false
    }

    fun feedPacket(pkt: ByteArray, length: Int = pkt.size): CameraFrame? {
        if (length <= 0 || length > pkt.size) return null

        val firstByte = pkt[0].toInt() and 0xFF
        if (firstByte == 0x66 && !isFormat2Locked) {
            return handleFormat1(pkt, length)
        }

        if (length == FMT2_PACKET_SIZE && !isFormat2Locked) {
            isFormat2Locked = true
        }
        if (isFormat2Locked) {
            return handleFormat2(pkt, length)
        }

        return handleFormat3(pkt, length)
    }

    private fun handleFormat1(pkt: ByteArray, length: Int): CameraFrame? {
        if (length < 24) return null
        val role = pkt[1].toInt() and 0xFF
        val format = pkt[2].toInt() and 0xFF
        val frameId = pkt[3].toInt() and 0xFF
        val totalLen = CameraProtocol.readU32Le(pkt, 4).toInt()
        val width = CameraProtocol.readU16Le(pkt, 8)
        val height = CameraProtocol.readU16Le(pkt, 10)
        val seq = CameraProtocol.readU16Le(pkt, 12)
        val chunkLen = CameraProtocol.readU16Le(pkt, 14)
        val accel = CameraProtocol.readI32Le(pkt, 16)

        if (chunkLen <= 0 || 24 + chunkLen > length) return null

        when (role) {
            1 -> {
                if (chunkLen > fmt1Buf.size) {
                    fmt1Offset = 0
                    return null
                }
                System.arraycopy(pkt, 24, fmt1Buf, 0, chunkLen)
                fmt1Offset = chunkLen
                fmt1FrameId = frameId
                fmt1LastSeq = 0
                return null
            }
            3 -> {
                if (fmt1Offset == 0 || frameId != fmt1FrameId || seq != fmt1LastSeq + 1) {
                    fmt1Offset = 0
                    fmt1LastSeq = 0
                    return null
                }
                if (fmt1Offset + chunkLen > MAX_FMT1_FRAME_BYTES) {
                    fmt1Offset = 0
                    fmt1LastSeq = 0
                    return null
                }
                System.arraycopy(pkt, 24, fmt1Buf, fmt1Offset, chunkLen)
                fmt1Offset += chunkLen
                fmt1LastSeq = seq
                return null
            }
            2 -> {
                if (fmt1Offset == 0 || frameId != fmt1FrameId || seq != fmt1LastSeq + 1) {
                    fmt1Offset = 0
                    fmt1LastSeq = 0
                    return null
                }
                if (fmt1Offset + chunkLen > fmt1Buf.size) {
                    fmt1Offset = 0
                    fmt1LastSeq = 0
                    return null
                }
                System.arraycopy(pkt, 24, fmt1Buf, fmt1Offset, chunkLen)
                fmt1Offset += chunkLen
                val assembledLen = fmt1Offset
                fmt1Offset = 0
                fmt1LastSeq = 0
                if (assembledLen != totalLen || totalLen <= 0) {
                    return null
                }
                return CameraFrame(
                    jpegBytes = fmt1Buf.copyOf(totalLen),
                    width = width,
                    height = height,
                    accelerometer = accel,
                    transport = StreamTransport.UDP_FMT1
                )
            }
            else -> return null
        }
    }

    private fun handleFormat2(pkt: ByteArray, length: Int): CameraFrame? {
        if (length <= 8) return null
        val frameId = pkt[0].toInt() and 0xFF
        val isEnd = pkt[1].toInt() and 0xFF
        val totalPkts = pkt[2].toInt() and 0xFF
        val accel = CameraProtocol.readI32Le(pkt, 3)
        val payloadLen = length - 8

        if (fmt2FrameId == 0) {
            fmt2FrameId = frameId
        }
        if (frameId != fmt2FrameId) {
            fmt2FrameId = frameId
            fmt2SameIdInvalid = false
            fmt2Offset = 0
            fmt2PktCount = 0
        }

        if (fmt2SameIdInvalid) return null
        if (fmt2Offset + payloadLen > fmt2Buf.size) {
            fmt2Offset = 0
            fmt2PktCount = 0
            fmt2SameIdInvalid = true
            return null
        }

        System.arraycopy(pkt, 8, fmt2Buf, fmt2Offset, payloadLen)
        fmt2Offset += payloadLen
        fmt2PktCount++

        return when (isEnd) {
            0 -> null
            1 -> {
                val count = fmt2PktCount
                val totalSize = fmt2Offset
                fmt2Offset = 0
                fmt2PktCount = 0
                fmt2SameIdInvalid = false
                if (count == totalPkts && totalSize > 0) {
                    CameraFrame(
                        jpegBytes = fmt2Buf.copyOf(totalSize),
                        width = 1280,
                        height = 720,
                        accelerometer = accel,
                        transport = StreamTransport.UDP_FMT2
                    )
                } else {
                    null
                }
            }
            else -> {
                fmt2Offset = 0
                fmt2PktCount = 0
                fmt2SameIdInvalid = true
                null
            }
        }
    }

    private fun handleFormat3(pkt: ByteArray, length: Int): CameraFrame? {
        // Dynamic chunk size adaptation from 0xc9154..0xc91c8
        if (length == 0x59F || length == 0x5A1 || length == 0xB87 || length == 0x1000) {
            val candidate = length - FMT3_HEADER_SIZE
            if (candidate == chunkSize) {
                chunkMismatchCount = 0
            } else {
                chunkMismatchCount++
                if (chunkMismatchCount > 3) {
                    chunkSize = candidate
                    chunkMismatchCount = 0
                }
            }
        }

        if (length < FMT3_HEADER_SIZE) return null
        val subType = CameraProtocol.readU16Le(pkt, 2)
        if (subType != 3) return null

        val accel = CameraProtocol.readI32Le(pkt, 8)
        val encryptFlag = CameraProtocol.readU32Le(pkt, 16)
        val videoFormat = pkt[24].toInt() and 0xFF
        val frameSeq = CameraProtocol.readU32Le(pkt, 25)
        val totalFrameSize = CameraProtocol.readU32Le(pkt, 29).toInt()
        val sliceIndex = CameraProtocol.readU16Le(pkt, 33)
        val totalSlices = CameraProtocol.readU16Le(pkt, 35)
        val slicePayloadLen = CameraProtocol.readU16Le(pkt, 37)
        val width = CameraProtocol.readU16Le(pkt, 43)
        val height = CameraProtocol.readU16Le(pkt, 45)
        val frameTimestamp = CameraProtocol.readU32Le(pkt, 47)

        if (totalFrameSize <= 0 || totalFrameSize > MAX_FRAME_BYTES) return null
        if (totalSlices <= 0 || totalSlices > MAX_SLICES) return null
        if (sliceIndex !in 1..totalSlices) return null
        if (slicePayloadLen < 0 || FMT3_HEADER_SIZE + slicePayloadLen > length) return null

        val writeOffset = (sliceIndex - 1) * chunkSize
        if (writeOffset < 0 || writeOffset + slicePayloadLen > MAX_FRAME_BYTES) return null

        val targetSlot = when {
            slotA.active && slotA.frameSeq == frameSeq -> slotA
            slotB.active && slotB.frameSeq == frameSeq -> slotB
            !slotA.active || slotA.frameSeq < slotB.frameSeq -> {
                slotA.initFor(
                    seq = frameSeq,
                    size = totalFrameSize,
                    slices = totalSlices,
                    encFlag = encryptFlag,
                    fmt = videoFormat,
                    w = width,
                    h = height,
                    acc = accel,
                    ts = frameTimestamp
                )
                slotA
            }
            else -> {
                slotB.initFor(
                    seq = frameSeq,
                    size = totalFrameSize,
                    slices = totalSlices,
                    encFlag = encryptFlag,
                    fmt = videoFormat,
                    w = width,
                    h = height,
                    acc = accel,
                    ts = frameTimestamp
                )
                slotB
            }
        }

        val sliceZeroIdx = sliceIndex - 1
        if (targetSlot.slicesPresent[sliceZeroIdx]) {
            return null
        }

        System.arraycopy(pkt, FMT3_HEADER_SIZE, targetSlot.data, writeOffset, slicePayloadLen)
        targetSlot.slicesPresent[sliceZeroIdx] = true
        targetSlot.receivedSlices++
        targetSlot.accel = accel

        if (targetSlot.receivedSlices != targetSlot.totalSlices) {
            return null
        }

        val frameBytes = targetSlot.data.copyOf(targetSlot.totalSize)
        val ts = targetSlot.timestamp
        val enc = targetSlot.encryptFlag
        val w = targetSlot.width
        val h = targetSlot.height
        val acc = targetSlot.accel
        targetSlot.reset()

        if (enc != 0x22L) {
            val idx = CameraProtocol.encodeIndex(ts.toUInt(), frameBytes.size.toUInt())
            frameBytes[idx] = (frameBytes[idx].toInt() xor 0xFF).toByte()
        }

        return CameraFrame(
            jpegBytes = frameBytes,
            width = w,
            height = h,
            accelerometer = acc,
            transport = StreamTransport.UDP_FMT3
        )
    }

    companion object {
        const val DEFAULT_CHUNK_SIZE = 1390
        const val FMT3_HEADER_SIZE = 51
        const val FMT2_PACKET_SIZE = 0x5C0
        const val MAX_FRAME_BYTES = 1_048_576
        const val MAX_FMT1_FRAME_BYTES = 983_041
        const val MAX_SLICES = 1024
    }
}

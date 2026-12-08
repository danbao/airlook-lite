package com.airlook.lite.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class StreamParsersTest {

    private fun fakeJpeg(size: Int): ByteArray {
        val data = ByteArray(size) { ((it * 31 + 7) and 0xFF).toByte() }
        data[0] = 0xFF.toByte()
        data[1] = 0xD8.toByte()
        data[size - 2] = 0xFF.toByte()
        data[size - 1] = 0xD9.toByte()
        return data
    }

    private fun buildFmt3Packet(
        frameSeq: Int,
        totalSize: Int,
        sliceIndex: Int,
        totalSlices: Int,
        payload: ByteArray,
        encryptFlag: Int = 0,
        timestamp: Int = 0x12345678,
        accel: Int = 0x11223344,
        width: Int = 1280,
        height: Int = 720
    ): ByteArray {
        val pkt = ByteArray(51 + payload.size)
        CameraProtocol.writeU16Le(pkt, 2, 3)
        CameraProtocol.writeU32Le(pkt, 8, accel)
        CameraProtocol.writeU32Le(pkt, 16, encryptFlag)
        pkt[24] = 1
        CameraProtocol.writeU32Le(pkt, 25, frameSeq)
        CameraProtocol.writeU32Le(pkt, 29, totalSize)
        CameraProtocol.writeU16Le(pkt, 33, sliceIndex)
        CameraProtocol.writeU16Le(pkt, 35, totalSlices)
        CameraProtocol.writeU16Le(pkt, 37, payload.size)
        CameraProtocol.writeU16Le(pkt, 43, width)
        CameraProtocol.writeU16Le(pkt, 45, height)
        CameraProtocol.writeU32Le(pkt, 47, timestamp)
        System.arraycopy(payload, 0, pkt, 51, payload.size)
        return pkt
    }

    @Test
    fun udpFormat3_outOfOrderEncryptedAndInterleaved() {
        val reassembler = UdpFrameReassembler()
        val jpeg1 = fakeJpeg(3000)
        val ts1 = 0x90ABCDEF.toInt()
        val enc1 = jpeg1.copyOf()
        val obfIdx1 = CameraProtocol.encodeIndex(ts1.toUInt(), enc1.size.toUInt())
        enc1[obfIdx1] = (enc1[obfIdx1].toInt() xor 0xFF).toByte()

        val jpeg2 = fakeJpeg(1600)

        val f1s1 = buildFmt3Packet(10, enc1.size, 1, 3, enc1.copyOfRange(0, 1390), encryptFlag = 0, timestamp = ts1)
        val f1s2 = buildFmt3Packet(10, enc1.size, 2, 3, enc1.copyOfRange(1390, 2780), encryptFlag = 0, timestamp = ts1)
        val f1s3 = buildFmt3Packet(10, enc1.size, 3, 3, enc1.copyOfRange(2780, 3000), encryptFlag = 0, timestamp = ts1)

        // Frame 2 interleaved unencrypted (encryptFlag = 0x22)
        val f2s1 = buildFmt3Packet(11, jpeg2.size, 1, 2, jpeg2.copyOfRange(0, 1390), encryptFlag = 0x22)
        val f2s2 = buildFmt3Packet(11, jpeg2.size, 2, 2, jpeg2.copyOfRange(1390, 1600), encryptFlag = 0x22)

        assertNull(reassembler.feedPacket(f1s3))
        assertNull(reassembler.feedPacket(f1s3)) // duplicate slice ignored
        assertNull(reassembler.feedPacket(f2s1))
        assertNull(reassembler.feedPacket(f1s1))

        val out1 = reassembler.feedPacket(f1s2)
        assertNotNull(out1)
        assertEquals(StreamTransport.UDP_FMT3, out1!!.transport)
        assertEquals(1280, out1.width)
        assertEquals(720, out1.height)
        assertArrayEquals(jpeg1, out1.jpegBytes)

        val out2 = reassembler.feedPacket(f2s2)
        assertNotNull(out2)
        assertArrayEquals(jpeg2, out2!!.jpegBytes)
    }

    @Test
    fun udpFormat1_reassemblesStartMiddleEnd() {
        val reassembler = UdpFrameReassembler()
        val jpeg = fakeJpeg(1500)

        fun fmt1(role: Int, seq: Int, slice: ByteArray): ByteArray {
            val p = ByteArray(24 + slice.size)
            p[0] = 0x66
            p[1] = role.toByte()
            p[2] = 1
            p[3] = 7
            CameraProtocol.writeU32Le(p, 4, jpeg.size)
            CameraProtocol.writeU16Le(p, 8, 640)
            CameraProtocol.writeU16Le(p, 10, 480)
            CameraProtocol.writeU16Le(p, 12, seq)
            CameraProtocol.writeU16Le(p, 14, slice.size)
            CameraProtocol.writeU32Le(p, 16, 0x01020304)
            System.arraycopy(slice, 0, p, 24, slice.size)
            return p
        }

        assertNull(reassembler.feedPacket(fmt1(1, 0, jpeg.copyOfRange(0, 500))))
        assertNull(reassembler.feedPacket(fmt1(3, 1, jpeg.copyOfRange(500, 1000))))
        val frame = reassembler.feedPacket(fmt1(2, 2, jpeg.copyOfRange(1000, 1500)))
        assertNotNull(frame)
        assertEquals(StreamTransport.UDP_FMT1, frame!!.transport)
        assertEquals(640, frame.width)
        assertEquals(480, frame.height)
        assertArrayEquals(jpeg, frame.jpegBytes)
    }

    @Test
    fun tcpBoundary_handlesSplitMarkersPaddingAndXor() {
        val parser = TcpFrameParser()
        val cleanJpeg = fakeJpeg(800)
        // Add 5 bytes trailing padding after EOI + invert middle byte
        val padded = cleanJpeg + byteArrayOf(0x00, 0x11, 0x22, 0x33, 0x44)
        padded[padded.size ushr 1] = (padded[padded.size ushr 1].toInt() xor 0xFF).toByte()

        val header = ByteArray(32)
        header[1] = 0 // passFlag ok
        header[2] = 1
        CameraProtocol.writeU32Le(header, 4, padded.size)
        CameraProtocol.writeU32Le(header, 20, 0x00102030)
        CameraProtocol.writeU32Le(header, 24, 1280)
        CameraProtocol.writeU32Le(header, 28, 720)

        val fullStream = "BoundaryS".toByteArray() + header + padded + "BoundaryE".toByteArray()
        // Feed in small irregular chunks to verify marker state machine across boundaries
        val collected = mutableListOf<CameraFrame>()
        var off = 0
        val chunkSizes = listOf(12, 30, 100, 500, fullStream.size)
        for (sz in chunkSizes) {
            if (off >= fullStream.size) break
            val end = (off + sz).coerceAtMost(fullStream.size)
            collected.addAll(parser.feed(fullStream.copyOfRange(off, end)))
            off = end
        }
        assertEquals(1, collected.size)
        assertEquals(StreamTransport.TCP_BOUNDARY, collected[0].transport)
        assertEquals(1280, collected[0].width)
        assertEquals(720, collected[0].height)
        assertEquals(0x00102030, collected[0].accelerometer)
        assertArrayEquals(cleanJpeg, collected[0].jpegBytes)
    }

    @Test
    fun tcpRawMjpeg_parsesAcrossArbitraryChunks() {
        val parser = TcpFrameParser()
        val j1 = fakeJpeg(320)
        val j2 = fakeJpeg(410)
        val stream = byteArrayOf(0x01, 0x02) + j1 + byteArrayOf(0x00) + j2

        val collected = mutableListOf<CameraFrame>()
        var off = 0
        while (off < stream.size) {
            val end = (off + 77).coerceAtMost(stream.size)
            collected.addAll(parser.feed(stream.copyOfRange(off, end)))
            off = end
        }
        assertEquals(2, collected.size)
        assertEquals(StreamTransport.TCP_RAW, collected[0].transport)
        assertArrayEquals(j1, collected[0].jpegBytes)
        assertArrayEquals(j2, collected[1].jpegBytes)
    }
}

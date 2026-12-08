package com.airlook.lite.protocol

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LoopbackProtocolIntegrationTest {

    @Test
    fun commandClient_roundTripsBatteryVersionAndBoardInfoOverUdp() {
        DatagramSocket(0).use { server ->
            server.soTimeout = 3000
            val latch = CountDownLatch(1)
            val serverThread = Thread {
                latch.countDown()
                val buf = ByteArray(1024)
                val pkt = DatagramPacket(buf, buf.size)
                repeat(3) {
                    server.receive(pkt)
                    val cmdId = CameraProtocol.readU16Le(buf, 2)
                    val seq = CameraProtocol.readI32Le(buf, 4)
                    val resp = when (cmdId) {
                        CameraProtocol.CMD_GET_BATTERY -> ByteArray(24).apply {
                            CameraProtocol.writeU16Le(this, 0, CameraProtocol.MAGIC)
                            CameraProtocol.writeU16Le(this, 2, cmdId)
                            CameraProtocol.writeU32Le(this, 4, seq)
                            CameraProtocol.writeU32Le(this, 8, 0)
                            CameraProtocol.writeU32Le(this, 16, 0x0001_0000 or 85)
                        }
                        CameraProtocol.CMD_GET_REMOTE_VERSION -> ByteArray(24).apply {
                            CameraProtocol.writeU16Le(this, 0, CameraProtocol.MAGIC)
                            CameraProtocol.writeU16Le(this, 2, cmdId)
                            CameraProtocol.writeU32Le(this, 4, seq)
                            CameraProtocol.writeU32Le(this, 8, 1)
                            CameraProtocol.writeU32Le(this, 16, 86609)
                        }
                        CameraProtocol.CMD_GET_BOARD_INFO -> {
                            val json = """{"model":"JesHome-H9","ssid_head":"AIR-"}""".toByteArray()
                            val xor = CameraProtocol.xorChecksum(json, 0, json.size)
                            ByteArray(24 + json.size).apply {
                                CameraProtocol.writeU16Le(this, 0, CameraProtocol.MAGIC)
                                CameraProtocol.writeU16Le(this, 2, cmdId)
                                CameraProtocol.writeU32Le(this, 4, seq)
                                CameraProtocol.writeU32Le(this, 8, xor)
                                CameraProtocol.writeU32Le(this, 12, json.size)
                                System.arraycopy(json, 0, this, 24, json.size)
                            }
                        }
                        else -> ByteArray(24)
                    }
                    server.send(DatagramPacket(resp, resp.size, pkt.address, pkt.port))
                }
            }
            serverThread.start()
            assertTrue(latch.await(1, TimeUnit.SECONDS))

            val client = CameraCommandClient(ip = "127.0.0.1", port = server.localPort)
            val bat = client.getBattery()
            assertNotNull(bat)
            assertEquals(85, bat!!.percent)

            assertEquals(86609, client.getRemoteVersion())

            val board = client.getBoardInfo()
            assertNotNull(board)
            assertEquals("JesHome-H9", board!!.model)
            assertEquals("AIR-", board.ssidHead)
            serverThread.join(2000)
        }
    }

    @Test
    fun udpStreamClient_receivesEncryptedFmt3FrameOverLoopback() = runBlocking {
        val expectedJpeg = ByteArray(2000) { (it * 13).toByte() }.apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xD8.toByte()
            this[size - 2] = 0xFF.toByte()
            this[size - 1] = 0xD9.toByte()
        }
        val ts = 0x20261208
        val encJpeg = expectedJpeg.copyOf()
        val idx = CameraProtocol.encodeIndex(ts.toUInt(), encJpeg.size.toUInt())
        encJpeg[idx] = (encJpeg[idx].toInt() xor 0xFF).toByte()

        DatagramSocket(0).use { server ->
            server.soTimeout = 3000
            val serverJob = launch(Dispatchers.IO) {
                val buf = ByteArray(128)
                val req = DatagramPacket(buf, buf.size)
                server.receive(req)
                assertEquals(CameraProtocol.MAGIC, CameraProtocol.readU16Le(buf, 0))
                assertEquals(CameraProtocol.STREAM_CMD_START, CameraProtocol.readU16Le(buf, 2))

                fun sendSlice(sliceIdx: Int, sliceBytes: ByteArray) {
                    val pkt = ByteArray(51 + sliceBytes.size)
                    CameraProtocol.writeU16Le(pkt, 2, 3)
                    CameraProtocol.writeU32Le(pkt, 16, 0) // encrypted
                    pkt[24] = 1
                    CameraProtocol.writeU32Le(pkt, 25, 1)
                    CameraProtocol.writeU32Le(pkt, 29, encJpeg.size)
                    CameraProtocol.writeU16Le(pkt, 33, sliceIdx)
                    CameraProtocol.writeU16Le(pkt, 35, 2)
                    CameraProtocol.writeU16Le(pkt, 37, sliceBytes.size)
                    CameraProtocol.writeU16Le(pkt, 43, 1280)
                    CameraProtocol.writeU16Le(pkt, 45, 720)
                    CameraProtocol.writeU32Le(pkt, 47, ts)
                    System.arraycopy(sliceBytes, 0, pkt, 51, sliceBytes.size)
                    server.send(DatagramPacket(pkt, pkt.size, req.address, req.port))
                }

                sendSlice(1, encJpeg.copyOfRange(0, 1390))
                sendSlice(2, encJpeg.copyOfRange(1390, 2000))
            }

            var received: CameraFrame? = null
            val client = UdpStreamClient(ip = "127.0.0.1", port = server.localPort)
            withTimeout(3000) {
                val streamJob = launch(Dispatchers.IO) {
                    client.streamFrames { frame ->
                        received = frame
                    }
                }
                while (received == null) {
                    kotlinx.coroutines.delay(20)
                }
                streamJob.cancel()
            }
            serverJob.join()
            assertNotNull(received)
            assertArrayEquals(expectedJpeg, received!!.jpegBytes)
        }
    }

    @Test
    fun tcpStreamClient_receivesBoundaryFrameOverLoopback() = runBlocking {
        val expectedJpeg = ByteArray(600) { (it * 7).toByte() }.apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xD8.toByte()
            this[size - 2] = 0xFF.toByte()
            this[size - 1] = 0xD9.toByte()
        }
        val encPayload = expectedJpeg.copyOf()
        val mid = encPayload.size ushr 1
        encPayload[mid] = (encPayload[mid].toInt() xor 0xFF).toByte()

        val header = ByteArray(32).apply {
            this[2] = 1
            CameraProtocol.writeU32Le(this, 4, encPayload.size)
            CameraProtocol.writeU32Le(this, 24, 640)
            CameraProtocol.writeU32Le(this, 28, 480)
        }
        val wire = "BoundaryS".toByteArray() + header + encPayload + "BoundaryE".toByteArray()

        ServerSocket(0).use { server ->
            val serverJob = launch(Dispatchers.IO) {
                server.accept().use { sock ->
                    sock.getOutputStream().write(wire)
                    sock.getOutputStream().flush()
                }
            }
            var received: CameraFrame? = null
            val client = TcpStreamClient(ip = "127.0.0.1", port = server.localPort)
            withTimeout(3000) {
                val streamJob = launch(Dispatchers.IO) {
                    client.streamFrames { frame ->
                        received = frame
                    }
                }
                while (received == null) {
                    kotlinx.coroutines.delay(20)
                }
                streamJob.cancel()
            }
            serverJob.join()
            assertNotNull(received)
            assertEquals(640, received!!.width)
            assertEquals(480, received!!.height)
            assertArrayEquals(expectedJpeg, received!!.jpegBytes)
        }
    }
}

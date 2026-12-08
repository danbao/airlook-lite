package com.airlook.lite.protocol

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

class UdpStreamClient(
    private val ip: String = CameraProtocol.DEFAULT_IP,
    private val port: Int = CameraProtocol.UDP_STREAM_PORT,
    private val socketFactory: () -> DatagramSocket = { DatagramSocket() }
) {
    private fun buildStreamControlPacket(cmd: Int): ByteArray {
        val pkt = ByteArray(24)
        CameraProtocol.writeU16Le(pkt, 0, CameraProtocol.MAGIC)
        CameraProtocol.writeU16Le(pkt, 2, cmd)
        return pkt
    }

    private fun sendControlBurst(socket: DatagramSocket, address: InetAddress, cmd: Int) {
        val pktBytes = buildStreamControlPacket(cmd)
        val pkt = DatagramPacket(pktBytes, pktBytes.size, address, port)
        repeat(11) {
            try {
                socket.send(pkt)
            } catch (_: Exception) {
                return
            }
        }
    }

    suspend fun streamFrames(onFrame: suspend (CameraFrame) -> Unit) {
        val reassembler = UdpFrameReassembler()
        var socket: DatagramSocket? = null
        var address: InetAddress? = null
        try {
            while (currentCoroutineContext().isActive) {
                try {
                    socket = socketFactory().apply {
                        soTimeout = 200
                        receiveBufferSize = 256 * 1024
                    }
                    address = InetAddress.getByName(ip)
                    break
                } catch (_: Exception) {
                    delay(100)
                }
            }
            val activeSocket = socket ?: return
            val targetAddr = address ?: return

            sendControlBurst(activeSocket, targetAddr, CameraProtocol.STREAM_CMD_START)
            var lastKeepaliveMs = System.currentTimeMillis()
            val recvBuf = ByteArray(4296)
            val recvPkt = DatagramPacket(recvBuf, recvBuf.size)

            while (currentCoroutineContext().isActive) {
                val now = System.currentTimeMillis()
                if (now - lastKeepaliveMs >= 1001L) {
                    sendControlBurst(activeSocket, targetAddr, CameraProtocol.STREAM_CMD_START)
                    lastKeepaliveMs = now
                }
                try {
                    recvPkt.length = recvBuf.size
                    activeSocket.receive(recvPkt)
                    if (recvPkt.length > 0) {
                        val frame = reassembler.feedPacket(recvBuf, recvPkt.length)
                        if (frame != null) {
                            onFrame(frame)
                        }
                    }
                } catch (_: SocketTimeoutException) {
                    // Normal receive timeout; loop checks coroutine active and keepalive
                } catch (_: Exception) {
                    delay(50)
                }
            }
        } finally {
            val activeSocket = socket
            val targetAddr = address
            if (activeSocket != null && targetAddr != null && !activeSocket.isClosed) {
                sendControlBurst(activeSocket, targetAddr, CameraProtocol.STREAM_CMD_STOP)
            }
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }
}

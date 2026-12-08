package com.airlook.lite.protocol

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger

class CameraCommandClient(
    private val ip: String = CameraProtocol.DEFAULT_IP,
    private val port: Int = CameraProtocol.CMD_PORT,
    private val socketFactory: () -> DatagramSocket = { DatagramSocket() }
) {
    private val seqCounter = AtomicInteger(0)

    fun buildCommandPacket(cmdId: Int, seq: Int, arg0: Int = 0): ByteArray {
        val buf = ByteArray(24)
        CameraProtocol.writeU16Le(buf, 0, CameraProtocol.MAGIC)
        CameraProtocol.writeU16Le(buf, 2, cmdId)
        CameraProtocol.writeU32Le(buf, 4, seq)
        CameraProtocol.writeU32Le(buf, 8, arg0)
        return buf
    }

    fun parseBatteryResponse(resp: ByteArray): BatteryStatus? {
        if (resp.size < 20) return null
        if (CameraProtocol.readU16Le(resp, 0) != CameraProtocol.MAGIC ||
            CameraProtocol.readU16Le(resp, 2) != CameraProtocol.CMD_GET_BATTERY
        ) {
            return null
        }
        val raw0 = CameraProtocol.readI32Le(resp, 8)
        val raw16 = CameraProtocol.readU32Le(resp, 16)
        val isNewEquipment = (raw16 and 0x10000L) != 0L
        val percent = if (isNewEquipment) (raw16 and 0xFFFFL).toInt() else -1
        val flags = (raw0 ushr 16) and 0xFF
        val isCharging = (flags and 0x01) != 0
        val isFull = isCharging && ((flags and 0x02) != 0)
        val isLowPower = (flags and 0x08) != 0
        return BatteryStatus(
            percent = percent,
            isCharging = isCharging,
            isFull = isFull,
            isLowPower = isLowPower,
            isNewEquipment = isNewEquipment
        )
    }

    fun parseRemoteVersionResponse(resp: ByteArray): Int? {
        if (resp.size < 20) return null
        if (CameraProtocol.readU16Le(resp, 0) != CameraProtocol.MAGIC ||
            CameraProtocol.readU16Le(resp, 2) != CameraProtocol.CMD_GET_REMOTE_VERSION
        ) {
            return null
        }
        val w2 = CameraProtocol.readI32Le(resp, 8)
        if (w2 == 0) return 0
        val w8 = CameraProtocol.readU32Le(resp, 16)
        return if (w8 in 1L..9_999_998L) w8.toInt() else 0
    }

    fun parseBoardInfoResponse(resp: ByteArray): BoardInfo? {
        if (resp.size < 24) return null
        if (CameraProtocol.readU16Le(resp, 0) != CameraProtocol.MAGIC ||
            CameraProtocol.readU16Le(resp, 2) != CameraProtocol.CMD_GET_BOARD_INFO
        ) {
            return null
        }
        val expectedXor = CameraProtocol.readU32Le(resp, 8).toInt() and 0xFF
        val payloadLen = CameraProtocol.readI32Le(resp, 12)
        if (payloadLen <= 0 || payloadLen > 1400 || 24 + payloadLen > resp.size) {
            return null
        }
        val actualXor = CameraProtocol.xorChecksum(resp, 24, payloadLen)
        if (actualXor != expectedXor) {
            return null
        }
        val jsonText = String(resp, 24, payloadLen, Charsets.UTF_8).trimEnd('\u0000')
        return BoardInfo(
            rawJson = jsonText,
            model = extractJsonStringField(jsonText, "model"),
            ssidHead = extractJsonStringField(jsonText, "ssid_head")
        )
    }

    private fun extractJsonStringField(json: String, key: String): String? {
        val pattern = Regex(""""${Regex.escape(key)}"\s*:\s*"([^"\\]*)"""")
        return pattern.find(json)?.groupValues?.getOrNull(1)?.takeIf { it.isNotEmpty() }
    }

    fun sendAndReceive(
        cmdId: Int,
        arg0: Int = 0,
        maxRespLen: Int = 1024,
        retries: Int = 4,
        timeoutMs: Int = 200
    ): ByteArray? {
        val seq = seqCounter.incrementAndGet()
        val req = buildCommandPacket(cmdId, seq, arg0)
        return try {
            socketFactory().use { socket ->
                socket.soTimeout = timeoutMs
                val address = InetAddress.getByName(ip)
                val sendPkt = DatagramPacket(req, req.size, address, port)
                val recvBuf = ByteArray(maxRespLen)
                val recvPkt = DatagramPacket(recvBuf, recvBuf.size)
                repeat(retries) {
                    try {
                        socket.send(sendPkt)
                        recvPkt.length = recvBuf.size
                        socket.receive(recvPkt)
                        if (recvPkt.length >= 4 &&
                            CameraProtocol.readU16Le(recvBuf, 0) == CameraProtocol.MAGIC &&
                            CameraProtocol.readU16Le(recvBuf, 2) == cmdId
                        ) {
                            return recvBuf.copyOf(recvPkt.length)
                        }
                    } catch (_: Exception) {
                        // Retry on timeout or transient error
                    }
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun getBattery(): BatteryStatus? {
        val resp = sendAndReceive(CameraProtocol.CMD_GET_BATTERY, maxRespLen = 1024) ?: return null
        return parseBatteryResponse(resp)
    }

    fun getRemoteVersion(): Int? {
        val resp = sendAndReceive(CameraProtocol.CMD_GET_REMOTE_VERSION, maxRespLen = 1024) ?: return null
        return parseRemoteVersionResponse(resp)
    }

    fun getBoardInfo(): BoardInfo? {
        val resp = sendAndReceive(CameraProtocol.CMD_GET_BOARD_INFO, maxRespLen = 1400) ?: return null
        return parseBoardInfoResponse(resp)
    }

    fun getLedPwm(): Int? {
        val resp = sendAndReceive(CameraProtocol.CMD_GET_PWM, maxRespLen = 1024) ?: return null
        if (resp.size < 12) return null
        return CameraProtocol.readI32Le(resp, 8)
    }

    fun setLedPwm(level: Int): Boolean {
        val resp = sendAndReceive(CameraProtocol.CMD_SET_PWM, arg0 = level, maxRespLen = 1024)
        return resp != null
    }
}

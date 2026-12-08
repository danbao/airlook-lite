package com.airlook.lite.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraProtocolTest {

    @Test
    fun encodeIndex_matchesArm64Algorithm() {
        // Test even and odd lengths, zero seed, and large unsigned > 2^31 seeds
        val cases = listOf(
            0u to 100u,
            1u to 100u,
            12345u to 2048u,
            0x8000_0005u to 1390u,
            0xFFFF_FFF0u to 7777u,
            42u to 1u
        )
        for ((seed, len) in cases) {
            val parity = len.inv() and 1u
            val expected = ((((seed xor len) + len + parity) xor len) % len).toInt()
            assertEquals(expected, CameraProtocol.encodeIndex(seed, len))
        }
        assertEquals(0, CameraProtocol.encodeIndex(99u, 0u))
    }

    @Test
    fun parseBatteryResponse_newEquipmentStates() {
        val client = CameraCommandClient()

        // Discharging 78%, not charging, not low power
        val resp = ByteArray(24)
        CameraProtocol.writeU16Le(resp, 0, CameraProtocol.MAGIC)
        CameraProtocol.writeU16Le(resp, 2, CameraProtocol.CMD_GET_BATTERY)
        CameraProtocol.writeU32Le(resp, 8, 0x0000_0000) // flags=0
        CameraProtocol.writeU32Le(resp, 16, 0x0001_0000 or 78)
        val b1 = client.parseBatteryResponse(resp)!!
        assertTrue(b1.isNewEquipment)
        assertEquals(78, b1.percent)
        assertFalse(b1.isCharging)
        assertFalse(b1.isFull)
        assertFalse(b1.isLowPower)

        // Charging + Full (flags bit0=1, bit1=1 -> 0x03 in upper 16 bits)
        CameraProtocol.writeU32Le(resp, 8, 0x0003_0000)
        val b2 = client.parseBatteryResponse(resp)!!
        assertTrue(b2.isCharging)
        assertTrue(b2.isFull)

        // Legacy equipment (bit 16 unset -> percent = -1)
        CameraProtocol.writeU32Le(resp, 16, 55)
        val b3 = client.parseBatteryResponse(resp)!!
        assertFalse(b3.isNewEquipment)
        assertEquals(-1, b3.percent)
    }

    @Test
    fun parseRemoteVersion_respectsBounds() {
        val client = CameraCommandClient()
        val resp = ByteArray(24)
        CameraProtocol.writeU16Le(resp, 0, CameraProtocol.MAGIC)
        CameraProtocol.writeU16Le(resp, 2, CameraProtocol.CMD_GET_REMOTE_VERSION)
        CameraProtocol.writeU32Le(resp, 8, 1)
        CameraProtocol.writeU32Le(resp, 16, 86612)
        assertEquals(86612, client.parseRemoteVersionResponse(resp))

        CameraProtocol.writeU32Le(resp, 16, 10_000_000)
        assertEquals(0, client.parseRemoteVersionResponse(resp))
    }

    @Test
    fun parseBoardInfo_validatesXorChecksum() {
        val client = CameraCommandClient()
        val json = """{"model":"JesHome-P5","ssid_head":"AIRlook-"}"""
        val jsonBytes = json.toByteArray(Charsets.UTF_8)
        val xor = CameraProtocol.xorChecksum(jsonBytes, 0, jsonBytes.size)

        val resp = ByteArray(24 + jsonBytes.size)
        CameraProtocol.writeU16Le(resp, 0, CameraProtocol.MAGIC)
        CameraProtocol.writeU16Le(resp, 2, CameraProtocol.CMD_GET_BOARD_INFO)
        CameraProtocol.writeU32Le(resp, 8, xor)
        CameraProtocol.writeU32Le(resp, 12, jsonBytes.size)
        System.arraycopy(jsonBytes, 0, resp, 24, jsonBytes.size)

        val info = client.parseBoardInfoResponse(resp)
        assertNotNull(info)
        assertEquals("JesHome-P5", info!!.model)
        assertEquals("AIRlook-", info.ssidHead)

        // Corrupt checksum
        CameraProtocol.writeU32Le(resp, 8, xor xor 0x01)
        assertNull(client.parseBoardInfoResponse(resp))
    }
}

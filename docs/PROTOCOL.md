# Wi-Fi Otoscope LAN & BLE Interoperability Protocol

This specification documents the LAN and BLE interoperability protocol for `AIR-ES` and compatible Wi-Fi visual ear-cleaner cameras (`AIR-look` family). AirLook Lite implements this protocol cleanly in pure Kotlin without any proprietary native `.so` binaries.

## 1. Network & BLE Discovery
- **Default Camera IP**: `192.168.0.10`.
- **BLE Advertisement Auto-Discovery**:
  - **Rule A**: Hex-encoded `ScanRecord.bytes` contains `"09ff"`, where `after09ff.substring(0, 4) == "6699"` and `fullHex.substring(9, 13) == "201a"`. Device Wi-Fi BSSID = `after09ff.substring(4, 16)` formatted with `:` every 2 hex characters; Wi-Fi SSID = `device.name`.
  - **Rule B (Fallback)**: `device.name` contains `"JesHome"`, BSSID extracted from `fullHex.split("ff")[1].substring(8, 20)` formatted with `:`.
  - **Wi-Fi Connection**: Open AP (`[ESS]`, empty passphrase), bound via `WifiNetworkSpecifier` on Android 10+.
  - **Socket Binding**: Camera AP has no internet access; Android requires a `NetworkRequest` with `TRANSPORT_WIFI` and `NET_CAPABILITY_INTERNET` **removed** so `ConnectivityManager` exposes the `Network` and binds process/sockets to it.

## 2. UDP Command Protocol (Port `50000` / `0xC350`)
- **Request Packet (24 bytes, Little-Endian)**:
  - `0..1` (`u16`): `0x9999`
  - `2..3` (`u16`): `cmdId`
  - `4..7` (`u32`): incrementing sequence number
  - `8..23`: command parameters (`arg0` at `8..11`, remaining bytes `0`)
- **Retry & Timeout**: `SO_RCVTIMEO = 200ms`, `SO_SNDTIMEO = 100ms`, up to 4 retries. Response is valid if `resp[0..1] == 0x9999` and `resp[2..3] == cmdId`.

| `cmdId` | Function | Request `arg0` | Response Layout |
| :--- | :--- | :--- | :--- |
| `0x1017` | Battery status | `0` | `i32[8]` = `raw0` (flags in `raw0 ushr 16`: bit0=charging, bit1=full, bit3=lowPower); `u32[16]` = `raw16`: if `(raw16 & 0x10000) != 0` then `percent = raw16 & 0xFFFF`, else `-1` (legacy). |
| `0x1002` | Firmware version | `0` | `u32[8]` = `w2`; `u32[16]` = `w8` (firmware version if `1 <= w8 <= 9999998`, else `0`). |
| `0x1060` | Board info JSON | `0` | `u32[8]` = `xorCheck` (`& 0xFF`); `i32[12]` = `len` (`1..1400`); `resp[24 .. 24+len)` = UTF-8 JSON (`{"model":"...","ssid_head":"..."}`). |
| `0x1015` | Get LED PWM | `0` | `i32[8]` = current LED PWM level. |
| `0x1016` | Set LED PWM | `level` | Echo header acknowledging LED PWM update. |

## 3. UDP Video Stream (Port `8032`)
- **Control Packets (24 bytes LE)**:
  - **Start / Keepalive**: `u16 0x9999`, `u16 0x0001`, 20 zero bytes. Sent 11x on stream start and resent every `>= 1001ms`.
  - **Stop**: `u16 0x9999`, `u16 0x0002`, 20 zero bytes. Sent 11x on stream stop.
- **Format 3 (`pkt[0] != 0x66`, `u16_le(pkt, 2) == 3`, 51-byte `0x33` header)**:
  - `8..11` (`i32`): `mAccelerometer`
  - `16..19` (`u32`): `encryptFlag` (`0x22` = plain; otherwise 1-byte XOR/NOT obfuscated)
  - `24` (`u8`): `videoFormat` (`1` = MJPEG, `4` = YUYV)
  - `25..28` (`u32`): `frameSeq`
  - `29..32` (`u32`): `totalFrameSize`
  - `33..34` (`u16`): `sliceIndex` (1-based)
  - `35..36` (`u16`): `totalSlices`
  - `37..38` (`u16`): `slicePayloadLen`
  - `43..44` (`u16`): `width`
  - `45..46` (`u16`): `height`
  - `47..50` (`u32`): `frameTimestamp`
  - `51..51+slicePayloadLen`: slice payload
  - Reassembled into double-buffered `slotA`/`slotB` using `chunkSize` (default `1390`, adapts on 4 consecutive packets of length `0x59F`, `0x5A1`, `0xB87`, `0x1000` -> `pktLen - 51`).
  - **1-Byte De-obfuscation (`encryptFlag != 0x22`)**:
    - `idx = encodeIndex(frameTimestamp, totalFrameSize)`:
      `parity = len.inv() and 1u; (((seed xor len) + len + parity) xor len) % len`
    - `frame[idx] = frame[idx].inv()` (bitwise NOT).
- **Format 1 (`pkt[0] == 0x66`, 24-byte header)**:
  - `pkt[1]` = role (`1` start, `3` middle, `2` end), `pkt[2]` = format, `pkt[3]` = `frameId`, `u32[4]` = `totalLen`, `u16[8]` = `width`, `u16[10]` = `height`, `u16[12]` = `seq` (1-based), `u16[14]` = `chunkLen`, `i32[16]` = `mAccelerometer`, `u32[20]` = `timestamp`, payload at `24..24+chunkLen`.
  - Note: Some devices (e.g., `AIR-ES` on firmware `899001`) leave `width`/`height` as `0` in the `UDP-F1` header; decode the JPEG payload to determine actual frame dimensions (`640×480`).
- **Format 2 (1472-byte `0x5C0` lock-in, 8-byte header)**:
  - `pkt[0]` = `frameId`, `pkt[1]` = `isEnd` (`0`/`1`), `pkt[2]` = `totalPkts`, `i32[3]` = `mAccelerometer`, payload at `8..pktLen`. Emits `1280x720` MJPEG.

## 4. TCP Video Stream (Port `7060`)
- Connects directly to `ip:7060`.
- **Framed Mode (`BoundaryS` .. `BoundaryE`)**:
  - 9-byte start marker `"BoundaryS"`, frame block, 9-byte end marker `"BoundaryE"`.
  - Frame block starts with 32-byte LE header: `buf[1]` = `passFlag` (`0` = ok), `buf[2]` = `format` (`0 -> 1`), `u32[4]` = `payloadLen`, `u32[12]` = `frameSeq`, `i32[20]` = `mAccelerometer`, `u32[24]` = `width`, `u32[28]` = `height`, followed by `payload` (`buf[32..32+payloadLen)`).
  - Invert 1 byte at `payload[payloadLen ushr 1]`, verify SOI `FF D8`, trim trailing padding after EOI `FF D9` within the last 16 bytes.
- **Raw MJPEG Mode**: Scans `FF D8` .. `FF D9` directly from the TCP byte stream.

## 5. Gyro / Accelerometer Orientation
- `regX = (accel ushr 20) and 0x3FF`, `regY = (accel ushr 10) and 0x3FF`, `regZ = accel and 0x3FF`.
- Fold `>= 512 -> 1024 - v`; `angle = atan(y / z)`; if `regZ > 512` `angle = PI - angle`; if `regY > 512` `angle = 2*PI - angle`.
- 20-sample rolling standard deviation on `(x, y, z)`: hold previous angle when all three `<= 3.0f`.
- Firmware angle offset: version containing `865/866/890..897/899` -> `+180°`; `880..889` -> `+90°`.

## 6. Dormant Firmware Upgrade Interfaces (SDK Only — Unverified on AIR-ES)
Public user apps for these cameras do not bundle firmware images, OTA endpoints, or user-facing upgrade UI. Two dormant factory/SDK interfaces exist at the protocol layer and were **not** exercised against `AIR-ES` hardware:
- **UDP `50000` (`cmdId = 0x1051`)**: Sends a 158-byte (`0x9E`) packet (`magic=0x9999`, `cmd=0x1051`, 134-byte payload = `u32 + u16 + 128B` firmware URL string) for BK / M07 chipsets.
- **TCP `8060` (`cmdId = 0x2000`)**: Connects to TCP `8060`, sends a 225-byte (`0xE1`) header (`magic=0x9999`, `cmd=0x2000`, `payloadLen=201` with `1B flag + 4B size + 4B crc32 + path`), streams the firmware binary in `32 KiB` (`0x8000`) chunks (`u16 idx + u16 total + u32 chunkLen`), and expects a 24-byte `0x9999 / 0x2000` ACK.
- **Safety warning**: AirLook Lite intentionally omits firmware flashing. Sending unverified firmware images or upgrade commands without an official vendor-matched binary risks permanently bricking the device.

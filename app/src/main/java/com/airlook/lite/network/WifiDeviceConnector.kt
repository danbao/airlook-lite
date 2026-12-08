package com.airlook.lite.network

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.net.ConnectivityManager
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class BleDiscoveryResult(
    val ssid: String,
    val bssid: String
)

sealed class BleConnectState {
    data object Idle : BleConnectState()
    data object Scanning : BleConnectState()
    data class ConnectingWifi(val ssid: String, val bssid: String) : BleConnectState()
    data class Connected(val ssid: String) : BleConnectState()
    data class Failed(val reason: String) : BleConnectState()
}

/**
 * Handles Android Wi-Fi network binding (including non-internet APs on Android 10-15)
 * and BLE advertisement auto-discovery for ear-camera hotspots.
 */
class WifiDeviceConnector(context: Context) {
    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifiManager =
        appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    private val _activeWifiNetwork = MutableStateFlow<Network?>(null)
    val activeWifiNetwork: StateFlow<Network?> = _activeWifiNetwork.asStateFlow()

    private val _bleState = MutableStateFlow<BleConnectState>(BleConnectState.Idle)
    val bleState: StateFlow<BleConnectState> = _bleState.asStateFlow()

    private var passiveWifiCallback: ConnectivityManager.NetworkCallback? = null
    private var specifierWifiCallback: ConnectivityManager.NetworkCallback? = null
    private var activeScanCallback: ScanCallback? = null
    private var wifiConnectTriggered = false

    fun startMonitoringWifi() {
        if (passiveWifiCallback != null) return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (specifierWifiCallback == null) {
                    _activeWifiNetwork.value = network
                    connectivityManager.bindProcessToNetwork(network)
                }
            }

            override fun onLost(network: Network) {
                if (_activeWifiNetwork.value == network) {
                    _activeWifiNetwork.value = null
                    connectivityManager.bindProcessToNetwork(null)
                }
            }
        }
        passiveWifiCallback = cb
        try {
            connectivityManager.registerNetworkCallback(request, cb)
        } catch (_: Exception) {
            passiveWifiCallback = null
        }
    }

    fun stopMonitoringWifi() {
        passiveWifiCallback?.let {
            try {
                connectivityManager.unregisterNetworkCallback(it)
            } catch (_: Exception) {
            }
        }
        passiveWifiCallback = null
        if (specifierWifiCallback == null) {
            connectivityManager.bindProcessToNetwork(null)
            _activeWifiNetwork.value = null
        }
    }

    @Suppress("DEPRECATION")
    fun currentWifiSsid(): String? {
        return try {
            val info = wifiManager.connectionInfo
            val raw = info?.ssid ?: return null
            val cleaned = raw.removePrefix("\"").removeSuffix("\"")
            if (cleaned.equals("<unknown ssid>", ignoreCase = true) || cleaned.isBlank()) null else cleaned
        } catch (_: Exception) {
            null
        }
    }

    fun isWifiEnabled(): Boolean = wifiManager.isWifiEnabled

    fun isBluetoothEnabled(): Boolean {
        val btMgr = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return btMgr?.adapter?.isEnabled == true
    }

    @SuppressLint("MissingPermission")
    fun startBleDiscovery() {
        stopBleDiscovery()
        val btMgr = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btMgr?.adapter
        val scanner = adapter?.bluetoothLeScanner
        if (adapter == null || !adapter.isEnabled || scanner == null) {
            _bleState.value = BleConnectState.Failed("请先开启蓝牙")
            return
        }
        if (!wifiManager.isWifiEnabled) {
            _bleState.value = BleConnectState.Failed("请先开启 Wi-Fi")
            return
        }

        wifiConnectTriggered = false
        _bleState.value = BleConnectState.Scanning

        val scanCb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (wifiConnectTriggered) return
                val deviceName = result.device?.name ?: result.scanRecord?.deviceName ?: return
                val rawBytes = result.scanRecord?.bytes ?: return
                val parsed = parseBleAdvertisement(deviceName, rawBytes) ?: return
                wifiConnectTriggered = true
                stopScanOnly()
                connectToDeviceWifi(parsed.ssid, parsed.bssid)
            }

            override fun onScanFailed(errorCode: Int) {
                if (!wifiConnectTriggered) {
                    _bleState.value = BleConnectState.Failed("蓝牙扫描失败 (code=$errorCode)")
                }
            }
        }
        activeScanCallback = scanCb
        try {
            scanner.startScan(scanCb)
        } catch (e: Exception) {
            _bleState.value = BleConnectState.Failed("蓝牙扫描权限不足或异常: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScanOnly() {
        activeScanCallback?.let { cb ->
            try {
                val btMgr = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                btMgr?.adapter?.bluetoothLeScanner?.stopScan(cb)
            } catch (_: Exception) {
            }
        }
        activeScanCallback = null
    }

    fun stopBleDiscovery() {
        stopScanOnly()
        if (_bleState.value is BleConnectState.Scanning) {
            _bleState.value = BleConnectState.Idle
        }
    }

    fun disconnectSpecifierWifi() {
        specifierWifiCallback?.let {
            try {
                connectivityManager.unregisterNetworkCallback(it)
            } catch (_: Exception) {
            }
        }
        specifierWifiCallback = null
        connectivityManager.bindProcessToNetwork(null)
        _activeWifiNetwork.value = null
        _bleState.value = BleConnectState.Idle
    }

    private fun connectToDeviceWifi(ssid: String, bssid: String) {
        _bleState.value = BleConnectState.ConnectingWifi(ssid, bssid)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            disconnectSpecifierWifiKeepState()
            val specifierBuilder = WifiNetworkSpecifier.Builder().setSsid(ssid)
            try {
                specifierBuilder.setBssid(MacAddress.fromString(bssid))
            } catch (_: Exception) {
            }
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifierBuilder.build())
                .build()

            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    // Do NOT unregister this callback; unregistering immediately tears down the Wi-Fi link!
                    _activeWifiNetwork.value = network
                    connectivityManager.bindProcessToNetwork(network)
                    _bleState.value = BleConnectState.Connected(ssid)
                }

                override fun onUnavailable() {
                    _bleState.value = BleConnectState.Failed("用户取消或 Wi-Fi 连接超时 ($ssid)")
                }

                override fun onLost(network: Network) {
                    if (_activeWifiNetwork.value == network) {
                        _activeWifiNetwork.value = null
                        connectivityManager.bindProcessToNetwork(null)
                    }
                    _bleState.value = BleConnectState.Idle
                }
            }
            specifierWifiCallback = cb
            try {
                connectivityManager.requestNetwork(request, cb)
            } catch (e: Exception) {
                _bleState.value = BleConnectState.Failed("请求连接 Wi-Fi 失败: ${e.message}")
            }
        } else {
            @Suppress("DEPRECATION")
            val ok = connectLegacyWifi(ssid)
            if (ok) {
                _bleState.value = BleConnectState.Connected(ssid)
            } else {
                _bleState.value = BleConnectState.Failed("无法连接开放热点 $ssid，请到系统设置手动连接")
            }
        }
    }

    private fun disconnectSpecifierWifiKeepState() {
        specifierWifiCallback?.let {
            try {
                connectivityManager.unregisterNetworkCallback(it)
            } catch (_: Exception) {
            }
        }
        specifierWifiCallback = null
    }

    @Suppress("DEPRECATION")
    private fun connectLegacyWifi(ssid: String): Boolean {
        return try {
            val conf = WifiConfiguration().apply {
                SSID = "\"$ssid\""
                allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
            }
            val netId = wifiManager.addNetwork(conf)
            if (netId == -1) false else wifiManager.enableNetwork(netId, true)
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        fun parseBleAdvertisement(deviceName: String, scanRecord: ByteArray): BleDiscoveryResult? {
            val hex = bytesToHexLower(scanRecord)
            val split09ff = hex.split("09ff")
            if (split09ff.size > 1 && split09ff[1].length >= 16 && hex.length >= 13) {
                val after09ff = split09ff[1]
                val company = hex.substring(9, 13)
                if (after09ff.substring(0, 4) == "6699" && company == "201a") {
                    val bssid = formatMac(after09ff.substring(4, 16))
                    return BleDiscoveryResult(ssid = deviceName, bssid = bssid)
                }
            }
            if (deviceName.contains("JesHome")) {
                val splitFf = hex.split("ff")
                if (splitFf.size > 1 && splitFf[1].length >= 20) {
                    val bssid = formatMac(splitFf[1].substring(8, 20))
                    return BleDiscoveryResult(ssid = deviceName, bssid = bssid)
                }
            }
            return null
        }

        private fun bytesToHexLower(bytes: ByteArray): String {
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                if (v < 16) sb.append('0')
                sb.append(v.toString(16))
            }
            return sb.toString()
        }

        private fun formatMac(raw12Hex: String): String {
            return buildString(17) {
                for (i in raw12Hex.indices) {
                    append(raw12Hex[i])
                    if (i % 2 == 1 && i < raw12Hex.lastIndex) append(':')
                }
            }
        }
    }
}

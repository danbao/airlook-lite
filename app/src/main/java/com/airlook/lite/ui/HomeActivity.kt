package com.airlook.lite.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.EditText
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.airlook.lite.R
import com.airlook.lite.databinding.ActivityHomeBinding
import com.airlook.lite.network.BleConnectState
import com.airlook.lite.network.WifiDeviceConnector
import com.airlook.lite.protocol.BatteryStatus
import com.airlook.lite.protocol.BoardInfo
import com.airlook.lite.protocol.CameraCommandClient
import com.airlook.lite.protocol.CameraProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.DatagramSocket

class HomeActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHomeBinding
    private lateinit var connector: WifiDeviceConnector

    private var telemetryJob: Job? = null
    private var boardInfo: BoardInfo? = null
    private var firmwareVersion: Int = 0
    private var isDeviceConnected = false

    private val prefs by lazy { getSharedPreferences("airlook_lite_prefs", MODE_PRIVATE) }

    private val blePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val allGranted = grants.values.all { it }
        if (allGranted) {
            connector.startBleDiscovery()
        } else {
            Toast.makeText(this, "需要蓝牙/定位权限以自动发现设备", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        binding = ActivityHomeBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val baseLeft = binding.homeRoot.paddingLeft
        val baseTop = binding.homeRoot.paddingTop
        val baseRight = binding.homeRoot.paddingRight
        val baseBottom = binding.homeRoot.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.homeRoot) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(
                left = baseLeft + sys.left,
                top = baseTop + sys.top,
                right = baseRight + sys.right,
                bottom = baseBottom + sys.bottom
            )
            insets
        }

        connector = WifiDeviceConnector(this)
        setupUi()
        observeBleState()
    }

    override fun onStart() {
        super.onStart()
        connector.startMonitoringWifi()
        startTelemetryLoop()
    }

    override fun onStop() {
        super.onStop()
        telemetryJob?.cancel()
        telemetryJob = null
        connector.stopBleDiscovery()
    }

    override fun onDestroy() {
        super.onDestroy()
        connector.stopMonitoringWifi()
    }

    private fun setupUi() {
        updateTargetFooter()

        binding.btnStartPreview.setOnClickListener {
            launchCameraActivity()
        }

        binding.tvForcePreview.setOnClickListener {
            launchCameraActivity()
        }

        binding.btnBleConnect.setOnClickListener {
            if (!connector.isBluetoothEnabled()) {
                Toast.makeText(this, "请先打开系统蓝牙", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!connector.isWifiEnabled()) {
                Toast.makeText(this, "请先打开系统 Wi-Fi", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val missing = requiredBlePermissions().filter {
                ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isEmpty()) {
                connector.startBleDiscovery()
            } else {
                blePermissionLauncher.launch(missing.toTypedArray())
            }
        }

        binding.btnWifiSettings.setOnClickListener {
            startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
        }

        binding.btnGallery.setOnClickListener {
            startActivity(Intent(this, GalleryActivity::class.java))
        }

        binding.btnSettings.setOnClickListener {
            showIpSettingsDialog()
        }
    }

    private fun requiredBlePermissions(): List<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        } else {
            listOf(
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        }
    }

    private fun observeBleState() {
        lifecycleScope.launch {
            connector.bleState.collect { state ->
                when (state) {
                    BleConnectState.Idle -> {
                        binding.btnBleConnect.text = getString(R.string.btn_ble_connect)
                    }
                    BleConnectState.Scanning -> {
                        binding.btnBleConnect.text = "扫描中..."
                        binding.tvSubStatus.text = "正在扫描耳勺 BLE 广播，请确保设备已开机..."
                    }
                    is BleConnectState.ConnectingWifi -> {
                        binding.btnBleConnect.text = "正在配网..."
                        binding.tvSubStatus.text = "已发现 ${state.ssid}，正在请求加入热点..."
                    }
                    is BleConnectState.Connected -> {
                        binding.btnBleConnect.text = "已配网"
                        binding.tvSubStatus.text = "已接入 ${state.ssid}，正在握手读取设备状态..."
                    }
                    is BleConnectState.Failed -> {
                        binding.btnBleConnect.text = getString(R.string.btn_ble_connect)
                        Toast.makeText(this@HomeActivity, state.reason, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun startTelemetryLoop() {
        telemetryJob?.cancel()
        telemetryJob = lifecycleScope.launch {
            var failCount = 0
            while (isActive) {
                val ip = currentTargetIp()
                val result = withContext(Dispatchers.IO) {
                    val client = CameraCommandClient(ip = ip) {
                        DatagramSocket().also { sock -> connector.activeWifiNetwork.value?.bindSocket(sock) }
                    }
                    val battery = client.getBattery()
                    if (battery != null) {
                        if (boardInfo == null) {
                            boardInfo = client.getBoardInfo()
                        }
                        if (firmwareVersion == 0) {
                            firmwareVersion = client.getRemoteVersion() ?: 0
                        }
                    }
                    battery
                }

                if (result != null) {
                    failCount = 0
                    isDeviceConnected = true
                    renderConnected(result)
                } else {
                    failCount++
                    if (failCount >= 3 || !isDeviceConnected) {
                        isDeviceConnected = false
                        boardInfo = null
                        firmwareVersion = 0
                        renderDisconnected()
                    }
                }
                delay(2000)
            }
        }
    }

    private fun renderConnected(battery: BatteryStatus) {
        binding.viewStatusDot.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, R.color.green_ok))
        binding.tvConnectionStatus.text = getString(R.string.status_connected)
        binding.tvConnectionStatus.setTextColor(ContextCompat.getColor(this, R.color.green_ok))
        binding.tvSubStatus.text = "通信正常 · 无广告直连模式"

        val ssid = connector.currentWifiSsid()
        val model = boardInfo?.model ?: boardInfo?.ssidHead ?: "AIR-look"
        binding.tvDeviceModel.text = if (ssid != null) "$model ($ssid)" else model

        binding.tvBatteryInfo.text = when {
            battery.isFull -> "已充满"
            battery.isCharging -> "充电中"
            battery.percent >= 0 -> {
                val mins = CameraProtocol.estimateBatteryMinutes(battery.percent, boardInfo?.model)
                "${battery.percent}% · 约 ${mins} 分钟"
            }
            else -> "在线"
        }

        val verText = if (firmwareVersion > 0) " · 固件 $firmwareVersion" else ""
        binding.tvFirmwareInfo.text = "目标: ${currentTargetIp()}$verText"

        binding.btnStartPreview.isEnabled = true
        binding.btnStartPreview.alpha = 1.0f
    }

    private fun renderDisconnected() {
        binding.viewStatusDot.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, R.color.amber_warn))
        binding.tvConnectionStatus.text = getString(R.string.status_disconnected)
        binding.tvConnectionStatus.setTextColor(ContextCompat.getColor(this, R.color.amber_warn))
        if (connector.bleState.value is BleConnectState.Idle) {
            binding.tvSubStatus.text = "请开启耳勺电源，通过蓝牙快连或在系统 Wi-Fi 中连接耳勺热点"
        }
        binding.tvDeviceModel.text = connector.currentWifiSsid() ?: "— —"
        binding.tvBatteryInfo.text = "— —"
        updateTargetFooter()

        binding.btnStartPreview.isEnabled = true
        binding.btnStartPreview.alpha = 0.72f
    }

    private fun updateTargetFooter() {
        binding.tvFirmwareInfo.text =
            "目标地址: ${currentTargetIp()} · 协议: UDP 50000 / 8032 / TCP 7060"
    }

    private fun currentTargetIp(): String {
        return prefs.getString("camera_ip", CameraProtocol.DEFAULT_IP) ?: CameraProtocol.DEFAULT_IP
    }

    private fun showIpSettingsDialog() {
        val input = EditText(this).apply {
            setText(currentTargetIp())
            hint = CameraProtocol.DEFAULT_IP
            setPadding(48, 32, 48, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("设备 IP 与协议诊断")
            .setMessage("默认耳勺网关为 192.168.0.10，若使用其它兼容硬件可在此修改：")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val ip = input.text.toString().trim().ifEmpty { CameraProtocol.DEFAULT_IP }
                prefs.edit().putString("camera_ip", ip).apply()
                boardInfo = null
                firmwareVersion = 0
                updateTargetFooter()
            }
            .setNeutralButton("恢复默认") { _, _ ->
                prefs.edit().putString("camera_ip", CameraProtocol.DEFAULT_IP).apply()
                boardInfo = null
                firmwareVersion = 0
                updateTargetFooter()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun launchCameraActivity() {
        val intent = Intent(this, CameraActivity::class.java).apply {
            putExtra(CameraActivity.EXTRA_IP, currentTargetIp())
            putExtra(CameraActivity.EXTRA_FIRMWARE_VER, firmwareVersion)
        }
        startActivity(intent)
    }
}

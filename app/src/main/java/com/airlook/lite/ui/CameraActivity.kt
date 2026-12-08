package com.airlook.lite.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.airlook.lite.R
import com.airlook.lite.databinding.ActivityCameraBinding
import com.airlook.lite.media.MediaSaver
import com.airlook.lite.media.Mp4FrameRecorder
import com.airlook.lite.network.WifiDeviceConnector
import com.airlook.lite.protocol.CameraCommandClient
import com.airlook.lite.protocol.CameraProtocol
import com.airlook.lite.protocol.CameraStreamManager
import com.airlook.lite.protocol.GyroStabilizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.DatagramSocket
import java.util.Locale

class CameraActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCameraBinding
    private lateinit var connector: WifiDeviceConnector
    private lateinit var streamManager: CameraStreamManager
    private lateinit var recorder: Mp4FrameRecorder

    private val gyro = GyroStabilizer()
    private var gyroEnabled = true
    private var hudVisible = true
    private var hudLocked = false
    private var manualDeg = 0f
    private var ledLevel = -1

    private var targetIp = CameraProtocol.DEFAULT_IP
    private var firmwareVersion = 0
    private var latestBatteryPct = -1
    @Volatile
    private var decodedWidth = 0
    @Volatile
    private var decodedHeight = 0

    private var renderJob: Job? = null
    private var statsJob: Job? = null
    private var recTimerJob: Job? = null
    private var batteryJob: Job? = null
    private var hideHudJob: Job? = null

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(this, "需要存储权限以保存照片或视频", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityCameraBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyWindowInsets()

        targetIp = intent.getStringExtra(EXTRA_IP) ?: CameraProtocol.DEFAULT_IP
        firmwareVersion = intent.getIntExtra(EXTRA_FIRMWARE_VER, 0)

        connector = WifiDeviceConnector(this)
        recorder = Mp4FrameRecorder(this)
        streamManager = CameraStreamManager(ip = targetIp) {
            connector.activeWifiNetwork.value
        }

        setupControls()
    }

    private fun applyWindowInsets() {
        val topBaseTop = binding.topHudBar.paddingTop
        val botBaseBottom = binding.bottomHudDock.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.cameraRoot) { _, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.topHudBar.updatePadding(top = topBaseTop + sys.top)
            binding.bottomHudDock.updatePadding(bottom = botBaseBottom + sys.bottom)
            insets
        }
    }

    override fun onStart() {
        super.onStart()
        connector.startMonitoringWifi()
        startStreaming()
    }

    override fun onStop() {
        super.onStop()
        stopRecordingIfActive()
        stopStreaming()
    }

    override fun onDestroy() {
        super.onDestroy()
        connector.stopMonitoringWifi()
    }

    private fun setupControls() {
        binding.otoscopeSurface.onSingleTapListener = {
            if (!hudLocked) {
                setHudVisible(!hudVisible)
            }
        }

        binding.btnBack.setOnClickListener {
            finish()
        }

        binding.btnLockHud.setOnClickListener {
            hudLocked = !hudLocked
            if (hudLocked) {
                binding.btnLockHud.setImageResource(R.drawable.ic_lock)
                setHudVisible(false)
            } else {
                binding.btnLockHud.setImageResource(R.drawable.ic_unlock)
                setHudVisible(true)
            }
        }

        binding.btnMirror.setOnClickListener {
            val next = !binding.otoscopeSurface.mirrorHorizontal
            binding.otoscopeSurface.mirrorHorizontal = next
            binding.btnMirror.text = if (next) "左耳(镜像)" else "右耳"
            scheduleHudAutoHide()
        }

        binding.btnGyro.setOnClickListener {
            gyroEnabled = !gyroEnabled
            if (!gyroEnabled) gyro.reset()
            binding.btnGyro.text = if (gyroEnabled) "陀螺仪 开" else "陀螺仪 关"
            binding.btnGyro.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (gyroEnabled) R.color.cyan_primary else R.color.text_secondary
                )
            )
            scheduleHudAutoHide()
        }

        binding.btnRotate90.setOnClickListener {
            manualDeg = (manualDeg + 90f) % 360f
            binding.otoscopeSurface.manualRotationDeg = manualDeg
            binding.btnRotate90.text = "旋转 ${manualDeg.toInt()}°"
            scheduleHudAutoHide()
        }

        binding.btnShape.setOnClickListener {
            val next = !binding.otoscopeSurface.circularMaskEnabled
            binding.otoscopeSurface.circularMaskEnabled = next
            binding.btnShape.text = if (next) "圆形镜" else "原始画面"
            binding.btnShape.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (next) R.color.cyan_primary else R.color.text_primary
                )
            )
            scheduleHudAutoHide()
        }

        binding.btnLed.setOnClickListener {
            cycleLedPwm()
            scheduleHudAutoHide()
        }

        binding.btnPhoto.setOnClickListener {
            if (ensureLegacyStoragePermission()) {
                capturePhoto()
            }
            scheduleHudAutoHide()
        }

        binding.btnRecord.setOnClickListener {
            if (ensureLegacyStoragePermission()) {
                toggleRecording()
            }
            scheduleHudAutoHide()
        }
    }

    private fun startStreaming() {
        streamManager.start(lifecycleScope)

        renderJob?.cancel()
        renderJob = lifecycleScope.launch {
            for (frame in streamManager.frameChannel) {
                if (binding.layoutWaiting.visibility == View.VISIBLE) {
                    binding.layoutWaiting.visibility = View.GONE
                    scheduleHudAutoHide()
                }
                val bmp = withContext(Dispatchers.Default) {
                    BitmapFactory.decodeByteArray(frame.jpegBytes, 0, frame.jpegBytes.size)
                }
                if (bmp != null) {
                    decodedWidth = bmp.width
                    decodedHeight = bmp.height
                    val deg = if (gyroEnabled) {
                        gyro.update(frame.accelerometer, firmwareVersion)
                    } else {
                        0f
                    }
                    binding.otoscopeSurface.updateFrame(bmp, deg)
                    if (recorder.isRecording) {
                        val rendered = binding.otoscopeSurface.renderCurrentFrameBitmap(
                            recorder.videoWidth,
                            recorder.videoHeight
                        )
                        if (rendered != null) {
                            withContext(Dispatchers.Default) {
                                recorder.pushFrame(rendered)
                            }
                            rendered.recycle()
                        }
                    }
                }
            }
        }

        statsJob?.cancel()
        statsJob = lifecycleScope.launch {
            streamManager.stats.collect { s ->
                val transportLabel = s.transport?.label ?: "--"
                val w = if (s.width > 0) s.width else decodedWidth
                val h = if (s.height > 0) s.height else decodedHeight
                val dim = if (w > 0 && h > 0) "${w}×${h}" else "--"
                val bat = if (latestBatteryPct >= 0) " · ${latestBatteryPct}%" else ""
                binding.tvStreamPill.text =
                    if (s.receiving) "$transportLabel · $dim · ${s.fps} fps$bat" else "等待画面$bat"
            }
        }

        batteryJob?.cancel()
        batteryJob = lifecycleScope.launch {
            while (isActive) {
                val client = CameraCommandClient(ip = targetIp) {
                    DatagramSocket().also { sock -> connector.activeWifiNetwork.value?.bindSocket(sock) }
                }
                val bat = withContext(Dispatchers.IO) { client.getBattery() }
                if (bat != null && bat.percent >= 0) {
                    latestBatteryPct = bat.percent
                }
                if (firmwareVersion == 0) {
                    val ver = withContext(Dispatchers.IO) { client.getRemoteVersion() }
                    if (ver != null && ver > 0) firmwareVersion = ver
                }
                delay(4000)
            }
        }
    }

    private fun stopStreaming() {
        renderJob?.cancel()
        statsJob?.cancel()
        batteryJob?.cancel()
        hideHudJob?.cancel()
        streamManager.stop()
    }

    private fun capturePhoto() {
        val snap = binding.otoscopeSurface.renderCurrentFrameBitmap()
        if (snap == null) {
            Toast.makeText(this, "当前暂无可保存画面", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val uri = withContext(Dispatchers.IO) {
                MediaSaver.savePhoto(this@CameraActivity, snap)
            }
            snap.recycle()
            if (uri != null) {
                Toast.makeText(this@CameraActivity, "照片已保存至相册", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@CameraActivity, "保存照片失败", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun toggleRecording() {
        if (recorder.isRecording) {
            stopRecordingIfActive()
            return
        }
        val (targetW, targetH) = if (binding.otoscopeSurface.circularMaskEnabled) {
            720 to 720
        } else {
            val sz = binding.otoscopeSurface.currentFrameSize()
            if (sz != null) {
                val swapped = manualDeg.toInt() % 180 == 90
                if (swapped) sz.second to sz.first else sz.first to sz.second
            } else {
                720 to 720
            }
        }
        if (recorder.start(targetW, targetH)) {
            binding.btnRecord.text = "停止"
            binding.btnRecord.setTextColor(ContextCompat.getColor(this, R.color.red_rec))
            binding.tvRecBadge.visibility = View.VISIBLE
            val startMs = System.currentTimeMillis()
            recTimerJob?.cancel()
            recTimerJob = lifecycleScope.launch {
                while (isActive) {
                    val sec = ((System.currentTimeMillis() - startMs) / 1000L).toInt()
                    binding.tvRecBadge.text =
                        String.format(Locale.US, "REC %02d:%02d", sec / 60, sec % 60)
                    delay(500)
                }
            }
        } else {
            Toast.makeText(this, "无法初始化录像编码器", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopRecordingIfActive() {
        if (!recorder.isRecording) return
        recTimerJob?.cancel()
        recTimerJob = null
        binding.btnRecord.text = "录像"
        binding.btnRecord.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        binding.tvRecBadge.visibility = View.GONE
        lifecycleScope.launch {
            val uri = withContext(Dispatchers.IO) { recorder.stop() }
            if (uri != null) {
                Toast.makeText(this@CameraActivity, "录像已保存至相册", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun cycleLedPwm() {
        lifecycleScope.launch {
            val nextLevel = when {
                ledLevel < 0 -> 50
                ledLevel < 50 -> 50
                ledLevel < 100 -> 100
                else -> 0
            }
            val ok = withContext(Dispatchers.IO) {
                val client = CameraCommandClient(ip = targetIp) {
                    DatagramSocket().also { sock -> connector.activeWifiNetwork.value?.bindSocket(sock) }
                }
                client.setLedPwm(nextLevel)
            }
            if (ok) {
                ledLevel = nextLevel
                binding.btnLed.text = "补光 ${nextLevel}%"
            } else {
                Toast.makeText(this@CameraActivity, "当前硬件未响应补光控制", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun setHudVisible(visible: Boolean) {
        hudVisible = visible
        binding.bottomHudDock.visibility = if (visible) View.VISIBLE else View.GONE
        val topVis = if (visible) View.VISIBLE else View.INVISIBLE
        binding.btnBack.visibility = topVis
        binding.tvStreamPill.visibility = topVis
        if (visible && !hudLocked) {
            scheduleHudAutoHide()
        }
    }

    private fun scheduleHudAutoHide() {
        hideHudJob?.cancel()
        if (hudLocked || binding.layoutWaiting.visibility == View.VISIBLE) return
        hideHudJob = lifecycleScope.launch {
            delay(5000)
            if (!hudLocked && binding.layoutWaiting.visibility != View.VISIBLE) {
                setHudVisible(false)
            }
        }
    }

    private fun ensureLegacyStoragePermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return true
        val perm = Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED) {
            return true
        }
        storagePermissionLauncher.launch(perm)
        return false
    }

    companion object {
        const val EXTRA_IP = "extra_ip"
        const val EXTRA_FIRMWARE_VER = "extra_firmware_ver"
    }
}

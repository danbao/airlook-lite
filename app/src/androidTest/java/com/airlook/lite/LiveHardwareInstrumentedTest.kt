package com.airlook.lite

import android.content.Intent
import android.graphics.BitmapFactory
import android.util.Log
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.airlook.lite.media.MediaSaver
import com.airlook.lite.ui.CameraActivity
import com.airlook.lite.ui.GalleryActivity
import com.airlook.lite.ui.HomeActivity
import com.google.android.material.button.MaterialButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LiveHardwareInstrumentedTest {

    companion object {
        private const val TAG = "AirLookLiveTest"
    }

    private fun waitUntil(timeoutMs: Long, check: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (check()) return true
            Thread.sleep(150)
        }
        return check()
    }

    @Test
    fun testHomeConnectsToHardware() {
        ActivityScenario.launch(HomeActivity::class.java).use { scenario ->
            var statusText = ""
            var modelText = ""
            var batteryText = ""
            var firmwareText = ""

            val connected = waitUntil(8000) {
                scenario.onActivity { activity ->
                    statusText = activity.findViewById<TextView>(R.id.tvConnectionStatus).text.toString()
                    modelText = activity.findViewById<TextView>(R.id.tvDeviceModel).text.toString()
                    batteryText = activity.findViewById<TextView>(R.id.tvBatteryInfo).text.toString()
                    firmwareText = activity.findViewById<TextView>(R.id.tvFirmwareInfo).text.toString()
                }
                statusText == "已连接采耳设备"
            }

            Log.i(
                TAG,
                "HOME status=$statusText model=$modelText battery=$batteryText firmware=$firmwareText"
            )
            assertTrue("Expected HomeActivity to connect, got status=$statusText", connected)
            assertNotEquals("— —", modelText)
            assertNotEquals("— —", batteryText)
        }
    }

    @Test
    fun testCameraStreamControlsPhotoRecordAndGallery() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val intent = Intent(context, CameraActivity::class.java).apply {
            putExtra(CameraActivity.EXTRA_FIRMWARE_VER, 899001)
        }

        ActivityScenario.launch<CameraActivity>(intent).use { scenario ->
            var streamPill = ""
            var waitingVis = View.VISIBLE

            val streaming = waitUntil(8000) {
                scenario.onActivity { activity ->
                    waitingVis = activity.findViewById<View>(R.id.layoutWaiting).visibility
                    streamPill = activity.findViewById<TextView>(R.id.tvStreamPill).text.toString()
                }
                waitingVis == View.GONE && streamPill.contains("fps") && !streamPill.contains(" -- ")
            }

            Log.i(TAG, "STREAM pill=$streamPill waitingVis=$waitingVis")
            assertTrue("Expected live video stream, pill=$streamPill", streaming)

            // Test Mirror
            scenario.onActivity { activity ->
                val btnMirror = activity.findViewById<MaterialButton>(R.id.btnMirror)
                btnMirror.performClick()
                assertEquals("左耳(镜像)", btnMirror.text.toString())
                btnMirror.performClick()
                assertEquals("右耳", btnMirror.text.toString())
            }

            // Test Shape (uncropped default -> circular -> uncropped)
            scenario.onActivity { activity ->
                val btnShape = activity.findViewById<MaterialButton>(R.id.btnShape)
                assertEquals("原始画面", btnShape.text.toString())
                btnShape.performClick()
                assertEquals("圆形镜", btnShape.text.toString())
                btnShape.performClick()
                assertEquals("原始画面", btnShape.text.toString())
            }

            // Test Rotate90 and return to 0° for uncropped capture verification
            scenario.onActivity { activity ->
                val btnRotate = activity.findViewById<MaterialButton>(R.id.btnRotate90)
                btnRotate.performClick()
                assertEquals("旋转 90°", btnRotate.text.toString())
                btnRotate.performClick()
                btnRotate.performClick()
                btnRotate.performClick()
                assertEquals("旋转 0°", btnRotate.text.toString())
            }

            // Test Gyro toggle
            scenario.onActivity { activity ->
                val btnGyro = activity.findViewById<MaterialButton>(R.id.btnGyro)
                btnGyro.performClick()
                assertEquals("陀螺仪 关", btnGyro.text.toString())
                btnGyro.performClick()
                assertEquals("陀螺仪 开", btnGyro.text.toString())
            }

            // Test Lock HUD keeps btnLockHud anchored on right
            scenario.onActivity { activity ->
                val btnLock = activity.findViewById<ImageButton>(R.id.btnLockHud)
                val btnBack = activity.findViewById<ImageButton>(R.id.btnBack)
                btnLock.performClick()
                assertEquals(View.INVISIBLE, btnBack.visibility)
                assertTrue("btnLockHud jumped left: left=${btnLock.left}", btnLock.left > 500)
                btnLock.performClick()
                assertEquals(View.VISIBLE, btnBack.visibility)
            }

            // Test LED PWM (log whether hardware supports 0x1016)
            scenario.onActivity { activity ->
                activity.findViewById<MaterialButton>(R.id.btnLed).performClick()
            }
            Thread.sleep(1500)
            scenario.onActivity { activity ->
                val ledText = activity.findViewById<MaterialButton>(R.id.btnLed).text.toString()
                Log.i(TAG, "LED button after click: $ledText")
            }

            // Test Photo capture
            val initialPhotos = MediaSaver.loadLocalMedia(context).count { !it.isVideo }
            scenario.onActivity { activity ->
                activity.findViewById<MaterialButton>(R.id.btnPhoto).performClick()
            }
            val photoSaved = waitUntil(4000) {
                MediaSaver.loadLocalMedia(context).count { !it.isVideo } == initialPhotos + 1
            }
            val latestPhoto = MediaSaver.loadLocalMedia(context).firstOrNull { !it.isVideo }
            var photoDims = "unknown"
            if (latestPhoto != null) {
                context.contentResolver.openInputStream(latestPhoto.uri)?.use { input ->
                    val decoded = BitmapFactory.decodeStream(input)
                    if (decoded != null) {
                        photoDims = "${decoded.width}x${decoded.height}"
                        decoded.recycle()
                    }
                }
            }
            Log.i(TAG, "PHOTO saved=$photoSaved initial=$initialPhotos dims=$photoDims")
            assertTrue("Expected photo count to increase by 1", photoSaved)

            // Test MP4 Video Recording
            val initialVideos = MediaSaver.loadLocalMedia(context).count { it.isVideo }
            scenario.onActivity { activity ->
                activity.findViewById<MaterialButton>(R.id.btnRecord).performClick()
                assertEquals(View.VISIBLE, activity.findViewById<TextView>(R.id.tvRecBadge).visibility)
            }
            Thread.sleep(3000)
            var recBadgeText = ""
            scenario.onActivity { activity ->
                recBadgeText = activity.findViewById<TextView>(R.id.tvRecBadge).text.toString()
                activity.findViewById<MaterialButton>(R.id.btnRecord).performClick()
                assertEquals(View.GONE, activity.findViewById<TextView>(R.id.tvRecBadge).visibility)
            }
            val videoSaved = waitUntil(5000) {
                MediaSaver.loadLocalMedia(context).count { it.isVideo } == initialVideos + 1
            }
            Log.i(TAG, "VIDEO saved=$videoSaved recBadge=$recBadgeText initial=$initialVideos")
            assertTrue("Expected video count to increase by 1", videoSaved)
        }

        // Test GalleryActivity displays captured photo & video
        ActivityScenario.launch(GalleryActivity::class.java).use { galleryScenario ->
            var count = 0
            var emptyVis = View.VISIBLE
            val loaded = waitUntil(4000) {
                galleryScenario.onActivity { activity ->
                    val rv = activity.findViewById<RecyclerView>(R.id.recyclerMedia)
                    count = rv.adapter?.itemCount ?: 0
                    emptyVis = activity.findViewById<View>(R.id.tvEmpty).visibility
                }
                count >= 2 && emptyVis == View.GONE
            }
            Log.i(TAG, "GALLERY count=$count emptyVis=$emptyVis")
            assertTrue("Expected GalleryActivity to show >=2 items, got $count", loaded)
        }
    }
}

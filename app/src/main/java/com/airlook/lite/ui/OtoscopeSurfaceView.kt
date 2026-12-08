package com.airlook.lite.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.SurfaceView
import kotlin.math.min

/**
 * Clean SurfaceView renderer for live otoscope MJPEG frames.
 * Supports circular viewport mask, gyro + manual rotation, horizontal mirroring,
 * pinch-to-zoom (1x..3x), pan, and snapshot rendering matching what the user sees.
 */
class OtoscopeSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : SurfaceView(context, attrs), SurfaceHolder.Callback {

    var circularMaskEnabled: Boolean = false
        set(value) {
            field = value
            renderLatest()
        }

    var mirrorHorizontal: Boolean = false
        set(value) {
            field = value
            renderLatest()
        }

    var manualRotationDeg: Float = 0f
        set(value) {
            field = value
            renderLatest()
        }

    var gyroRotationDeg: Float = 0f
        private set

    var onSingleTapListener: (() -> Unit)? = null

    private var currentBitmap: Bitmap? = null
    private var surfaceReady = false
    private val renderLock = Any()
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private var scaleFactor = 1.0f
    private var panX = 0f
    private var panY = 0f
    private val lastTouch = PointF()
    private var isDragging = false

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                scaleFactor = (scaleFactor * detector.scaleFactor).coerceIn(1.0f, 3.0f)
                if (scaleFactor <= 1.01f) {
                    scaleFactor = 1.0f
                    panX = 0f
                    panY = 0f
                }
                renderLatest()
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onSingleTapListener?.invoke()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                scaleFactor = 1.0f
                panX = 0f
                panY = 0f
                renderLatest()
                return true
            }
        }
    )

    init {
        holder.addCallback(this)
    }

    fun updateFrame(bitmap: Bitmap, gyroDeg: Float) {
        synchronized(renderLock) {
            val old = currentBitmap
            currentBitmap = bitmap
            gyroRotationDeg = gyroDeg
            if (old != null && old !== bitmap && !old.isRecycled) {
                old.recycle()
            }
            if (surfaceReady) {
                drawOnSurfaceLocked()
            }
        }
    }

    fun resetViewport() {
        scaleFactor = 1.0f
        panX = 0f
        panY = 0f
        renderLatest()
    }

    fun renderLatest() {
        synchronized(renderLock) {
            if (surfaceReady) {
                drawOnSurfaceLocked()
            }
        }
    }

    fun currentFrameSize(): Pair<Int, Int>? {
        synchronized(renderLock) {
            val bmp = currentBitmap ?: return null
            if (bmp.isRecycled) return null
            return bmp.width to bmp.height
        }
    }

    fun renderCurrentFrameBitmap(defaultSquareSize: Int = 720): Bitmap? {
        synchronized(renderLock) {
            val bmp = currentBitmap ?: return null
            if (bmp.isRecycled) return null
            val (targetW, targetH) = if (circularMaskEnabled) {
                defaultSquareSize to defaultSquareSize
            } else {
                val normManual = (((manualRotationDeg % 360f) + 360f) % 360f).toInt()
                val swapped = (normManual == 90 || normManual == 270)
                val rawW = if (swapped) bmp.height else bmp.width
                val rawH = if (swapped) bmp.width else bmp.height
                rawW.coerceAtLeast(16) to rawH.coerceAtLeast(16)
            }
            val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            drawFrameToCanvas(canvas, targetW, targetH, bmp)
            return out
        }
    }

    fun renderCurrentFrameBitmap(targetWidth: Int, targetHeight: Int): Bitmap? {
        synchronized(renderLock) {
            val bmp = currentBitmap ?: return null
            if (bmp.isRecycled) return null
            val safeW = targetWidth.coerceAtLeast(16)
            val safeH = targetHeight.coerceAtLeast(16)
            val out = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            drawFrameToCanvas(canvas, safeW, safeH, bmp)
            return out
        }
    }

    private fun drawOnSurfaceLocked() {
        if (!holder.surface.isValid) return
        val canvas = holder.lockCanvas() ?: return
        try {
            drawFrameToCanvas(canvas, canvas.width, canvas.height, currentBitmap)
        } finally {
            holder.unlockCanvasAndPost(canvas)
        }
    }

    private fun drawFrameToCanvas(canvas: Canvas, viewW: Int, viewH: Int, bmp: Bitmap?) {
        canvas.drawColor(Color.BLACK)
        if (bmp == null || bmp.isRecycled || viewW <= 0 || viewH <= 0) return

        val cx = viewW / 2f
        val cy = viewH / 2f
        val radius = min(viewW, viewH) / 2f

        canvas.save()
        if (circularMaskEnabled) {
            val clipPath = Path().apply {
                addCircle(cx, cy, radius, Path.Direction.CCW)
            }
            canvas.clipPath(clipPath)
        }

        val effPanX = if (width > 0) panX * (viewW.toFloat() / width.toFloat()) else panX
        val effPanY = if (height > 0) panY * (viewH.toFloat() / height.toFloat()) else panY
        canvas.translate(effPanX, effPanY)
        canvas.scale(
            if (mirrorHorizontal) -scaleFactor else scaleFactor,
            scaleFactor,
            cx,
            cy
        )
        canvas.rotate(gyroRotationDeg + manualRotationDeg, cx, cy)

        val imgAspect = bmp.width.toFloat() / bmp.height.toFloat().coerceAtLeast(1f)
        val dstSize = if (circularMaskEnabled) {
            val diameter = radius * 2f
            val dstW: Float
            val dstH: Float
            if (imgAspect >= 1f) {
                dstH = diameter
                dstW = diameter * imgAspect
            } else {
                dstW = diameter
                dstH = diameter / imgAspect
            }
            dstW to dstH
        } else {
            val normManual = (((manualRotationDeg % 360f) + 360f) % 360f).toInt()
            val swapped = (normManual == 90 || normManual == 270)
            val rotW = if (swapped) bmp.height.toFloat() else bmp.width.toFloat()
            val rotH = if (swapped) bmp.width.toFloat() else bmp.height.toFloat()
            val fitScale = min(
                viewW.toFloat() / rotW.coerceAtLeast(1f),
                viewH.toFloat() / rotH.coerceAtLeast(1f)
            )
            (bmp.width * fitScale) to (bmp.height * fitScale)
        }

        val halfW = dstSize.first / 2f
        val halfH = dstSize.second / 2f
        val dstRect = Rect(
            (cx - halfW).toInt(),
            (cy - halfH).toInt(),
            (cx + halfW).toInt(),
            (cy + halfH).toInt()
        )
        canvas.drawBitmap(bmp, null, dstRect, bitmapPaint)
        canvas.restore()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestureDetector.onTouchEvent(event)
        scaleDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouch.set(event.x, event.y)
                isDragging = true
            }
            MotionEvent.ACTION_MOVE -> {
                if (isDragging && event.pointerCount == 1 && !scaleDetector.isInProgress && scaleFactor > 1.0f) {
                    val dx = event.x - lastTouch.x
                    val dy = event.y - lastTouch.y
                    val maxPan = min(width, height) * 0.45f * (scaleFactor - 1f)
                    panX = (panX + dx).coerceIn(-maxPan, maxPan)
                    panY = (panY + dy).coerceIn(-maxPan, maxPan)
                    lastTouch.set(event.x, event.y)
                    renderLatest()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
            }
        }
        return true
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        synchronized(renderLock) {
            surfaceReady = true
            drawOnSurfaceLocked()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        synchronized(renderLock) {
            drawOnSurfaceLocked()
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        synchronized(renderLock) {
            surfaceReady = false
        }
    }
}

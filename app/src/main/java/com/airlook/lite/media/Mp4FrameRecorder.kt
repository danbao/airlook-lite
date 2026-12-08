package com.airlook.lite.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.view.Surface
import java.io.File

/**
 * Pure Android MediaCodec + MediaMuxer H.264 MP4 recorder using an input Surface.
 * Avoids device-specific YUV420 planar/semi-planar color format quirks.
 */
class Mp4FrameRecorder(private val context: Context) {
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var muxer: MediaMuxer? = null
    private var trackIndex = -1
    private var muxerStarted = false
    private var outputFile: File? = null
    private var startNs = 0L
    private var lastPtsUs = -1L
    private var width = 720
    private var height = 720
    private val lock = Any()
    @Volatile
    var isRecording = false
        private set

    val videoWidth: Int get() = width
    val videoHeight: Int get() = height

    fun start(frameWidth: Int = 720, frameHeight: Int = 720): Boolean {
        synchronized(lock) {
            if (isRecording) return false
            width = ((frameWidth.coerceIn(320, 1280) + 8) / 16) * 16
            height = ((frameHeight.coerceIn(320, 1280) + 8) / 16) * 16

            val tmpFile = File(context.cacheDir, "rec_${System.currentTimeMillis()}.mp4")
            outputFile = tmpFile

            return try {
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(
                        MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, 2_500_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, 20)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }

                val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surface = encoder.createInputSurface()
                encoder.start()

                val mp4Muxer = MediaMuxer(tmpFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

                codec = encoder
                inputSurface = surface
                muxer = mp4Muxer
                trackIndex = -1
                muxerStarted = false
                startNs = System.nanoTime()
                lastPtsUs = -1L
                isRecording = true
                true
            } catch (_: Exception) {
                releaseInternal()
                tmpFile.delete()
                false
            }
        }
    }

    fun pushFrame(bitmap: Bitmap) {
        synchronized(lock) {
            if (!isRecording) return
            val surface = inputSurface ?: return
            try {
                val canvas: Canvas = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                    surface.lockHardwareCanvas()
                } else {
                    surface.lockCanvas(null)
                }
                try {
                    canvas.drawColor(Color.BLACK)
                    val dst = Rect(0, 0, width, height)
                    canvas.drawBitmap(bitmap, null, dst, Paint(Paint.FILTER_BITMAP_FLAG))
                } finally {
                    surface.unlockCanvasAndPost(canvas)
                }
                drainEncoder(endOfStream = false)
            } catch (_: Exception) {
            }
        }
    }

    fun stop(): Uri? {
        synchronized(lock) {
            if (!isRecording) return null
            isRecording = false
            try {
                codec?.signalEndOfInputStream()
                drainEncoder(endOfStream = true)
            } catch (_: Exception) {
            } finally {
                releaseInternal()
            }
            val file = outputFile ?: return null
            outputFile = null
            return MediaSaver.publishVideoFile(context, file)
        }
    }

    private fun drainEncoder(endOfStream: Boolean) {
        val encoder = codec ?: return
        val mp4Muxer = muxer ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        val timeoutUs = if (endOfStream) 10_000L else 0L

        while (true) {
            val index = encoder.dequeueOutputBuffer(bufferInfo, timeoutUs)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) break
            } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!muxerStarted) {
                    trackIndex = mp4Muxer.addTrack(encoder.outputFormat)
                    mp4Muxer.start()
                    muxerStarted = true
                }
            } else if (index >= 0) {
                val encodedData = encoder.getOutputBuffer(index)
                if (encodedData != null && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    if (bufferInfo.size > 0 && muxerStarted) {
                        encodedData.position(bufferInfo.offset)
                        encodedData.limit(bufferInfo.offset + bufferInfo.size)
                        var ptsUs = bufferInfo.presentationTimeUs
                        if (ptsUs <= 0L) {
                            ptsUs = (System.nanoTime() - startNs) / 1000L
                        }
                        if (lastPtsUs >= 0L && ptsUs <= lastPtsUs) {
                            ptsUs = lastPtsUs + 1_000L
                        }
                        lastPtsUs = ptsUs
                        bufferInfo.presentationTimeUs = ptsUs
                        mp4Muxer.writeSampleData(trackIndex, encodedData, bufferInfo)
                    }
                }
                encoder.releaseOutputBuffer(index, false)
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break
                }
            }
        }
    }

    private fun releaseInternal() {
        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        codec = null
        try {
            inputSurface?.release()
        } catch (_: Exception) {
        }
        inputSurface = null
        try {
            if (muxerStarted) muxer?.stop()
        } catch (_: Exception) {
        }
        try {
            muxer?.release()
        } catch (_: Exception) {
        }
        muxer = null
        muxerStarted = false
        trackIndex = -1
        lastPtsUs = -1L
    }
}

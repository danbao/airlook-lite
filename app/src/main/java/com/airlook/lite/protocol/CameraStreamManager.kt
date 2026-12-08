package com.airlook.lite.protocol

import android.net.Network
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.net.DatagramSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class StreamStats(
    val fps: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    val transport: StreamTransport? = null,
    val receiving: Boolean = false
)

/**
 * Coordinates dual-transport (UDP 8032 + TCP 7060) streaming, matching native `startPreviewOpcom`.
 * Once one transport yields its first frame, the competing transport job is cancelled.
 */
class CameraStreamManager(
    private val ip: String,
    private val networkProvider: () -> Network?
) {
    val frameChannel = Channel<CameraFrame>(Channel.CONFLATED)

    private val _stats = MutableStateFlow(StreamStats())
    val stats: StateFlow<StreamStats> = _stats.asStateFlow()

    private var supervisorJob: Job? = null
    private var udpJob: Job? = null
    private var tcpJob: Job? = null

    private val frameCounter = AtomicInteger(0)
    private var fpsWindowStartMs = 0L

    fun start(scope: CoroutineScope) {
        stop()
        val winnerChosen = AtomicBoolean(false)
        fpsWindowStartMs = System.currentTimeMillis()
        frameCounter.set(0)
        _stats.value = StreamStats(receiving = false)

        val root = Job()
        supervisorJob = root

        val udpClient = UdpStreamClient(ip = ip) {
            DatagramSocket().also { sock -> networkProvider()?.bindSocket(sock) }
        }
        val tcpClient = TcpStreamClient(ip = ip) {
            networkProvider()?.socketFactory?.createSocket() ?: Socket()
        }

        udpJob = scope.launch(Dispatchers.IO + root) {
            udpClient.streamFrames { frame ->
                if (winnerChosen.compareAndSet(false, true)) {
                    tcpJob?.cancel()
                }
                emitFrame(frame)
            }
        }

        tcpJob = scope.launch(Dispatchers.IO + root) {
            tcpClient.streamFrames { frame ->
                if (winnerChosen.compareAndSet(false, true)) {
                    udpJob?.cancel()
                }
                emitFrame(frame)
            }
        }
    }

    private fun emitFrame(frame: CameraFrame) {
        frameChannel.trySend(frame)
        val count = frameCounter.incrementAndGet()
        val now = System.currentTimeMillis()
        val elapsed = now - fpsWindowStartMs
        val currentFps = if (elapsed >= 1000L) {
            val fps = ((count * 1000L) / elapsed).toInt()
            fpsWindowStartMs = now
            frameCounter.set(0)
            fps
        } else {
            _stats.value.fps
        }
        _stats.value = StreamStats(
            fps = currentFps,
            width = frame.width,
            height = frame.height,
            transport = frame.transport,
            receiving = true
        )
    }

    fun stop() {
        udpJob?.cancel()
        tcpJob?.cancel()
        supervisorJob?.cancel()
        udpJob = null
        tcpJob = null
        supervisorJob = null
        _stats.value = StreamStats(receiving = false)
    }
}

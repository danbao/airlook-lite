package com.airlook.lite.protocol

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.net.InetSocketAddress
import java.net.Socket

class TcpStreamClient(
    private val ip: String = CameraProtocol.DEFAULT_IP,
    private val port: Int = CameraProtocol.TCP_STREAM_PORT,
    private val socketFactory: () -> Socket = { Socket() }
) {
    suspend fun streamFrames(onFrame: suspend (CameraFrame) -> Unit) {
        val parser = TcpFrameParser()
        while (currentCoroutineContext().isActive) {
            var sock: Socket? = null
            try {
                sock = socketFactory().apply {
                    soTimeout = 3000
                    receiveBufferSize = 256 * 1024
                }
                sock.connect(InetSocketAddress(ip, port), 1500)
                parser.reset()
                val input = sock.getInputStream()
                val buf = ByteArray(32768)
                while (currentCoroutineContext().isActive) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    val frames = parser.feed(buf, read)
                    for (frame in frames) {
                        onFrame(frame)
                    }
                }
            } catch (_: Exception) {
                // Reconnect after brief backoff
            } finally {
                try {
                    sock?.close()
                } catch (_: Exception) {
                }
            }
            if (currentCoroutineContext().isActive) {
                delay(500)
            }
        }
    }
}

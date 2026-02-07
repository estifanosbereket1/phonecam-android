package com.phonecam

import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight, lock-free bridge between the streaming service (writer) and the dashboard UI
 * (reader). The UI polls these fields a few times a second — no binding or broadcasts needed.
 *
 * "Streaming" is derived from recent frame activity ([lastFrameMs]) rather than raw socket
 * state, so the tray's 2-second status poller (which opens and instantly drops a connection)
 * never makes the UI flicker "connected".
 */
object PhoneCamStats {
    val framesSent = AtomicLong(0)
    val bytesSent = AtomicLong(0)
    val connections = AtomicLong(0)   // total client (re)connections since service start
    val keyframeDrops = AtomicLong(0) // keyframes dropped for lack of SPS/PPS

    @Volatile var lastFrameMs: Long = 0L
    @Volatile var camera: String = "Back"
    @Volatile var clientHost: String = ""

    // Mirrors the encoder configuration in CameraService.setupCodec().
    const val WIDTH = 1920
    const val HEIGHT = 1080
    const val FPS = 30
    const val BITRATE_BPS = 6_000_000

    fun onFrameSent(bytes: Int) {
        framesSent.incrementAndGet()
        bytesSent.addAndGet(bytes.toLong())
        lastFrameMs = System.currentTimeMillis()
    }

    fun onKeyframeDropped() { keyframeDrops.incrementAndGet() }

    fun onCamera(name: String) { camera = name }

    fun onClient(host: String) {
        clientHost = host
        connections.incrementAndGet()
    }
}
# updated
# fps tracking
# bitrate display
# main thread
# stats reset
# stats pause fix

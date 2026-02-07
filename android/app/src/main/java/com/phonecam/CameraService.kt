package com.phonecam

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.camera2.*
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.IBinder
import android.view.Surface
import androidx.core.app.NotificationCompat
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

class CameraService : Service() {
    private var cameraDevice: CameraDevice? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val controlExecutor = Executors.newSingleThreadExecutor()
    private var codec: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var currentCameraIndex = 0 // 0 = back, 1 = front

    // Exactly one StreamServer/pump owns the codec at a time. A pump is the ONLY thread that
    // dequeues the codec — spawning a consumer per TCP connection caused concurrent
    // dequeueOutputBuffer calls ("Invalid to call while another dequeue output request is
    // pending"), which broke every reconnect and camera switch.
    private var streamServer: StreamServer? = null
    private var pumpThread: Thread? = null

    // The single active client. The pump writes here; the accept loop fills it. A new
    // connection while a client is already active (e.g. the tray's 2s status poller) is
    // closed immediately so it never disturbs the live daemon stream.
    @Volatile private var clientSocket: Socket? = null
    @Volatile private var clientOut: DataOutputStream? = null

    override fun onCreate() {
        super.onCreate()

        val channelId = "phonecam_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId, "Camera Stream", NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("PhoneCam Streaming")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()
        startForeground(1, notification)

        setupCodec()
        openCamera(currentCameraIndex)
        startAcceptLoop()
        startControlServer()
    }

    /** Tears down any existing codec+pump and starts a fresh one. Safe to call repeatedly. */
    private fun setupCodec() {
        // Stop and join the old pump BEFORE releasing the codec it is dequeuing.
        streamServer?.stop()
        pumpThread?.let { try { it.join(500) } catch (e: InterruptedException) {} }

        codec?.let {
            try { it.stop() } catch (e: Exception) {}
            it.release()
        }
        encoderSurface?.release()

        val newCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080)
        format.setInteger(MediaFormat.KEY_BIT_RATE, 6000000)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, 0x7F000789)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        // Make every keyframe self-contained: the encoder prepends SPS+PPS to each sync frame,
        // so a client that connects mid-stream gets decodable data. (API 29+; ignored below.)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            format.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
        }
        newCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoderSurface = newCodec.createInputSurface()
        newCodec.start()
        codec = newCodec

        val server = StreamServer(
            newCodec,
            clientProvider = { clientOut },
            onClientLost = { dead -> dropClient(dead) },
            onFrameSent = { bytes -> PhoneCamStats.onFrameSent(bytes) },
            onKeyframeDropped = { PhoneCamStats.onKeyframeDropped() }
        )
        streamServer = server
        pumpThread = Thread { server.pump() }.also { it.start() }
    }

    /** Accepts daemon connections. One client at a time; extras are closed immediately. */
    private fun startAcceptLoop() {
        executor.execute {
            try {
                android.util.Log.d("PhoneCam", "Binding stream socket on 8888...")
                val serverSocket = ServerSocket(8888)
                android.util.Log.d("PhoneCam", "Stream socket bound")
                while (true) {
                    val client = serverSocket.accept()
                    if (clientOut != null) {
                        // A stream is already live — this is the poller or a second viewer.
                        // Closing it still lets the poller's connect-check succeed.
                        try { client.close() } catch (e: Exception) {}
                        continue
                    }
                    android.util.Log.d("PhoneCam", "Client connected: ${client.inetAddress}")
                    clientSocket = client
                    clientOut = DataOutputStream(client.getOutputStream())
                    PhoneCamStats.onClient(client.inetAddress?.hostAddress ?: "")
                    requestSyncFrame()
                }
            } catch (e: Exception) {
                android.util.Log.e("PhoneCam", "Stream socket error: ${e.message}", e)
            }
        }
    }

    /** Clears [dead] if it is still the active client and closes its socket. */
    @Synchronized
    private fun dropClient(dead: DataOutputStream?) {
        if (dead != null && clientOut !== dead) return // already replaced — leave it alone
        clientOut = null
        try { clientSocket?.close() } catch (e: Exception) {}
        clientSocket = null
        android.util.Log.d("PhoneCam", "Client dropped, ready for new connection")
    }

    /** Asks the encoder to emit an immediate keyframe (carries SPS/PPS via the prepend flag). */
    private fun requestSyncFrame() {
        try {
            val bundle = android.os.Bundle()
            bundle.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            codec?.setParameters(bundle)
        } catch (e: Exception) {
            android.util.Log.w("PhoneCam", "requestSyncFrame failed: ${e.message}")
        }
    }

    // Control server on port 8889 — receives single-line commands
    private fun startControlServer() {
        controlExecutor.execute {
            try {
                val serverSocket = ServerSocket(8889)
                android.util.Log.d("PhoneCam", "Control server bound on 8889")
                while (true) {
                    val client = serverSocket.accept()
                    val cmd = client.getInputStream().bufferedReader().readLine()?.trim()
                    android.util.Log.d("PhoneCam", "Control command: $cmd")
                    when (cmd) {
                        "switch" -> switchCamera()
                        "front"  -> setCamera(1)
                        "back"   -> setCamera(0)
                    }
                    client.close()
                }
            } catch (e: Exception) {
                android.util.Log.e("PhoneCam", "Control server error: ${e.message}")
            }
        }
    }

    private fun switchCamera() {
        currentCameraIndex = if (currentCameraIndex == 0) 1 else 0
        android.util.Log.d("PhoneCam", "Switching to camera $currentCameraIndex")
        restartCamera()
    }

    private fun setCamera(index: Int) {
        if (currentCameraIndex == index) return
        currentCameraIndex = index
        android.util.Log.d("PhoneCam", "Setting camera to $index")
        restartCamera()
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun restartCamera() {
        mainHandler.post {
            // A fresh encoder surface is required: a new camera will NOT feed an input surface
            // that was already bound to the previous camera, so the image would stay frozen on
            // the old camera. Recreate the codec (new surface) and drop the client so the
            // daemon reconnects with a fresh decoder onto the new stream.
            dropClient(null)
            cameraDevice?.close()
            setupCodec()
            openCamera(currentCameraIndex)
        }
    }

    private fun openCamera(index: Int) {
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        // index 0 = back, 1 = front. Selecting by LENS_FACING (not a raw list index) is
        // essential: this phone exposes several rear cameras (depth/macro), so cameraIdList[1]
        // is another BACK sensor — picking it made "front" show the same scene.
        val wantFacing = if (index == 1) CameraCharacteristics.LENS_FACING_FRONT
                         else CameraCharacteristics.LENS_FACING_BACK
        val cameraId = cameraIdForFacing(manager, wantFacing)
            ?: manager.cameraIdList.getOrNull(index)
        if (cameraId == null) {
            android.util.Log.e("PhoneCam", "No camera found for facing=$wantFacing (index $index)")
            return
        }
        android.util.Log.d("PhoneCam", "Opening camera id=$cameraId (index=$index, facing=$wantFacing)")
        PhoneCamStats.onCamera(if (wantFacing == CameraCharacteristics.LENS_FACING_FRONT) "Front" else "Back")
        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    createCaptureSession()
                }
                override fun onDisconnected(camera: CameraDevice) = camera.close()
                override fun onError(camera: CameraDevice, error: Int) {
                    android.util.Log.e("PhoneCam", "Camera error: $error")
                    camera.close()
                }
            }, mainHandler) // <-- pass mainHandler here too
        } catch (e: SecurityException) {
            android.util.Log.e("PhoneCam", "Camera permission denied: ${e.message}")
        }
    }

    /** First camera id whose lens faces [facing] (LENS_FACING_BACK / _FRONT), or null. */
    private fun cameraIdForFacing(manager: CameraManager, facing: Int): String? {
        return try {
            manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == facing
            }
        } catch (e: Exception) {
            android.util.Log.e("PhoneCam", "cameraIdForFacing failed: ${e.message}")
            null
        }
    }

    private fun createCaptureSession() {
        val device = cameraDevice ?: return
        val enc = encoderSurface ?: return
        // Optional second target: the dashboard's on-screen live preview. It mirrors exactly
        // the frames being encoded for the PC, since both come from the same capture request.
        val preview = previewSurface?.takeIf { it.isValid }
        val targets = if (preview != null) listOf(enc, preview) else listOf(enc)
        device.createCaptureSession(
            targets,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    val rb = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                    targets.forEach { rb.addTarget(it) }
                    rb.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                    session.setRepeatingRequest(rb.build(), null, null)
                    android.util.Log.d(
                        "PhoneCam",
                        "Capture session started (camera $currentCameraIndex, preview=${preview != null})"
                    )
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    android.util.Log.e("PhoneCam", "Capture session config failed (targets=${targets.size})")
                    // Never let the preview break streaming: drop it and retry encoder-only.
                    if (targets.size > 1) {
                        previewSurface = null
                        createCaptureSession()
                    }
                }
            }, mainHandler
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            // The dashboard taps the status card to flip the camera from the phone itself.
            ACTION_TOGGLE_CAMERA -> switchCamera()
            // The dashboard's live-preview surface attached/detached — rebuild the session.
            ACTION_REBUILD_SESSION -> mainHandler.post { if (cameraDevice != null) createCaptureSession() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        streamServer?.stop()
        pumpThread?.let { try { it.join(500) } catch (e: InterruptedException) {} }
        dropClient(null)
        cameraDevice?.close()
        codec?.let {
            try { it.stop() } catch (e: Exception) {}
            it.release()
        }
        encoderSurface?.release()
    }

    companion object {
        const val ACTION_TOGGLE_CAMERA = "com.phonecam.action.TOGGLE_CAMERA"
        const val ACTION_REBUILD_SESSION = "com.phonecam.action.REBUILD_SESSION"

        // Set by the dashboard's TextureView; consumed as a second capture target.
        @Volatile var previewSurface: Surface? = null
    }
}
# updated
# h264 encoding
# open failure
# foreground service
# resource release
# encoder config
# camera switch
# no back camera
# bitrate adjust
# surface release
# cleanup
# final cleanup

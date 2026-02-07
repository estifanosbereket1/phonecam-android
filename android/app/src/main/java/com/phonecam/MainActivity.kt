package com.phonecam

import android.Manifest
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import kotlin.math.max

class MainActivity : AppCompatActivity() {

    // --- palette ---
    private val BG0 = 0xFF0B1020.toInt()
    private val BG1 = 0xFF131C33.toInt()
    private val CARD = 0xFF18203A.toInt()
    private val STROKE = 0xFF273253.toInt()
    private val TEXT1 = 0xFFF2F5FF.toInt()
    private val TEXT2 = 0xFF8C99BD.toInt()
    private val GREEN = 0xFF3DDC84.toInt()
    private val AMBER = 0xFFFFB020.toInt()
    private val BLUE = 0xFF55A6FF.toInt()

    // --- live views ---
    private lateinit var statusCard: LinearLayout
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var statusSub: TextView
    private lateinit var tapHint: TextView
    private lateinit var hintCard: LinearLayout
    private lateinit var bigThroughput: TextView
    private lateinit var throughputUnit: TextView
    private lateinit var spark: SparklineView
    private lateinit var camVal: TextView
    private lateinit var dataVal: TextView
    private lateinit var framesVal: TextView
    private lateinit var uptimeVal: TextView
    private lateinit var peakVal: TextView
    private lateinit var avgVal: TextView
    private lateinit var reconnectVal: TextView
    private lateinit var dropsVal: TextView
    private lateinit var previewView: TextureView
    private var previewSurface: Surface? = null

    private val handler = Handler(Looper.getMainLooper())

    // throughput / session bookkeeping
    private var lastBytes = 0L
    private var lastTime = 0L
    private var sessionStart = 0L
    private var baseBytes = 0L
    private var baseFrames = 0L
    private var baseConnections = 0L
    private var baseDrops = 0L
    private var peakMbps = 0f
    private var wasStreaming = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BG0
        window.navigationBarColor = BG0
        setContentView(buildUi())

        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 1)
        } else {
            startCameraService()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1 && grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            startCameraService()
        }
    }

    private fun startCameraService() {
        startForegroundService(Intent(this, CameraService::class.java))
    }

    override fun onResume() {
        super.onResume()
        handler.post(poll)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(poll)
        dotPulse.cancel()
    }

    // ---------------------------------------------------------------- UI build

    private fun buildUi(): View {
        val scroll = ScrollView(this)
        scroll.isFillViewport = true

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(BG0, BG1)
        )
        root.setPadding(dp(20), dp(30), dp(20), dp(28))

        // Header
        val header = LinearLayout(this)
        header.gravity = Gravity.CENTER_VERTICAL
        val logo = TextView(this).apply {
            text = "◉"; setTextColor(GREEN); textSize = 26f
        }
        val titleBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleBox.addView(TextView(this).apply {
            text = "PhoneCam"; setTextColor(TEXT1); textSize = 26f
            setTypeface(typeface, Typeface.BOLD)
        })
        titleBox.addView(TextView(this).apply {
            text = "USB Webcam Bridge"; setTextColor(TEXT2); textSize = 12f
            letterSpacing = 0.05f
        })
        header.addView(logo, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            marginEnd = dp(12)
        })
        header.addView(titleBox, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        header.addView(pill("v1.0"))
        root.add(header, 0)

        // Status hero card
        statusCard = card()
        val statusRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        statusDot = View(this).apply { background = circle(AMBER) }
        statusText = TextView(this).apply {
            text = "WAITING FOR PC"; setTextColor(AMBER); textSize = 22f
            setTypeface(typeface, Typeface.BOLD); letterSpacing = 0.02f
        }
        statusRow.addView(statusDot, LinearLayout.LayoutParams(dp(14), dp(14)).apply {
            marginEnd = dp(12)
        })
        statusRow.addView(statusText)
        statusSub = TextView(this).apply {
            text = "Start the daemon on your computer"; setTextColor(TEXT2); textSize = 13f
            setPadding(0, dp(8), 0, 0)
        }
        tapHint = TextView(this).apply {
            text = "Tap to flip camera  ⟳"; setTextColor(BLUE); textSize = 12f
            setPadding(0, dp(10), 0, 0); visibility = View.GONE
        }
        statusCard.addView(statusRow)
        statusCard.addView(statusSub)
        statusCard.addView(tapHint)
        statusCard.setOnClickListener {
            startService(
                Intent(this, CameraService::class.java)
                    .setAction(CameraService.ACTION_TOGGLE_CAMERA)
            )
        }
        root.add(statusCard, dp(18))

        // "Get started" hint — only visible while waiting for the PC
        hintCard = card()
        hintCard.addView(label("GET STARTED"))
        hintCard.addView(hintLine("1.  Plug this phone into your PC over USB"))
        hintCard.addView(hintLine("2.  Start the bridge daemon on the PC:"))
        hintCard.addView(codeLine("phonecam-tray  ▸  Start Daemon"))
        hintCard.addView(codeLine("./phonecamd      (manual)"))
        root.add(hintCard, dp(14))

        // Live preview — a small square mirroring exactly the frames sent to the PC
        val previewCard = card()
        previewCard.addView(label("LIVE PREVIEW"))
        val pvRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        previewView = TextureView(this)
        val pvFrame = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(0xFF070C18.toInt())
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), STROKE)
            }
            clipToOutline = true
        }
        pvFrame.addView(previewView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val sq = dp(118)
        pvRow.addView(pvFrame, LinearLayout.LayoutParams(sq, sq))
        val pvText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, 0, 0)
        }
        pvText.addView(TextView(this).apply {
            text = "Exactly what your PC sees"; setTextColor(TEXT1); textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
        })
        pvText.addView(TextView(this).apply {
            text = "Live ${PhoneCamStats.WIDTH}×${PhoneCamStats.HEIGHT} H.264 feed"
            setTextColor(TEXT2); textSize = 12f; setPadding(0, dp(4), 0, 0)
        })
        pvRow.addView(pvText, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        previewCard.addView(pvRow)
        root.add(previewCard, dp(14))
        previewView.surfaceTextureListener = previewListener

        // Throughput hero card
        val tCard = card()
        tCard.addView(label("LIVE THROUGHPUT"))
        val tRow = LinearLayout(this).apply { gravity = Gravity.BOTTOM }
        bigThroughput = TextView(this).apply {
            text = "0.0"; setTextColor(TEXT1); textSize = 46f
            setTypeface(typeface, Typeface.BOLD)
        }
        throughputUnit = TextView(this).apply {
            text = "Mbps"; setTextColor(BLUE); textSize = 16f
            setPadding(dp(8), 0, 0, dp(8)); setTypeface(typeface, Typeface.BOLD)
        }
        tRow.addView(bigThroughput)
        tRow.addView(throughputUnit)
        tCard.addView(tRow, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            topMargin = dp(2)
        })
        spark = SparklineView(this)
        tCard.addView(spark, LinearLayout.LayoutParams(MATCH_PARENT, dp(56)).apply {
            topMargin = dp(10)
        })
        tCard.addView(TextView(this).apply {
            text = "Target ${PhoneCamStats.BITRATE_BPS / 1_000_000} Mbps · H.264 hardware encode"
            setTextColor(TEXT2); textSize = 11f; setPadding(0, dp(8), 0, 0)
        })
        root.add(tCard, dp(14))

        // Stat tiles
        val cam = tile("Camera"); camVal = cam.second
        val data = tile("Data Sent"); dataVal = data.second
        val frames = tile("Frames"); framesVal = frames.second
        val uptime = tile("Uptime"); uptimeVal = uptime.second
        val res = tile("Resolution")
        res.second.text = "${PhoneCamStats.WIDTH}×${PhoneCamStats.HEIGHT}"
        val fps = tile("Frame Rate")
        fps.second.text = "${PhoneCamStats.FPS} fps"

        camVal.text = PhoneCamStats.camera
        dataVal.text = "0 B"
        framesVal.text = "0"
        uptimeVal.text = "—"

        root.add(row(res.first, fps.first), dp(14))
        root.add(row(cam.first, uptime.first), dp(12))
        root.add(row(data.first, frames.first), dp(12))

        val peak = tile("Peak"); peakVal = peak.second
        val avg = tile("Average"); avgVal = avg.second
        val recon = tile("Reconnects"); reconnectVal = recon.second
        val drops = tile("Keyframe Drops"); dropsVal = drops.second
        peakVal.text = "0.0 Mbps"; avgVal.text = "0.0 Mbps"
        reconnectVal.text = "0"; dropsVal.text = "0"
        root.add(row(peak.first, avg.first), dp(12))
        root.add(row(recon.first, drops.first), dp(12))

        // Footer / device card
        val footer = card()
        footer.addView(label("THIS DEVICE"))
        footer.addView(kv("Model", "${Build.MANUFACTURER} ${Build.MODEL}"))
        footer.addView(kv("Android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"))
        footer.addView(kv("Link", "USB · ADB :8888"))
        root.add(footer, dp(14))

        scroll.addView(root, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return scroll
    }

    // ---------------------------------------------------------------- helpers

    private fun LinearLayout.add(v: View, topMargin: Int) {
        addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            this.topMargin = topMargin
        })
    }

    private fun card(): LinearLayout {
        val l = LinearLayout(this)
        l.orientation = LinearLayout.VERTICAL
        l.background = GradientDrawable().apply {
            setColor(CARD)
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1), STROKE)
        }
        l.setPadding(dp(18), dp(16), dp(18), dp(16))
        return l
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text; setTextColor(TEXT2); textSize = 11f; letterSpacing = 0.10f
    }

    private fun hintLine(text: String) = TextView(this).apply {
        this.text = text; setTextColor(TEXT1); textSize = 13f; setPadding(0, dp(10), 0, 0)
    }

    private fun codeLine(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(BLUE)
        textSize = 13f
        typeface = Typeface.MONOSPACE
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = GradientDrawable().apply {
            setColor(0xFF0E1730.toInt())
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), STROKE)
        }
        val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        lp.topMargin = dp(8)
        layoutParams = lp
    }

    private fun tile(name: String): Pair<LinearLayout, TextView> {
        val c = card()
        c.addView(label(name.uppercase()))
        val v = TextView(this).apply {
            setTextColor(TEXT1); textSize = 21f
            setTypeface(typeface, Typeface.BOLD); setPadding(0, dp(6), 0, 0)
        }
        c.addView(v)
        return c to v
    }

    private fun row(a: View, b: View): LinearLayout {
        val r = LinearLayout(this)
        r.addView(a, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        r.addView(b, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(6) })
        return r
    }

    private fun kv(k: String, v: String): LinearLayout {
        val r = LinearLayout(this)
        r.setPadding(0, dp(6), 0, 0)
        r.addView(TextView(this).apply {
            text = k; setTextColor(TEXT2); textSize = 13f
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        r.addView(TextView(this).apply {
            text = v; setTextColor(TEXT1); textSize = 13f
            gravity = Gravity.END; setTypeface(typeface, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.4f))
        return r
    }

    private fun pill(text: String) = TextView(this).apply {
        this.text = text; setTextColor(BLUE); textSize = 12f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        background = GradientDrawable().apply {
            setColor(0xFF14213D.toInt())
            cornerRadius = dp(20).toFloat()
            setStroke(dp(1), STROKE)
        }
    }

    private fun circle(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    // pulsing animation for the status dot
    private val dotPulse = ValueAnimator.ofFloat(0.35f, 1f).apply {
        duration = 850
        repeatMode = ValueAnimator.REVERSE
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener { statusDot.alpha = it.animatedValue as Float }
    }

    // ---------------------------------------------------------------- preview

    private val previewListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
            st.setDefaultBufferSize(PhoneCamStats.WIDTH, PhoneCamStats.HEIGHT)
            val s = Surface(st)
            previewSurface = s
            CameraService.previewSurface = s
            rebuildSession()
            configureTransform(width, height)
        }

        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
            configureTransform(width, height)
        }

        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
            CameraService.previewSurface = null
            rebuildSession() // session drops back to encoder-only; streaming continues
            previewSurface?.release()
            previewSurface = null
            return true
        }

        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
    }

    private fun rebuildSession() {
        try {
            startService(
                Intent(this, CameraService::class.java)
                    .setAction(CameraService.ACTION_REBUILD_SESSION)
            )
        } catch (e: Exception) {
            // service may be momentarily stopping — harmless
        }
    }

    /** Center-crops the 16:9 camera feed to fill the square preview without distortion. */
    private fun configureTransform(viewW: Int, viewH: Int) {
        if (viewW == 0 || viewH == 0) return
        val bufW = PhoneCamStats.WIDTH.toFloat()
        val bufH = PhoneCamStats.HEIGHT.toFloat()
        val cover = max(viewW / bufW, viewH / bufH)
        val m = Matrix()
        m.setScale(cover * bufW / viewW, cover * bufH / viewH, viewW / 2f, viewH / 2f)
        previewView.setTransform(m)
    }

    // ---------------------------------------------------------------- polling

    private val poll = object : Runnable {
        override fun run() {
            update()
            handler.postDelayed(this, 500)
        }
    }

    private fun update() {
        val now = System.currentTimeMillis()
        val bytes = PhoneCamStats.bytesSent.get()
        val frames = PhoneCamStats.framesSent.get()
        val connections = PhoneCamStats.connections.get()
        val drops = PhoneCamStats.keyframeDrops.get()
        val streaming = PhoneCamStats.lastFrameMs > 0 && (now - PhoneCamStats.lastFrameMs) < 1500

        if (streaming && !wasStreaming) {
            sessionStart = now; baseBytes = bytes; baseFrames = frames
            baseConnections = connections; baseDrops = drops; peakMbps = 0f
            lastBytes = bytes; lastTime = now
        }

        var mbps = 0f
        if (streaming && lastTime > 0) {
            val dt = max(1L, now - lastTime)
            mbps = (bytes - lastBytes) * 8f / (dt * 1000f)
        }
        lastBytes = bytes; lastTime = now
        if (streaming) peakMbps = max(peakMbps, mbps)

        val uptimeMs = now - sessionStart
        val avgMbps = if (streaming && uptimeMs > 500) {
            (bytes - baseBytes) * 8f / (uptimeMs * 1000f)
        } else 0f

        if (streaming) {
            statusDot.background = circle(GREEN)
            statusText.text = "STREAMING"
            statusText.setTextColor(GREEN)
            val host = PhoneCamStats.clientHost.ifEmpty { "PC" }
            statusSub.text = "Receiving from $host · ${PhoneCamStats.camera} camera"
            tapHint.visibility = View.VISIBLE
            hintCard.visibility = View.GONE
            if (!dotPulse.isStarted) dotPulse.start()
        } else {
            statusDot.background = circle(AMBER)
            statusDot.alpha = 1f
            statusText.text = "WAITING FOR PC"
            statusText.setTextColor(AMBER)
            statusSub.text = "Start the daemon on your computer"
            tapHint.visibility = View.GONE
            hintCard.visibility = View.VISIBLE
            dotPulse.cancel()
            mbps = 0f
        }

        bigThroughput.text = String.format("%.1f", mbps)
        spark.push(mbps)
        camVal.text = PhoneCamStats.camera
        dataVal.text = formatBytes(if (streaming) bytes - baseBytes else 0)
        framesVal.text = formatCount(if (streaming) frames - baseFrames else 0)
        uptimeVal.text = if (streaming) formatUptime(uptimeMs) else "—"
        peakVal.text = String.format("%.1f Mbps", if (streaming) peakMbps else 0f)
        avgVal.text = String.format("%.1f Mbps", avgMbps)
        reconnectVal.text = (if (streaming) connections - baseConnections else 0).toString()
        dropsVal.text = (if (streaming) drops - baseDrops else 0).toString()

        wasStreaming = streaming
    }

    private fun formatBytes(b: Long): String = when {
        b >= 1_000_000_000 -> String.format("%.1f GB", b / 1e9)
        b >= 1_000_000 -> String.format("%.1f MB", b / 1e6)
        b >= 1_000 -> String.format("%.1f KB", b / 1e3)
        else -> "$b B"
    }

    private fun formatCount(n: Long): String {
        if (n < 1000) return n.toString()
        val s = n.toString()
        val sb = StringBuilder()
        for (i in s.indices) {
            if (i > 0 && (s.length - i) % 3 == 0) sb.append(',')
            sb.append(s[i])
        }
        return sb.toString()
    }

    private fun formatUptime(ms: Long): String {
        val totalSec = ms / 1000
        return String.format("%02d:%02d:%02d", totalSec / 3600, (totalSec % 3600) / 60, totalSec % 60)
    }

    // ---------------------------------------------------------------- sparkline

    private class SparklineView(ctx: Context) : View(ctx) {
        private val data = FloatArray(64)
        private var count = 0
        private var maxV = 1f

        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4f
            color = 0xFF55A6FF.toInt()
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        fun push(v: Float) {
            if (count < data.size) {
                data[count++] = v
            } else {
                System.arraycopy(data, 1, data, 0, data.size - 1)
                data[data.size - 1] = v
            }
            var m = 1f
            for (i in 0 until count) m = max(m, data[i])
            maxV = m
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (count < 2) return
            val w = width.toFloat()
            val h = height.toFloat()
            val dx = w / (data.size - 1)
            val path = Path()
            val area = Path()
            for (i in 0 until count) {
                val x = i * dx
                val y = h - (data[i] / maxV) * (h - 6f) - 3f
                if (i == 0) {
                    path.moveTo(x, y); area.moveTo(x, h); area.lineTo(x, y)
                } else {
                    path.lineTo(x, y); area.lineTo(x, y)
                }
            }
            area.lineTo((count - 1) * dx, h)
            area.close()
            fillPaint.shader = LinearGradient(
                0f, 0f, 0f, h, 0x5555A6FF, 0x0055A6FF, Shader.TileMode.CLAMP
            )
            canvas.drawPath(area, fillPaint)
            canvas.drawPath(path, linePaint)
        }
    }
}
# updated
# wire up
# runtime permission
# resolution select
# stop button
# camera toggle
# auto start
# quality selector
# preview thumbnail
# keep screen on

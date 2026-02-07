package com.phonecam

import android.media.MediaCodec
import android.media.MediaFormat
import java.io.DataOutputStream
import java.nio.ByteBuffer

/**
 * Single, persistent consumer of one [MediaCodec]. Exactly one [pump] thread runs for the
 * lifetime of the codec and is the ONLY caller of [MediaCodec.dequeueOutputBuffer] — this is
 * what prevents the "Invalid to call while another dequeue output request is pending" crash
 * that happened when a new consumer thread was spawned per TCP connection.
 *
 * The pump always drains the codec (so the encoder never stalls) and writes each access unit
 * to whatever client [clientProvider] currently returns, dropping frames when no one is
 * connected. On write failure it reports the dead stream via [onClientLost] so the accept
 * loop can hand it the next connection.
 *
 * SPS/PPS reconnect fix: parameter sets are learned from the bitstream (NAL type 7 = SPS,
 * 8 = PPS) and from the codec-config buffer / format-change event, then cached for the
 * codec's whole life. They are prepended to any keyframe that doesn't already carry them, so
 * a client that connects mid-stream still receives a decodable IDR.
 */
class StreamServer(
    private val codec: MediaCodec,
    private val clientProvider: () -> DataOutputStream?,
    private val onClientLost: (DataOutputStream) -> Unit,
    private val onFrameSent: (Int) -> Unit = {},
    private val onKeyframeDropped: () -> Unit = {}
) {
    @Volatile private var spsData: ByteArray? = null
    @Volatile private var ppsData: ByteArray? = null
    @Volatile var running = true

    fun stop() {
        running = false
    }

    fun pump() {
        val info = MediaCodec.BufferInfo()
        android.util.Log.d("StreamServer", "pump started")

        while (running) {
            val index = try {
                codec.dequeueOutputBuffer(info, 10000)
            } catch (e: Exception) {
                // Codec was stopped/released out from under us (camera switch / shutdown).
                android.util.Log.d("StreamServer", "pump ending: ${e.message}")
                return
            }

            if (index >= 0) {
                val buffer = codec.getOutputBuffer(index)
                if (buffer != null && info.size > 0) {
                    val data = ByteArray(info.size)
                    buffer.get(data)

                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    val isKeyFrame = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                    cacheParameterSets(data)

                    // The codec-config buffer is SPS/PPS only — cached above, nothing to send.
                    if (!isConfig) {
                        val payload = buildPayload(data, isKeyFrame)
                        if (payload != null) send(payload)
                    }
                }
                releaseQuietly(index)

            } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = codec.outputFormat
                extractParameterSet(format, "csd-0")?.let { spsData = it }
                extractParameterSet(format, "csd-1")?.let { ppsData = it }
                android.util.Log.d(
                    "StreamServer",
                    "format changed — SPS: ${spsData?.size}b PPS: ${ppsData?.size}b"
                )
            }
        }
        android.util.Log.d("StreamServer", "pump stopped")
    }

    /** Builds the wire payload, or null if a keyframe must be dropped for lack of SPS/PPS. */
    private fun buildPayload(data: ByteArray, isKeyFrame: Boolean): ByteArray? {
        if (isKeyFrame && firstNalType(data) != NAL_SPS) {
            val sps = spsData
            val pps = ppsData
            if (sps == null || pps == null) {
                android.util.Log.w("StreamServer", "keyframe dropped — SPS/PPS not ready")
                onKeyframeDropped()
                return null
            }
            return sps + pps + data
        }
        return data
    }

    private fun send(payload: ByteArray) {
        val out = clientProvider() ?: return // no client connected — drop frame
        try {
            out.writeInt(payload.size)
            out.write(payload)
            out.flush()
            onFrameSent(payload.size)
        } catch (e: Exception) {
            android.util.Log.d("StreamServer", "client write failed: ${e.message}")
            onClientLost(out)
        }
    }

    private fun releaseQuietly(index: Int) {
        try {
            codec.releaseOutputBuffer(index, false)
        } catch (e: Exception) {
            // codec released mid-switch — nothing to do
        }
    }

    // --- SPS/PPS extraction -------------------------------------------------

    /** Scans an Annex-B access unit and caches any SPS (type 7) / PPS (type 8) NALs found. */
    private fun cacheParameterSets(data: ByteArray) {
        for (nal in splitNals(data)) {
            when (firstNalType(nal)) {
                NAL_SPS -> spsData = nal
                NAL_PPS -> ppsData = nal
            }
        }
    }

    /** Splits an Annex-B buffer into NAL units, each retaining its leading start code. */
    private fun splitNals(data: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>()
        var i = 0
        while (i + 2 < data.size) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                // Absorb a preceding zero so 4-byte start codes stay intact.
                val start = if (i > 0 && data[i - 1] == 0.toByte()) i - 1 else i
                starts.add(start)
                i += 3
            } else {
                i++
            }
        }
        val nals = ArrayList<ByteArray>(starts.size)
        for (k in starts.indices) {
            val s = starts[k]
            val e = if (k + 1 < starts.size) starts[k + 1] else data.size
            nals.add(data.copyOfRange(s, e))
        }
        return nals
    }

    /** NAL type (lower 5 bits) of the first NAL in an Annex-B buffer, or -1 if none. */
    private fun firstNalType(data: ByteArray): Int {
        var i = 0
        if (data.size >= 4 &&
            data[0] == 0.toByte() && data[1] == 0.toByte() &&
            data[2] == 0.toByte() && data[3] == 1.toByte()
        ) {
            i = 4
        } else if (data.size >= 3 &&
            data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 1.toByte()
        ) {
            i = 3
        }
        if (i >= data.size) return -1
        return data[i].toInt() and 0x1F
    }

    private fun extractParameterSet(format: MediaFormat, key: String): ByteArray? {
        return try {
            val buffer: ByteBuffer = format.getByteBuffer(key) ?: return null
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            bytes
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        private const val NAL_SPS = 7
        private const val NAL_PPS = 8
    }
}
# updated
# disconnect crash
# usb detach
# duplicate fix
# write loop
# stream freeze

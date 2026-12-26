package com.firetv.camerawall

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Decodes raw H.264/H.265 Annex-B frames from kp2p with MediaCodec and draws them on a Surface.
 * Video only. [onError] is called from the decoder thread.
 */
class Kp2pVideoPlayer(private val surface: Surface, private val onError: (String) -> Unit) {

    private data class Frame(val data: ByteArray, val key: Boolean)

    private val queue = LinkedBlockingQueue<Frame>(8)

    @Volatile
    private var running = false
    @Volatile
    private var codecName: String = ""
    @Volatile
    private var width = 0
    @Volatile
    private var height = 0
    @Volatile
    private var fps = 15

    private var worker: Thread? = null
    private var codec: MediaCodec? = null
    private var ptsUs = 0L

    fun setStreamInfo(codec: String, width: Int, height: Int, fps: Int) {
        if (codecName.isEmpty()) {
            codecName = codec
            this.width = width
            this.height = height
            this.fps = fps.coerceIn(1, 60)
        }
    }

    fun start() {
        if (running) return
        running = true
        worker = Thread({ decodeLoop() }, "Kp2pDecoder").also { it.start() }
    }

    fun offer(data: ByteArray, key: Boolean) {
        if (!running) return
        if (key) queue.clear()
        if (!queue.offer(Frame(data, key))) {
            queue.poll()
            queue.offer(Frame(data, key))
        }
    }

    fun stop() {
        running = false
        queue.clear()
        worker?.interrupt()
        try {
            worker?.join(600)
        } catch (_: InterruptedException) {
            // Continue with cleanup.
        }
        worker = null
        releaseCodec()
    }

    private fun decodeLoop() {
        try {
            while (running) {
                drainOutput()
                val frame = queue.poll(15, TimeUnit.MILLISECONDS) ?: continue
                if (codec == null) {
                    if (codecName.isEmpty()) continue
                    configure(frame.data)
                }
                feed(frame)
                drainOutput()
            }
        } catch (e: Exception) {
            if (running) onError(e.message ?: e.javaClass.simpleName)
        } finally {
            releaseCodec()
        }
    }

    private fun configure(firstFrame: ByteArray) {
        val mime = if (codecName.equals("H265", true) || codecName.equals("HEVC", true)) {
            "video/hevc"
        } else {
            "video/avc"
        }
        val format = MediaFormat.createVideoFormat(mime, width.coerceAtLeast(16), height.coerceAtLeast(16))
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024)

        val nals = splitNalUnits(firstFrame)
        if (mime == "video/avc") {
            val sps = nals.firstOrNull { (it[startLen(it)].toInt() and 0x1F) == 7 }
            val pps = nals.firstOrNull { (it[startLen(it)].toInt() and 0x1F) == 8 }
            if (sps != null) format.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
            if (pps != null) format.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
        } else {
            val parts = nals.filter {
                val type = ((it[startLen(it)].toInt() and 0xFF) shr 1) and 0x3F
                type == 32 || type == 33 || type == 34
            }
            if (parts.isNotEmpty()) {
                val total = parts.sumOf { it.size }
                val buffer = ByteBuffer.allocate(total)
                for (part in parts) buffer.put(part)
                buffer.flip()
                format.setByteBuffer("csd-0", buffer)
            }
        }

        val decoder = MediaCodec.createDecoderByType(mime)
        decoder.configure(format, surface, null, 0)
        decoder.start()
        codec = decoder
    }

    private fun feed(frame: Frame) {
        val decoder = codec ?: return
        val inputIndex = try {
            decoder.dequeueInputBuffer(10_000)
        } catch (_: Exception) {
            return
        }
        if (inputIndex < 0) return
        val buffer = try {
            decoder.getInputBuffer(inputIndex)
        } catch (_: Exception) {
            null
        }
        if (buffer == null) return
        if (buffer.capacity() < frame.data.size) {
            // Frame too big for the input buffer: drop it.
            try {
                decoder.queueInputBuffer(inputIndex, 0, 0, 0, 0)
            } catch (_: Exception) {
                // Ignore.
            }
            return
        }
        buffer.clear()
        buffer.put(frame.data)
        val flags = if (frame.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
        try {
            decoder.queueInputBuffer(inputIndex, 0, frame.data.size, ptsUs, flags)
        } catch (_: Exception) {
            return
        }
        ptsUs += 1_000_000L / fps
    }

    private fun drainOutput() {
        val decoder = codec ?: return
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIndex = try {
                decoder.dequeueOutputBuffer(info, 0)
            } catch (e: Exception) {
                throw e
            }
            if (outIndex >= 0) {
                val render = info.size > 0
                try {
                    decoder.releaseOutputBuffer(outIndex, render)
                } catch (_: Exception) {
                    // Ignore.
                }
            } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ||
                outIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED
            ) {
                continue
            } else {
                break
            }
        }
    }

    @Synchronized
    private fun releaseCodec() {
        val decoder = codec ?: return
        codec = null
        try {
            decoder.stop()
        } catch (_: Exception) {
            // Already stopped.
        }
        try {
            decoder.release()
        } catch (_: Exception) {
            // Already released.
        }
    }

    /** Returns NAL units with their start codes. */
    private fun splitNalUnits(data: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>()
        var i = 0
        while (i + 2 < data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                val start = if (i > 0 && data[i - 1].toInt() == 0) i - 1 else i
                if (starts.isEmpty() || starts.last() != start) starts.add(start)
                i += 3
            } else {
                i++
            }
        }
        if (starts.isEmpty()) return emptyList()
        val out = ArrayList<ByteArray>()
        for (index in starts.indices) {
            val from = starts[index]
            val to = if (index + 1 < starts.size) starts[index + 1] else data.size
            if (to > from) out.add(data.copyOfRange(from, to))
        }
        return out
    }

    private fun startLen(nal: ByteArray): Int = when {
        nal.size >= 4 && nal[0].toInt() == 0 && nal[1].toInt() == 0 &&
            nal[2].toInt() == 0 && nal[3].toInt() == 1 -> 4
        nal.size >= 3 && nal[0].toInt() == 0 && nal[1].toInt() == 0 && nal[2].toInt() == 1 -> 3
        else -> 0
    }
}

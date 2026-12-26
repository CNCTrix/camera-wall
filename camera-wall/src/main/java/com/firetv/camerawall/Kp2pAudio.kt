package com.firetv.camerawall

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Plays camera sound from kp2p audio frames. The hub sends ADTS AAC or G.711 A-law/u-law
 * (usually 8 kHz mono). All decoding runs on one audio thread; frames are dropped while
 * [enabled] is false. Sound errors never stop the video stream.
 */
class Kp2pAudioPlayer {

    @Volatile
    var enabled: Boolean = false
        set(value) {
            field = value
            if (!value) queue.clear()
        }

    private data class AudioPacket(
        val codec: String,
        val sampleRate: Int,
        val channels: Int,
        val data: ByteArray
    )

    private val queue = LinkedBlockingQueue<AudioPacket>(64)

    @Volatile
    private var running = false
    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "Kp2pAudio").also { it.start() }
    }

    fun offer(codec: String, sampleRate: Int, sampleWidth: Int, channels: Int, data: ByteArray) {
        if (!enabled || !running || data.isEmpty()) return
        val rate = if (sampleRate > 0) sampleRate else 8000
        val chans = if (channels > 0) channels else 1
        val name = codec.uppercase()
        if (queue.size >= 48) queue.poll()
        queue.offer(AudioPacket(name, rate, chans, data))
    }

    fun stop() {
        running = false
        queue.clear()
        thread?.interrupt()
        thread = null
    }

    private fun loop() {
        var track: AudioTrack? = null
        var trackRate = 0
        var trackChannels = 0
        var decoder: MediaCodec? = null
        var mode = ""
        try {
            while (running) {
                val packet = try {
                    queue.poll(200, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    null
                } ?: continue
                if (!running) break
                if (!enabled) continue

                val isAdts = packet.data.size >= 7 &&
                    (packet.data[0].toInt() and 0xFF) == 0xFF &&
                    (packet.data[1].toInt() and 0xF0) == 0xF0
                val isAac = packet.codec.contains("AAC") || isAdts
                val isAlaw = packet.codec.contains("711A") || packet.codec.contains("PCMA") ||
                    packet.codec.contains("ALAW")
                val isUlaw = packet.codec.contains("711U") || packet.codec.contains("PCMU") ||
                    packet.codec.contains("MULAW")
                val want = when {
                    isAac && isAdts -> "aac"
                    isAlaw -> "alaw"
                    isUlaw -> "ulaw"
                    else -> ""
                }
                if (want.isEmpty()) continue

                if (want != mode) {
                    try {
                        decoder?.release()
                    } catch (_: Exception) {
                        // Ignore decoder release errors.
                    }
                    decoder = null
                    try {
                        track?.stop()
                        track?.release()
                    } catch (_: Exception) {
                        // Ignore track release errors.
                    }
                    track = null
                    trackRate = 0
                    trackChannels = 0
                    mode = want
                }

                if (mode == "aac") {
                    if (decoder == null) {
                        decoder = try {
                            val format = MediaFormat.createAudioFormat(
                                MediaFormat.MIMETYPE_AUDIO_AAC,
                                packet.sampleRate,
                                packet.channels
                            )
                            MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                                configure(format, null, null, 0)
                                start()
                            }
                        } catch (_: Exception) {
                            null
                        }
                        if (decoder == null) {
                            mode = ""
                            continue
                        }
                    }
                    val dec = decoder ?: continue
                    try {
                        // Feed one ADTS frame.
                        val inIndex = dec.dequeueInputBuffer(10_000)
                        if (inIndex >= 0) {
                            val inBuf = dec.getInputBuffer(inIndex)
                            if (inBuf != null) {
                                inBuf.clear()
                                inBuf.put(packet.data)
                                dec.queueInputBuffer(inIndex, 0, packet.data.size, System.nanoTime() / 1000, 0)
                            }
                        }
                        // Drain decoded PCM.
                        val info = MediaCodec.BufferInfo()
                        var guard = 0
                        while (running && enabled && guard < 8) {
                            guard++
                            val outIndex = dec.dequeueOutputBuffer(info, 5_000)
                            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                val outFormat = dec.outputFormat
                                val sr = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                val ch = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                                if (track == null || sr != trackRate || ch != trackChannels) {
                                    track?.release()
                                    track = createTrack(sr, ch)
                                    trackRate = sr
                                    trackChannels = ch
                                }
                            } else if (outIndex >= 0) {
                                if (track == null) {
                                    val sr = packet.sampleRate
                                    val ch = packet.channels
                                    track = createTrack(sr, ch)
                                    trackRate = sr
                                    trackChannels = ch
                                }
                                val outBuf = dec.getOutputBuffer(outIndex)
                                if (outBuf != null && info.size > 0) {
                                    val bytes = ByteArray(info.size)
                                    outBuf.position(info.offset)
                                    outBuf.get(bytes, 0, info.size)
                                    writePcm(track, bytes, info.size)
                                }
                                dec.releaseOutputBuffer(outIndex, false)
                                if (info.size <= 0) break
                            } else {
                                break
                            }
                        }
                    } catch (_: Exception) {
                        // Drop this frame on decoder trouble.
                    }
                } else {
                    // G.711 A-law / u-law, 8-bit companded to 16-bit PCM.
                    if (track == null) {
                        track = createTrack(8000, 1)
                        trackRate = 8000
                        trackChannels = 1
                    }
                    val pcm = ShortArray(packet.data.size)
                    if (mode == "alaw") {
                        for (i in packet.data.indices) pcm[i] = alawDecode(packet.data[i].toInt() and 0xFF)
                    } else {
                        for (i in packet.data.indices) pcm[i] = ulawDecode(packet.data[i].toInt() and 0xFF)
                    }
                    val bytes = ByteArray(pcm.size * 2)
                    for (i in pcm.indices) {
                        val v = pcm[i].toInt()
                        bytes[i * 2] = (v and 0xFF).toByte()
                        bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                    }
                    writePcm(track, bytes, bytes.size)
                }
            }
        } finally {
            try {
                decoder?.release()
            } catch (_: Exception) {
                // Ignore.
            }
            try {
                track?.stop()
                track?.release()
            } catch (_: Exception) {
                // Ignore.
            }
        }
    }

    private fun createTrack(sampleRate: Int, channels: Int): AudioTrack? {
        return try {
            val channelMask =
                if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            var minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) minBuf = 4096
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .build()
            val t = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            t.setVolume(if (enabled) 1f else 0f)
            t.play()
            t
        } catch (_: Exception) {
            null
        }
    }

    private fun writePcm(track: AudioTrack?, bytes: ByteArray, length: Int) {
        if (track == null || length <= 0) return
        if (!enabled) return
        try {
            track.setVolume(1f)
            track.write(bytes, 0, length)
        } catch (_: Exception) {
            // Drop samples when audio output is not available.
        }
    }

    private fun alawDecode(value: Int): Short {
        var a = value xor 0x55
        var t = (a and 0x0F) shl 4
        val seg = (a and 0x70) shr 4
        when (seg) {
            0 -> t += 8
            1 -> t += 0x108
            else -> {
                t += 0x108
                t = t shl (seg - 1)
            }
        }
        return (if ((a and 0x80) != 0) t else -t).toShort()
    }

    private fun ulawDecode(value: Int): Short {
        val u = value.inv() and 0xFF
        var t = ((u and 0x0F) shl 3) + 0x84
        t = t shl ((u and 0x70) shr 4)
        return (if ((u and 0x80) != 0) (0x84 - t) else (t - 0x84)).toShort()
    }
}

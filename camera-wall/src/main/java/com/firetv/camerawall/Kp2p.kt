package com.firetv.camerawall

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Random
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

enum class Kp2pStatus { OK, LOGIN_REFUSED, NOT_KP2P, ERROR }

data class Kp2pResult(val status: Kp2pStatus, val detail: String = "")

/** One kp2p camera link: kp2p://<host>[:port]/ch<N>?stream=<0 main | 1 sub> */
data class Kp2pTarget(val host: String, val port: Int, val channel: Int, val stream: Int)

object Kp2pUrls {
    fun build(host: String, channel: Int, stream: Int): String =
        "kp2p://$host/ch$channel?stream=$stream"

    fun parse(url: String): Kp2pTarget? {
        val text = url.trim()
        if (!text.startsWith("kp2p://", ignoreCase = true)) return null
        val rest = text.substring(7)
        val authority = rest.substringBefore('/').substringBefore('?')
        val host = authority.substringBefore(':').trim()
        if (host.isEmpty()) return null
        val port = authority.substringAfter(':', "").toIntOrNull()?.takeIf { it in 1..65535 } ?: 10000
        val slash = rest.indexOf('/')
        val path = if (slash >= 0) rest.substring(slash + 1).substringBefore('?') else ""
        val query = rest.substringAfter('?', "")
        val channel = Regex("ch(\\d+)").find(path)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val stream = Regex("stream=(\\d+)").find(query)?.groupValues?.get(1)?.toIntOrNull()
        return Kp2pTarget(host, port, channel.coerceAtLeast(0), if (stream == 1) 1 else 0)
    }
}

/**
 * Checks whether an EseeCloud Wi-Fi NVR hub speaks the kp2p local protocol on TCP port 10000
 * and whether the NVR user and password are accepted. No password is written to the log.
 */
internal object Kp2pConstants {
    const val PORT = 10000
    const val CMD_AUTH_REQ = 10L
    const val CMD_AUTH_RSP = 11L
    const val CMD_LIVE_REQ = 30L
    const val CMD_LIVE_RSP = 31L
    const val IOT_PING = 17L
    const val IOT_DATA = 19L
    const val IOT_OPEN_REQ = 20L
    const val IOT_OPEN_RES = 21L
    const val IOT_DATA_PRIOR = 43L
    const val API_MAGIC = 0x4b503250L
    const val MARF = 0x4652414dL
    const val NARF = 0x4652414eL
    const val IO_TIMEOUT_MS = 5000
    const val HANDSHAKE_TIMEOUT_MS = 6000
    const val NO_VIDEO_TIMEOUT_MS = 20000
    const val PING_INTERVAL_MS = 10000L

    val ARQ_OPEN = hex("d9ffcc028c38eed2d199ac6026947fae")
    val ARQ_OPEN_RES = hex("96d5390d12fcbe8f4790d932ccd849f3")
    val ARQ_PREFIX = hex("cefaeffe")
    val IOT_MAGIC = hex("abbccdde")
    val AES_KEY = "~!JUAN*&Vision-=".toByteArray(Charsets.ISO_8859_1)

    fun startsWith(data: ByteArray, prefix: ByteArray): Boolean {
        if (data.size < prefix.size) return false
        for (i in prefix.indices) if (data[i] != prefix[i]) return false
        return true
    }

    fun le32(data: ByteArray, offset: Int): Long =
        (data[offset].toLong() and 0xFF) or
            ((data[offset + 1].toLong() and 0xFF) shl 8) or
            ((data[offset + 2].toLong() and 0xFF) shl 16) or
            ((data[offset + 3].toLong() and 0xFF) shl 24)

    fun putLe32(data: ByteArray, offset: Int, value: Long) {
        data[offset] = (value and 0xFF).toByte()
        data[offset + 1] = ((value shr 8) and 0xFF).toByte()
        data[offset + 2] = ((value shr 16) and 0xFF).toByte()
        data[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }

    /** 32 zero bytes with the text at the start, encrypted with AES-128-ECB and no padding. */
    fun aesField(text: String): ByteArray {
        val plain = ByteArray(32)
        val bytes = text.toByteArray(Charsets.UTF_8)
        val count = minOf(bytes.size, 31)
        System.arraycopy(bytes, 0, plain, 0, count)
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(AES_KEY, "AES"))
        return cipher.doFinal(plain)
    }

    fun iotFrame(cmd: Long, payload: ByteArray, sid: Int): ByteArray {
        val header = ByteArray(32)
        System.arraycopy(IOT_MAGIC, 0, header, 0, 4)
        putLe32(header, 4, cmd)
        header[11] = 1
        putLe32(header, 16, sid.toLong())
        putLe32(header, 28, payload.size.toLong())
        return header + payload
    }

    fun sendIot(ws: MiniWebSocket, cmd: Long, payload: ByteArray, sid: Int) {
        val frame = iotFrame(cmd, payload, sid)
        val prefix = ByteArray(8)
        System.arraycopy(ARQ_PREFIX, 0, prefix, 0, 4)
        putLe32(prefix, 4, frame.size.toLong())
        ws.sendBinary(prefix)
        ws.sendBinary(frame)
    }

    fun apiMessage(cmd: Long, payload: ByteArray, tick: Long): ByteArray {
        val header = ByteArray(24)
        putLe32(header, 0, API_MAGIC)
        putLe32(header, 4, 1)
        putLe32(header, 8, tick)
        putLe32(header, 12, cmd)
        putLe32(header, 20, payload.size.toLong())
        return header + payload
    }

    private fun hex(text: String): ByteArray {
        val out = ByteArray(text.length / 2)
        for (i in out.indices) {
            out[i] = text.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }
}

object Kp2pProbe {

    fun check(host: String, userName: String, password: String): Kp2pResult {
        var ws: MiniWebSocket? = null
        try {
            ws = MiniWebSocket(host, Kp2pConstants.PORT)
            val sid = 1 + Random().nextInt(9999)

            // 1. ARQ open
            val open = Kp2pConstants.ARQ_OPEN.copyOf(20)
            Kp2pConstants.putLe32(open, 16, sid.toLong())
            ws.sendBinary(open)

            // 2. Wait for the ARQ open answer
            var gotOpenRes = false
            var deadline = System.currentTimeMillis() + Kp2pConstants.IO_TIMEOUT_MS
            while (!gotOpenRes) {
                val message = receive(ws, deadline)
                    ?: return Kp2pResult(Kp2pStatus.NOT_KP2P, "closed")
                if (Kp2pConstants.startsWith(message, Kp2pConstants.ARQ_PREFIX)) continue
                if (message.size >= 16 && Kp2pConstants.startsWith(message, Kp2pConstants.ARQ_OPEN_RES)) {
                    gotOpenRes = true
                } else if (!Kp2pConstants.startsWith(message, Kp2pConstants.IOT_MAGIC)) {
                    return Kp2pResult(Kp2pStatus.NOT_KP2P, "unexpected answer")
                }
            }

            // 3. Open the IOT session
            val openReq = ByteArray(8)
            openReq[0] = (sid and 0xFF).toByte()
            openReq[1] = ((sid shr 8) and 0xFF).toByte()
            Kp2pConstants.sendIot(ws, Kp2pConstants.IOT_OPEN_REQ, openReq, sid)

            var sessionOpen = false
            deadline = System.currentTimeMillis() + Kp2pConstants.IO_TIMEOUT_MS
            while (!sessionOpen) {
                val message = receive(ws, deadline)
                    ?: return Kp2pResult(Kp2pStatus.NOT_KP2P, "closed")
                if (message.size < 32 || !Kp2pConstants.startsWith(message, Kp2pConstants.IOT_MAGIC)) continue
                val cmd = Kp2pConstants.le32(message, 4)
                val ecode = Kp2pConstants.le32(message, 24)
                if (cmd == Kp2pConstants.IOT_OPEN_RES) {
                    if (ecode != 0L) return Kp2pResult(Kp2pStatus.NOT_KP2P, "session refused $ecode")
                    sessionOpen = true
                }
            }

            // 4. Login: two AES-encrypted fields (user and password), fixed firmware key
            val authPayload = Kp2pConstants.aesField(userName) + Kp2pConstants.aesField(password)
            val auth = Kp2pConstants.apiMessage(Kp2pConstants.CMD_AUTH_REQ, authPayload, 1)
            Kp2pConstants.sendIot(ws, Kp2pConstants.IOT_DATA, auth, sid)

            // 5. Read the answer
            deadline = System.currentTimeMillis() + Kp2pConstants.IO_TIMEOUT_MS
            while (true) {
                val message = receive(ws, deadline)
                    ?: return Kp2pResult(Kp2pStatus.LOGIN_REFUSED, "no answer")
                if (message.size < 32 || !Kp2pConstants.startsWith(message, Kp2pConstants.IOT_MAGIC)) continue
                val cmd = Kp2pConstants.le32(message, 4)
                if (cmd != Kp2pConstants.IOT_DATA && cmd != Kp2pConstants.IOT_DATA_PRIOR) continue
                val body = message.copyOfRange(32, message.size)
                if (body.size < 24 || Kp2pConstants.le32(body, 0) != Kp2pConstants.API_MAGIC) continue
                if (Kp2pConstants.le32(body, 12) != Kp2pConstants.CMD_AUTH_RSP) continue
                val result = Kp2pConstants.le32(body, 16)
                return if (result == 0L) {
                    Kp2pResult(Kp2pStatus.OK)
                } else {
                    Kp2pResult(Kp2pStatus.LOGIN_REFUSED, result.toString())
                }
            }
        } catch (e: Exception) {
            return Kp2pResult(Kp2pStatus.NOT_KP2P, e.message ?: "no answer")
        } finally {
            ws?.close()
        }
    }

    private fun receive(ws: MiniWebSocket, deadline: Long): ByteArray? {
        val remaining = deadline - System.currentTimeMillis()
        if (remaining <= 0) return null
        return try {
            ws.receiveBinary(remaining.toInt().coerceAtLeast(1))
        } catch (_: SocketTimeoutException) {
            null
        }
    }
}

/**
 * Live video session for one kp2p channel. Frames are raw H.264/H.265 (Annex-B), one access
 * unit per callback. The listener runs on the network thread.
 */
class Kp2pSession(
    private val host: String,
    private val port: Int,
    private val userName: String,
    private val password: String,
    private val channel: Int,
    private val stream: Int,
    private val listener: Listener
) {

    interface Listener {
        fun onStreamInfo(codec: String, width: Int, height: Int, fps: Int)
        fun onFrame(data: ByteArray, keyFrame: Boolean)
        fun onError(message: String)

        /** Camera sound: one audio frame (AAC/ADTS, G.711 A-law or G.711 u-law). */
        fun onAudio(codec: String, sampleRate: Int, sampleWidth: Int, channels: Int, data: ByteArray) = Unit
    }

    @Volatile
    private var running = false
    private var worker: Thread? = null
    private var pinger: Thread? = null
    @Volatile
    private var ws: MiniWebSocket? = null

    fun start() {
        if (running) return
        running = true
        worker = Thread({ runSession() }, "Kp2pSession").also { it.start() }
    }

    fun stop() {
        running = false
        try {
            ws?.close()
        } catch (_: Exception) {
            // Already closed.
        }
        worker?.interrupt()
        pinger?.interrupt()
        worker = null
        pinger = null
        ws = null
    }

    private fun runSession() {
        var sock: MiniWebSocket? = null
        try {
            sock = MiniWebSocket(host, port)
            ws = sock
            val sid = 1 + Random().nextInt(9999)

            val open = Kp2pConstants.ARQ_OPEN.copyOf(20)
            Kp2pConstants.putLe32(open, 16, sid.toLong())
            sock.sendBinary(open)

            var gotOpenRes = false
            val openDeadline = System.currentTimeMillis() + Kp2pConstants.HANDSHAKE_TIMEOUT_MS
            while (running && !gotOpenRes) {
                val message = receive(sock, openDeadline) ?: throw Kp2pException("handshake timeout")
                if (message.size >= 16 && Kp2pConstants.startsWith(message, Kp2pConstants.ARQ_OPEN_RES)) {
                    gotOpenRes = true
                }
            }
            if (!running) return

            val openReq = ByteArray(8)
            openReq[0] = (sid and 0xFF).toByte()
            openReq[1] = ((sid shr 8) and 0xFF).toByte()
            Kp2pConstants.sendIot(sock, Kp2pConstants.IOT_OPEN_REQ, openReq, sid)

            var tick = 0L
            var sessionOpen = false
            val sessionDeadline = System.currentTimeMillis() + Kp2pConstants.HANDSHAKE_TIMEOUT_MS
            while (running && !sessionOpen) {
                val message = receive(sock, sessionDeadline) ?: throw Kp2pException("session timeout")
                if (message.size < 32 || !Kp2pConstants.startsWith(message, Kp2pConstants.IOT_MAGIC)) continue
                val cmd = Kp2pConstants.le32(message, 4)
                val ecode = Kp2pConstants.le32(message, 24)
                if (cmd == Kp2pConstants.IOT_OPEN_RES) {
                    if (ecode != 0L) throw Kp2pException("session refused $ecode")
                    sessionOpen = true
                }
            }
            if (!running) return

            tick++
            val authPayload = Kp2pConstants.aesField(userName) + Kp2pConstants.aesField(password)
            Kp2pConstants.sendIot(
                sock,
                Kp2pConstants.IOT_DATA,
                Kp2pConstants.apiMessage(Kp2pConstants.CMD_AUTH_REQ, authPayload, tick),
                sid
            )

            var authed = false
            val authDeadline = System.currentTimeMillis() + Kp2pConstants.HANDSHAKE_TIMEOUT_MS
            while (running && !authed) {
                val message = receive(sock, authDeadline) ?: throw Kp2pException("login timeout")
                if (message.size < 32 || !Kp2pConstants.startsWith(message, Kp2pConstants.IOT_MAGIC)) continue
                val cmd = Kp2pConstants.le32(message, 4)
                if (cmd != Kp2pConstants.IOT_DATA && cmd != Kp2pConstants.IOT_DATA_PRIOR) continue
                val body = message.copyOfRange(32, message.size)
                if (body.size < 24 || Kp2pConstants.le32(body, 0) != Kp2pConstants.API_MAGIC) continue
                if (Kp2pConstants.le32(body, 12) != Kp2pConstants.CMD_AUTH_RSP) continue
                val result = Kp2pConstants.le32(body, 16)
                if (result != 0L) throw Kp2pException("login refused ($result)")
                authed = true
            }
            if (!running) return

            // Keep the session alive with a ping every 10 s.
            pinger = Thread({
                try {
                    while (running) {
                        Thread.sleep(Kp2pConstants.PING_INTERVAL_MS)
                        if (!running) break
                        Kp2pConstants.sendIot(sock, Kp2pConstants.IOT_PING, ByteArray(96), sid)
                    }
                } catch (_: Exception) {
                    // Connection ended.
                }
            }, "Kp2pPing").also { it.start() }

            // Request live video: channel (0-based), stream (0 main, 1 sub), 2.
            tick++
            val livePayload = ByteArray(12)
            Kp2pConstants.putLe32(livePayload, 0, channel.toLong())
            Kp2pConstants.putLe32(livePayload, 4, stream.toLong())
            Kp2pConstants.putLe32(livePayload, 8, 2)
            Kp2pConstants.sendIot(
                sock,
                Kp2pConstants.IOT_DATA,
                Kp2pConstants.apiMessage(Kp2pConstants.CMD_LIVE_REQ, livePayload, tick),
                sid
            )

            var first = true
            var started = false
            var fragSize = 0
            var fragGot = 0
            var fragType = 0
            var fragCodec = ""
            var fragRate = 8000
            var fragWidth = 8
            var fragChannels = 1
            var fragChunks = ArrayList<ByteArray>()
            val noVideoDeadline = System.currentTimeMillis() + Kp2pConstants.NO_VIDEO_TIMEOUT_MS

            while (running) {
                val message: ByteArray? = try {
                    sock.receiveBinary(500)
                } catch (_: SocketTimeoutException) {
                    if (!started && System.currentTimeMillis() > noVideoDeadline) {
                        throw Kp2pException("no video from the hub")
                    }
                    continue
                }
                if (message == null) {
                    if (running) throw Kp2pException("connection closed")
                    break
                }
                if (message.isEmpty() || Kp2pConstants.startsWith(message, Kp2pConstants.ARQ_PREFIX)) continue
                if (message.size < 32 || !Kp2pConstants.startsWith(message, Kp2pConstants.IOT_MAGIC)) continue
                val iotCmd = Kp2pConstants.le32(message, 4)
                if (iotCmd != Kp2pConstants.IOT_DATA && iotCmd != Kp2pConstants.IOT_DATA_PRIOR) continue
                var r = message.copyOfRange(32, message.size)
                if (r.size < 4) continue

                // Continuation of a video frame that was split across messages.
                if (fragSize > 0) {
                    val isApi = r.size >= 24 && Kp2pConstants.le32(r, 0) == Kp2pConstants.API_MAGIC &&
                        Kp2pConstants.le32(r, 20) == (r.size - 24).toLong()
                    if (!isApi) {
                        fragChunks.add(r)
                        fragGot += r.size
                        if (fragGot >= fragSize) {
                            val all = ByteArray(fragSize)
                            var offset = 0
                            for (chunk in fragChunks) {
                                val n = minOf(chunk.size, fragSize - offset)
                                if (n > 0) System.arraycopy(chunk, 0, all, offset, n)
                                offset += n
                                if (offset >= fragSize) break
                            }
                            val type = fragType
                            fragSize = 0
                            fragGot = 0
                            fragChunks = ArrayList()
                            if (type == 1 || type == 2) {
                                if (started || type == 1) {
                                    started = true
                                    listener.onFrame(all, type == 1)
                                }
                            } else if (type == 0 && started) {
                                listener.onAudio(fragCodec, fragRate, fragWidth, fragChannels, all)
                            }
                        }
                        continue
                    }
                }

                val magic = Kp2pConstants.le32(r, 0)
                if (magic == Kp2pConstants.API_MAGIC && r.size >= 24) {
                    val apiCmd = Kp2pConstants.le32(r, 12)
                    val result = Kp2pConstants.le32(r, 16)
                    if (apiCmd == Kp2pConstants.CMD_LIVE_RSP && result != 0L) {
                        throw Kp2pException("NVR busy ($result)")
                    }
                    continue
                }
                if (magic != Kp2pConstants.MARF && magic != Kp2pConstants.NARF) continue
                if (magic == Kp2pConstants.NARF) {
                    if (r.size <= 40) continue
                    r = r.copyOfRange(40, r.size)
                }
                if (r.size < 56) continue
                val headType = Kp2pConstants.le32(r, 8)
                val size = Kp2pConstants.le32(r, 12)
                if (headType != 0L || size <= 0 || size > 8_000_000L) continue
                r = r.copyOfRange(24, r.size)
                val ftype = Kp2pConstants.le32(r, 0).toInt()
                val chan = Kp2pConstants.le32(r, 4).toInt()
                if (r.size < 40) continue
                r = r.copyOfRange(8, r.size)
                val codec = String(r, 0, 8, Charsets.ISO_8859_1).trimEnd('\u0000')
                if (first && ftype != 0) {
                    first = false
                    val fps = Kp2pConstants.le32(r, 8).toInt()
                    val width = Kp2pConstants.le32(r, 12).toInt()
                    val height = Kp2pConstants.le32(r, 16).toInt()
                    if (fps == 0) throw Kp2pException("NVR busy (placeholder picture)")
                    listener.onStreamInfo(codec, width, height, fps)
                }
                if (chan != channel) continue
                if (ftype != 0 && codec != "H264" && codec != "H265") {
                    throw Kp2pException("unsupported codec $codec")
                }
                // For audio frames these fields hold sample rate, sample width and channel count.
                val infoRate = Kp2pConstants.le32(r, 8).toInt()
                val infoWidth = Kp2pConstants.le32(r, 12).toInt()
                val infoChans = Kp2pConstants.le32(r, 16).toInt()
                val data = r.copyOfRange(32, r.size)
                val frameSize = size.toInt()
                if (data.size < frameSize) {
                    fragSize = frameSize
                    fragGot = data.size
                    fragType = ftype
                    fragCodec = codec
                    fragRate = infoRate
                    fragWidth = infoWidth
                    fragChannels = infoChans
                    fragChunks = ArrayList()
                    fragChunks.add(data)
                    continue
                }
                val frameData = data.copyOfRange(0, frameSize)
                if (ftype == 1 || ftype == 2) {
                    if (started || ftype == 1) {
                        started = true
                        listener.onFrame(frameData, ftype == 1)
                    }
                } else if (ftype == 0 && started) {
                    listener.onAudio(codec, infoRate, infoWidth, infoChans, frameData)
                }
            }
        } catch (e: Exception) {
            if (running) listener.onError(e.message ?: e.javaClass.simpleName)
        } finally {
            running = false
            pinger?.interrupt()
            try {
                sock?.close()
            } catch (_: Exception) {
                // Already closed.
            }
            ws = null
        }
    }

    private fun receive(sock: MiniWebSocket, deadline: Long): ByteArray? {
        val remaining = deadline - System.currentTimeMillis()
        if (remaining <= 0) return null
        return try {
            sock.receiveBinary(remaining.toInt().coerceAtLeast(1))
        } catch (_: SocketTimeoutException) {
            null
        }
    }

    private class Kp2pException(message: String) : Exception(message)
}

/** Minimal RFC 6455 WebSocket client over a plain TCP socket. */
internal class MiniWebSocket(host: String, port: Int) {

    private val socket = Socket()
    private val input: InputStream
    private val output: OutputStream
    private val random = Random()

    init {
        socket.connect(InetSocketAddress(host, port), Kp2pConstants.IO_TIMEOUT_MS)
        socket.soTimeout = Kp2pConstants.IO_TIMEOUT_MS
        input = socket.getInputStream()
        output = socket.getOutputStream()
        handshake(host, port)
    }

    private fun handshake(host: String, port: Int) {
        val keyBytes = ByteArray(16).also { random.nextBytes(it) }
        val key = Base64.encodeToString(keyBytes, Base64.NO_WRAP)
        val request = "GET / HTTP/1.1\r\n" +
            "Host: $host:$port\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Key: $key\r\n" +
            "Sec-WebSocket-Version: 13\r\n\r\n"
        output.write(request.toByteArray(Charsets.US_ASCII))
        output.flush()

        val head = ByteArrayOutputStream()
        var matched = 0
        val end = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (matched < 4) {
            val b = input.read()
            if (b < 0) throw Kp2pSocketException("connection closed")
            head.write(b)
            if (head.size() > 4096) throw Kp2pSocketException("bad WebSocket answer")
            matched = when {
                b.toByte() == end[matched] -> matched + 1
                b.toByte() == end[0] -> 1
                else -> 0
            }
        }
        val text = head.toString("ISO-8859-1")
        if (!text.startsWith("HTTP/1.1 101") && !text.startsWith("HTTP/1.0 101")) {
            throw Kp2pSocketException("not a WebSocket service")
        }
    }

    @Synchronized
    fun sendBinary(data: ByteArray) {
        output.write(0x82)
        when {
            data.size < 126 -> output.write(0x80 or data.size)
            data.size <= 0xFFFF -> {
                output.write(0x80 or 126)
                output.write((data.size shr 8) and 0xFF)
                output.write(data.size and 0xFF)
            }
            else -> {
                output.write(0x80 or 127)
                for (shift in 56 downTo 0 step 8) {
                    output.write(((data.size.toLong() shr shift) and 0xFF).toInt())
                }
            }
        }
        val mask = ByteArray(4).also { random.nextBytes(it) }
        output.write(mask)
        val masked = ByteArray(data.size)
        for (i in data.indices) {
            masked[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
        }
        output.write(masked)
        output.flush()
    }

    /** Returns the next binary message, or null when the server closes the connection. */
    fun receiveBinary(timeoutMs: Int): ByteArray? {
        socket.soTimeout = timeoutMs
        val assembled = ByteArrayOutputStream()
        while (true) {
            val b0 = input.read()
            if (b0 < 0) return null
            val b1 = input.read()
            if (b1 < 0) return null
            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var length = (b1 and 0x7F).toLong()
            if (length == 126L) {
                length = ((input.read() shl 8) or input.read()).toLong()
            } else if (length == 127L) {
                var value = 0L
                repeat(8) { value = (value shl 8) or input.read().toLong() }
                length = value
            }
            if (length < 0 || length > 4_000_000L) throw Kp2pSocketException("bad WebSocket frame")
            val mask = if (masked) readFully(4) else null
            val payload = readFully(length.toInt())
            if (mask != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                }
            }
            when (opcode) {
                0x8 -> return null
                0x9 -> sendControl(0xA, payload)
                0xA -> Unit
                0x0, 0x2 -> {
                    assembled.write(payload)
                    if (fin) return assembled.toByteArray()
                }
                else -> Unit
            }
        }
    }

    private fun sendControl(opcode: Int, payload: ByteArray) {
        output.write(0x80 or opcode)
        output.write(0x80 or payload.size)
        val mask = ByteArray(4).also { random.nextBytes(it) }
        output.write(mask)
        val masked = ByteArray(payload.size)
        for (i in payload.indices) {
            masked[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        }
        output.write(masked)
        output.flush()
    }

    private fun readFully(size: Int): ByteArray {
        val buffer = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val count = input.read(buffer, offset, size - offset)
            if (count < 0) throw Kp2pSocketException("connection closed")
            offset += count
        }
        return buffer
    }

    fun close() {
        try {
            socket.close()
        } catch (_: Exception) {
            // Already closed.
        }
    }

    class Kp2pSocketException(message: String) : Exception(message)
}

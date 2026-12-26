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

/**
 * Checks whether an EseeCloud Wi-Fi NVR hub speaks the kp2p local protocol on TCP port 10000
 * and whether the NVR user and password are accepted.
 *
 * This is a small WebSocket client with just the parts kp2p needs: the handshake, binary frames
 * and the login exchange. It does not open a video stream yet. No password is written to the log.
 */
object Kp2pProbe {

    private const val PORT = 10000

    private const val CMD_AUTH_REQ = 10L
    private const val CMD_AUTH_RSP = 11L
    private const val IOT_OPEN_REQ = 20L
    private const val IOT_OPEN_RES = 21L
    private const val IOT_DATA = 19L
    private const val IOT_DATA_PRIOR = 43L
    private const val API_MAGIC = 0x4b503250L
    private const val IO_TIMEOUT_MS = 5000

    private val ARQ_OPEN = hex("d9ffcc028c38eed2d199ac6026947fae")
    private val ARQ_OPEN_RES = hex("96d5390d12fcbe8f4790d932ccd849f3")
    private val ARQ_PREFIX = hex("cefaeffe")
    private val IOT_MAGIC = hex("abbccdde")
    private val AES_KEY = "~!JUAN*&Vision-=".toByteArray(Charsets.ISO_8859_1)

    fun check(host: String, userName: String, password: String): Kp2pResult {
        var ws: MiniWebSocket? = null
        try {
            ws = MiniWebSocket(host, PORT)
            val sid = 1 + Random().nextInt(9999)

            // 1. ARQ open
            val open = ARQ_OPEN.copyOf(20)
            putLe32(open, 16, sid.toLong())
            ws.sendBinary(open)

            // 2. Wait for the ARQ open answer
            var gotOpenRes = false
            var deadline = System.currentTimeMillis() + IO_TIMEOUT_MS
            while (!gotOpenRes) {
                val message = receive(ws, deadline) ?: return Kp2pResult(Kp2pStatus.NOT_KP2P, "closed")
                if (startsWith(message, ARQ_PREFIX)) continue
                if (message.size >= 16 && startsWith(message, ARQ_OPEN_RES)) {
                    gotOpenRes = true
                } else if (!startsWith(message, IOT_MAGIC)) {
                    return Kp2pResult(Kp2pStatus.NOT_KP2P, "unexpected answer")
                }
            }

            // 3. Open the IOT session
            val openReq = ByteArray(8)
            openReq[0] = (sid and 0xFF).toByte()
            openReq[1] = ((sid shr 8) and 0xFF).toByte()
            sendIot(ws, IOT_OPEN_REQ, openReq, sid, tick = 0)

            var tick = 0L
            deadline = System.currentTimeMillis() + IO_TIMEOUT_MS
            var sessionOpen = false
            while (!sessionOpen) {
                val message = receive(ws, deadline) ?: return Kp2pResult(Kp2pStatus.NOT_KP2P, "closed")
                if (message.size < 32 || !startsWith(message, IOT_MAGIC)) continue
                val cmd = le32(message, 4)
                val ecode = le32(message, 24)
                if (cmd == IOT_OPEN_RES) {
                    if (ecode != 0L) return Kp2pResult(Kp2pStatus.NOT_KP2P, "session refused $ecode")
                    sessionOpen = true
                }
            }

            // 4. Login: two AES-encrypted fields (user and password), fixed firmware key
            val authPayload = aesField(userName) + aesField(password)
            tick++
            val auth = apiMessage(CMD_AUTH_REQ, authPayload, tick)
            sendIot(ws, IOT_DATA, auth, sid, tick)

            // 5. Read the answer
            deadline = System.currentTimeMillis() + IO_TIMEOUT_MS
            while (true) {
                val message = receive(ws, deadline) ?: return Kp2pResult(Kp2pStatus.LOGIN_REFUSED, "no answer")
                if (message.size < 32 || !startsWith(message, IOT_MAGIC)) continue
                val cmd = le32(message, 4)
                if (cmd != IOT_DATA && cmd != IOT_DATA_PRIOR) continue
                val body = message.copyOfRange(32, message.size)
                if (body.size < 24 || le32(body, 0) != API_MAGIC) continue
                if (le32(body, 12) != CMD_AUTH_RSP) continue
                val result = le32(body, 16)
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

    private fun sendIot(ws: MiniWebSocket, cmd: Long, payload: ByteArray, sid: Int, tick: Long) {
        val header = ByteArray(32)
        System.arraycopy(IOT_MAGIC, 0, header, 0, 4)
        putLe32(header, 4, cmd)
        header[11] = 1
        putLe32(header, 16, sid.toLong())
        putLe32(header, 28, payload.size.toLong())
        val frame = header + payload
        val prefix = ByteArray(8)
        System.arraycopy(ARQ_PREFIX, 0, prefix, 0, 4)
        putLe32(prefix, 4, frame.size.toLong())
        ws.sendBinary(prefix)
        ws.sendBinary(frame)
    }

    private fun apiMessage(cmd: Long, payload: ByteArray, tick: Long): ByteArray {
        val header = ByteArray(24)
        putLe32(header, 0, API_MAGIC)
        putLe32(header, 4, 1)
        putLe32(header, 8, tick)
        putLe32(header, 12, cmd)
        putLe32(header, 20, payload.size.toLong())
        return header + payload
    }

    /** 32 zero bytes with the text at the start, encrypted with AES-128-ECB and no padding. */
    private fun aesField(text: String): ByteArray {
        val plain = ByteArray(32)
        val bytes = text.toByteArray(Charsets.UTF_8)
        val count = minOf(bytes.size, 31)
        System.arraycopy(bytes, 0, plain, 0, count)
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(AES_KEY, "AES"))
        return cipher.doFinal(plain)
    }

    private fun startsWith(data: ByteArray, prefix: ByteArray): Boolean {
        if (data.size < prefix.size) return false
        for (i in prefix.indices) if (data[i] != prefix[i]) return false
        return true
    }

    private fun le32(data: ByteArray, offset: Int): Long =
        (data[offset].toLong() and 0xFF) or
            ((data[offset + 1].toLong() and 0xFF) shl 8) or
            ((data[offset + 2].toLong() and 0xFF) shl 16) or
            ((data[offset + 3].toLong() and 0xFF) shl 24)

    private fun putLe32(data: ByteArray, offset: Int, value: Long) {
        data[offset] = (value and 0xFF).toByte()
        data[offset + 1] = ((value shr 8) and 0xFF).toByte()
        data[offset + 2] = ((value shr 16) and 0xFF).toByte()
        data[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }

    private fun hex(text: String): ByteArray {
        val out = ByteArray(text.length / 2)
        for (i in out.indices) {
            out[i] = text.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    /** Minimal RFC 6455 WebSocket client over a plain TCP socket. */
    private class MiniWebSocket(host: String, port: Int) {

        private val socket = Socket()
        private val input: InputStream
        private val output: OutputStream
        private val random = Random()

        init {
            socket.connect(InetSocketAddress(host, port), IO_TIMEOUT_MS)
            socket.soTimeout = IO_TIMEOUT_MS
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
                if (b < 0) throw Kp2pException("connection closed")
                head.write(b)
                if (head.size() > 4096) throw Kp2pException("bad WebSocket answer")
                matched = if (b.toByte() == end[matched]) matched + 1 else if (b.toByte() == end[0]) 1 else 0
            }
            val text = head.toString("ISO-8859-1")
            if (!text.startsWith("HTTP/1.1 101") && !text.startsWith("HTTP/1.0 101")) {
                throw Kp2pException("not a WebSocket service")
            }
        }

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
                if (length < 0 || length > 4_000_000L) throw Kp2pException("bad WebSocket frame")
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
                if (count < 0) throw Kp2pException("connection closed")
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
    }

    private class Kp2pException(message: String) : Exception(message)
}

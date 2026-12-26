package com.firetv.camerawall

import org.json.JSONObject
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.security.MessageDigest

/** One EseeCloud / XMEye (Xiongmai) recorder found on the local network. */
data class FoundNvr(val host: String, val port: Int, val name: String, val channels: Int)

/** A problem while talking to the NVR. The message is shown to the user in Settings. */
open class NvrException(message: String) : Exception(message)

/** The NVR answered on the right port, but refused the login (for example code 203). */
class NvrLoginException(message: String) : NvrException(message)

/**
 * Talks to EseeCloud / XMEye (Xiongmai) NVRs on the local network.
 *
 *  - Discovery: UDP broadcast on port 34569, message id 1530, reply 1531.
 *  - Login: TCP port 34567, message id 1000, MD5 "Sofia" password hash, reply 1001.
 *  - Channel names: message id 1048 (1046 on older firmware).
 *
 * The cloud account for the EseeCloud app is not used. The NVR checks its own device user
 * and password. No password or hash is written to the log.
 */
object NvrLocator {

    private const val DISCOVERY_PORT = 34569
    private const val DISCOVERY_MSG_ID = 1530
    private const val DISCOVERY_REPLY_ID = 1531
    private const val DEFAULT_DVRIP_PORT = 34567

    /** Ports that NVRs and cameras often use for local control, web, RTSP and P2P. */
    val COMMON_PORTS = intArrayOf(34567, 34568, 554, 8554, 10554, 80, 8000, 8080, 8899, 5000, 10000)

    /** Ports that may speak the XMeye DVRIP control protocol. */
    val DVRIP_PORTS = intArrayOf(34567, 34568, 8000, 8080, 80, 8899, 5000, 10000)

    /** RTSP ports in the order the app prefers them. */
    val RTSP_PORTS = intArrayOf(554, 8554, 10554, 1554)

    /** Quick check of which TCP ports on [host] accept a connection. */
    fun openPorts(host: String): List<Int> {
        val open = ArrayList<Int>()
        for (port in COMMON_PORTS) {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), PORT_PROBE_TIMEOUT_MS)
                    open.add(port)
                }
            } catch (_: Exception) {
                // Closed or filtered.
            }
        }
        return open
    }

    /** Picks the RTSP port to put in the camera links. Defaults to 554. */
    fun pickRtspPort(openPorts: List<Int>): Int =
        RTSP_PORTS.firstOrNull { it in openPorts } ?: 554

    /** Finds recorders on the same network. Waits [timeoutMs] for replies. */
    fun findNvrs(timeoutMs: Long = 3000): List<FoundNvr> {
        val found = LinkedHashMap<String, FoundNvr>()
        val socket = openDiscoverySocket() ?: return emptyList()
        try {
            socket.broadcast = true
            socket.soTimeout = 400
            val probe = buildProbe()
            for (target in broadcastAddresses()) {
                try {
                    socket.send(DatagramPacket(probe, probe.size, target, DISCOVERY_PORT))
                } catch (_: Exception) {
                    // Try the other addresses.
                }
            }
            val deadline = System.currentTimeMillis() + timeoutMs
            val buffer = ByteArray(8192)
            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: Exception) {
                    break
                }
                val nvr = parseDiscoveryReply(packet.data, packet.length, packet.address?.hostAddress)
                    ?: continue
                val key = "${nvr.host}:${nvr.port}"
                if (!found.containsKey(key)) found[key] = nvr
            }
        } finally {
            socket.close()
        }
        return found.values.toList()
    }

    /** Builds an RTSP link in the XMeye format. The channel number starts at 1. */
    fun rtspUrl(
        host: String,
        rtspPort: Int,
        userName: String,
        password: String,
        channel: Int
    ): String {
        val encodedUser = URLEncoder.encode(userName, "UTF-8").replace("+", "%20")
        // XMeye RTSP links take the 8-character Sofia hash in place of the password.
        val encodedPass = sofiaHash(password)
        return "rtsp://$host:$rtspPort/user=$encodedUser&password=$encodedPass" +
            "&channel=$channel&stream=0.sdp?real_stream"
    }

    /** The Xiongmai "Sofia" password hash: MD5, then pairs of bytes folded to 8 characters. */
    fun sofiaHash(password: String): String {
        val chars = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
        val digest = MessageDigest.getInstance("MD5").digest(password.toByteArray(Charsets.UTF_8))
        val out = StringBuilder(8)
        var i = 0
        while (i + 1 < digest.size) {
            val index = ((digest[i].toInt() and 0xFF) + (digest[i + 1].toInt() and 0xFF)) % 62
            out.append(chars[index])
            i += 2
        }
        return out.toString()
    }

    private fun openDiscoverySocket(): DatagramSocket? {
        return try {
            val s = DatagramSocket(null)
            s.reuseAddress = true
            s.bind(InetSocketAddress(DISCOVERY_PORT))
            s
        } catch (_: Exception) {
            try {
                DatagramSocket()
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun broadcastAddresses(): List<InetAddress> {
        val list = ArrayList<InetAddress>()
        try {
            list.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
            // No global broadcast address.
        }
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            if (interfaces != null) {
                for (nif in interfaces) {
                    if (!nif.isUp) continue
                    for (address in nif.interfaceAddresses) {
                        val broadcast = address.broadcast ?: continue
                        if (!list.contains(broadcast)) list.add(broadcast)
                    }
                }
            }
        } catch (_: Exception) {
            // Use the addresses that are already in the list.
        }
        return list
    }

    private fun buildProbe(): ByteArray {
        val probe = ByteArray(20)
        probe[0] = 0xFF.toByte()
        putLe16(probe, 14, DISCOVERY_MSG_ID)
        return probe
    }

    private fun parseDiscoveryReply(data: ByteArray, length: Int, sourceHost: String?): FoundNvr? {
        if (length < 20 || data[0] != 0xFF.toByte()) return null
        if (le16(data, 14) != DISCOVERY_REPLY_ID) return null
        val payloadLength = le32(data, 16).toInt()
        if (payloadLength <= 0 || 20 + payloadLength > length) return null
        return try {
            val text = String(data, 20, payloadLength, Charsets.UTF_8)
                .trimEnd('\u0000', '\n', '\r')
            val info = JSONObject(text).optJSONObject("NetWork.NetCommon") ?: return null
            val host = sourceHost?.takeIf { it.isNotBlank() }
                ?: hostFromHex(info.optString("HostIP"))
            if (host.isNullOrBlank()) return null
            val port = info.optString("TCPPort").trim().toIntOrNull()
                ?.takeIf { it in 1..65535 } ?: DEFAULT_DVRIP_PORT
            val name = info.optString("HostName").trim().ifEmpty { "NVR" }
            val channels = info.optString("ChannelNum").trim().toIntOrNull() ?: 0
            FoundNvr(host, port, name, channels)
        } catch (_: Exception) {
            null
        }
    }

    private fun hostFromHex(hex: String): String? {
        val value = hex.trim().removePrefix("0x").removePrefix("0X").toLongOrNull(16) ?: return null
        val b0 = (value and 0xFF).toInt()
        val b1 = ((value shr 8) and 0xFF).toInt()
        val b2 = ((value shr 16) and 0xFF).toInt()
        val b3 = ((value shr 24) and 0xFF).toInt()
        return "$b0.$b1.$b2.$b3"
    }

    private const val PORT_PROBE_TIMEOUT_MS = 350

    internal fun le16(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

    internal fun le32(data: ByteArray, offset: Int): Long =
        (data[offset].toLong() and 0xFF) or
            ((data[offset + 1].toLong() and 0xFF) shl 8) or
            ((data[offset + 2].toLong() and 0xFF) shl 16) or
            ((data[offset + 3].toLong() and 0xFF) shl 24)

    internal fun putLe16(data: ByteArray, offset: Int, value: Int) {
        data[offset] = (value and 0xFF).toByte()
        data[offset + 1] = ((value shr 8) and 0xFF).toByte()
    }

    internal fun putLe32(data: ByteArray, offset: Int, value: Long) {
        data[offset] = (value and 0xFF).toByte()
        data[offset + 1] = ((value shr 8) and 0xFF).toByte()
        data[offset + 2] = ((value shr 16) and 0xFF).toByte()
        data[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }
}

/** Small DVRIP ("Sofia") client: login and channel names only. */
class DvripClient(private val host: String, private val port: Int) : Closeable {

    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private var session = 0L
    private var sequence = 0

    var channelCount = 0
        private set

    /** Logs in with the device user and password. Throws [NvrException] on a refusal. */
    fun login(userName: String, password: String) {
        val sock = Socket()
        try {
            sock.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            sock.soTimeout = READ_TIMEOUT_MS
        } catch (e: Exception) {
            try {
                sock.close()
            } catch (_: Exception) {
                // Already closed.
            }
            throw NvrException("Cannot connect to the NVR on port $port.")
        }
        socket = sock
        input = sock.getInputStream()
        output = sock.getOutputStream()

        val payload = JSONObject()
            .put("EncryptType", "MD5")
            .put("LoginType", "DVRIP-Web")
            .put("PassWord", NvrLocator.sofiaHash(password))
            .put("UserName", userName)
        val reply = request(MSG_LOGIN, payload)
        val ret = reply.optInt("Ret", -1)
        if (ret != 100 && ret != 515) throw NvrLoginException(loginError(ret))
        val sessionText = reply.optString("SessionID").trim()
        session = sessionText.removePrefix("0x").removePrefix("0X").toLongOrNull(16) ?: 0L
        channelCount = reply.optString("ChannelNum").trim().toIntOrNull() ?: 0
    }

    /**
     * Reads the channel names. Returns an empty list if the firmware does not answer the
     * ChannelTitle request; the caller can then use [channelCount] instead.
     */
    fun channelTitles(): List<String> {
        val ids = intArrayOf(1048, 1046)
        for ((index, msgId) in ids.withIndex()) {
            val reply = try {
                val payload = JSONObject()
                    .put("Name", "ChannelTitle")
                    .put("SessionID", "0x%08X".format(session))
                request(msgId, payload)
            } catch (_: Exception) {
                if (index == ids.lastIndex) return emptyList()
                continue
            }
            if (reply.optInt("Ret", -1) != 100) continue
            val array = reply.optJSONArray("ChannelTitle") ?: continue
            val titles = ArrayList<String>()
            for (i in 0 until array.length()) {
                titles.add(array.optString(i).trim())
            }
            return titles
        }
        return emptyList()
    }

    override fun close() {
        try {
            socket?.close()
        } catch (_: Exception) {
            // Already closed.
        }
        socket = null
        input = null
        output = null
    }

    private fun request(msgId: Int, payload: JSONObject): JSONObject {
        val out = output ?: throw NvrException("Not connected to the NVR.")
        val body = (payload.toString() + "\n\u0000").toByteArray(Charsets.UTF_8)
        val header = ByteArray(20)
        header[0] = 0xFF.toByte()
        NvrLocator.putLe32(header, 4, session)
        NvrLocator.putLe32(header, 8, sequence.toLong())
        sequence++
        NvrLocator.putLe16(header, 14, msgId)
        NvrLocator.putLe32(header, 16, body.size.toLong())
        try {
            out.write(header)
            out.write(body)
            out.flush()
        } catch (_: Exception) {
            throw NvrException("The NVR closed the connection.")
        }

        val expected = msgId + 1
        val deadline = System.currentTimeMillis() + READ_TIMEOUT_MS
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) throw NvrException("The NVR did not answer.")
            try {
                socket?.soTimeout = remaining.toInt().coerceAtLeast(1)
            } catch (_: Exception) {
                // Keep the current timeout.
            }
            val head = readFully(20) ?: throw NvrException("The NVR did not answer.")
            if (head[0] != 0xFF.toByte()) continue
            val replyId = NvrLocator.le16(head, 14)
            val length = NvrLocator.le32(head, 16)
            if (length < 0 || length > MAX_REPLY_SIZE) throw NvrException("Bad reply from the NVR.")
            val data = if (length > 0) {
                readFully(length.toInt()) ?: throw NvrException("The NVR closed the connection.")
            } else {
                ByteArray(0)
            }
            if (replyId != expected && replyId != msgId) continue
            val text = String(data, Charsets.UTF_8).trimEnd('\u0000', '\n', '\r')
            return try {
                JSONObject(text)
            } catch (_: Exception) {
                JSONObject()
            }
        }
    }

    private fun readFully(size: Int): ByteArray? {
        val inp = input ?: return null
        val buffer = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val count = try {
                inp.read(buffer, offset, size - offset)
            } catch (_: SocketTimeoutException) {
                return null
            } catch (_: Exception) {
                return null
            }
            if (count < 0) return null
            offset += count
        }
        return buffer
    }

    private fun loginError(ret: Int): String = when (ret) {
        203 -> "Wrong NVR user or password (code 203)."
        107 -> "The NVR denied access for this user (code 107)."
        102 -> "The NVR does not support this login (code 102)."
        124 -> "This NVR needs an encrypted login (code 124). Use the manual camera list."
        else -> "The NVR refused the login (code $ret)."
    }

    companion object {
        const val DEFAULT_PORT = 34567
        private const val MSG_LOGIN = 1000
        private const val CONNECT_TIMEOUT_MS = 5000
        private const val READ_TIMEOUT_MS = 5000
        private const val MAX_REPLY_SIZE = 1_000_000L
        const val MAX_CHANNELS = 64
    }
}

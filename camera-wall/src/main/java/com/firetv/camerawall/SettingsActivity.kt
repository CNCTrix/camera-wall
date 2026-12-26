package com.firetv.camerawall

import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.Executors

/** Settings screen: grid size, stream type, camera list, and a connection test. */
class SettingsActivity : AppCompatActivity() {

    private lateinit var store: SettingsStore
    private lateinit var gridGroup: RadioGroup
    private lateinit var streamGroup: RadioGroup
    private lateinit var feedsEdit: EditText
    private lateinit var nvrHostEdit: EditText
    private lateinit var nvrUserEdit: EditText
    private lateinit var nvrPasswordEdit: EditText
    private lateinit var nvrChannelsEdit: EditText
    private lateinit var statusText: TextView
    private var scanning = false

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    companion object {
        /** kp2p stream number: 0 = main (HD), 1 = sub (SD, lower bandwidth). */
        private const val KP2P_SUB_STREAM = 1
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SettingsStore(this)
        setContentView(R.layout.activity_settings)

        gridGroup = findViewById(R.id.gridGroup)
        streamGroup = findViewById(R.id.streamGroup)
        feedsEdit = findViewById(R.id.feedsEdit)
        nvrHostEdit = findViewById(R.id.nvrHostEdit)
        nvrUserEdit = findViewById(R.id.nvrUserEdit)
        nvrPasswordEdit = findViewById(R.id.nvrPasswordEdit)
        nvrChannelsEdit = findViewById(R.id.nvrChannelsEdit)
        statusText = findViewById(R.id.statusText)

        val gridIds = mapOf(
            1 to R.id.grid1,
            2 to R.id.grid2,
            4 to R.id.grid4,
            6 to R.id.grid6
        )
        val checkedGridId = gridIds[store.gridSize] ?: R.id.grid4
        gridGroup.check(checkedGridId)
        if (store.streamType == StreamType.RTSP) {
            streamGroup.check(R.id.streamRtsp)
        } else {
            streamGroup.check(R.id.streamHls)
        }
        feedsEdit.setText(store.feedsText)
        nvrHostEdit.setText(store.nvrHost)
        nvrUserEdit.setText(store.nvrUser)
        nvrPasswordEdit.setText(store.nvrPassword)
        nvrChannelsEdit.setText(store.nvrChannels.toString())

        findViewById<View>(R.id.btnSave).setOnClickListener { save() }
        findViewById<View>(R.id.btnTest).setOnClickListener { testConnection() }
        findViewById<View>(R.id.btnFindNvr).setOnClickListener { findNvr() }

        gridGroup.findViewById<RadioButton>(checkedGridId)?.requestFocus()
    }

    override fun onDestroy() {
        super.onDestroy()
        executor.shutdownNow()
    }

    private fun selectedGridSize(): Int = when (gridGroup.checkedRadioButtonId) {
        R.id.grid1 -> 1
        R.id.grid2 -> 2
        R.id.grid4 -> 4
        R.id.grid6 -> 6
        else -> SettingsStore.DEFAULT_GRID_SIZE
    }

    private fun selectedStreamType(): StreamType =
        if (streamGroup.checkedRadioButtonId == R.id.streamRtsp) StreamType.RTSP else StreamType.HLS

    private fun save() {
        val text = feedsEdit.text.toString().trim()
        val feeds = SettingsStore.parseFeeds(text)

        if (text.isNotEmpty() && feeds.isEmpty() && !text.startsWith("[")) {
            showStatus(getString(R.string.bad_feeds), isError = true)
            return
        }
        val bad = feeds.firstOrNull { !SettingsStore.isSupportedUrl(it.url) }
        if (bad != null) {
            showStatus(getString(R.string.bad_url, bad.url), isError = true)
            return
        }

        val channelText = nvrChannelsEdit.text.toString().trim()
        val channels = if (channelText.isEmpty()) {
            SettingsStore.DEFAULT_NVR_CHANNELS
        } else {
            channelText.toIntOrNull() ?: -1
        }
        if (channels !in 1..SettingsStore.MAX_NVR_CHANNELS) {
            showStatus(getString(R.string.nvr_bad_channels), isError = true)
            return
        }

        store.save(
            selectedGridSize(),
            selectedStreamType(),
            text,
            cleanHost(nvrHostEdit.text.toString()) ?: nvrHostEdit.text.toString().trim(),
            channels,
            nvrUserEdit.text.toString().trim().ifEmpty { SettingsStore.DEFAULT_NVR_USER },
            nvrPasswordEdit.text.toString()
        )
        Toast.makeText(this, R.string.saved, Toast.LENGTH_SHORT).show()
        finish()
    }

    /** Finds the NVR on the local network, logs in with the device account and fills the list. */
    private fun findNvr() {
        if (scanning) return
        scanning = true
        val user = nvrUserEdit.text.toString().trim().ifEmpty { SettingsStore.DEFAULT_NVR_USER }
        val password = nvrPasswordEdit.text.toString()
        val hostText = nvrHostEdit.text.toString().trim()
        val host = if (hostText.isEmpty()) null else cleanHost(hostText)
        val channelText = nvrChannelsEdit.text.toString().trim()
        val channelLimit = when {
            channelText.isEmpty() -> SettingsStore.DEFAULT_NVR_CHANNELS
            else -> channelText.toIntOrNull() ?: -1
        }
        val badChannels = channelLimit !in 1..SettingsStore.MAX_NVR_CHANNELS
        val hadFeeds = feedsEdit.text.toString().trim().isNotEmpty()
        showStatus(getString(R.string.nvr_searching), isError = false)

        executor.execute {
            var ok = false
            var feeds: List<CameraFeed>? = null
            var message = ""
            try {
                if (badChannels) {
                    message = getString(R.string.nvr_bad_channels)
                } else if (hostText.isNotEmpty() && host == null) {
                    message = getString(R.string.nvr_bad_host, hostText)
                } else {
                    // Use the entered address when present; otherwise search the local network.
                    val found = if (host != null) {
                        listOf(FoundNvr(host, DvripClient.DEFAULT_PORT, "NVR", 0))
                    } else {
                        NvrLocator.findNvrs(3000)
                    }
                    if (found.isEmpty()) {
                        message = getString(R.string.nvr_not_found)
                    } else {
                        var nvr: FoundNvr? = null
                        var titles: List<String> = emptyList()
                        var authError: String? = null
                        var openPorts: List<Int> = emptyList()
                        for (candidate in found) {
                            val hostOpen = NvrLocator.openPorts(candidate.host)
                            if (hostOpen.isNotEmpty()) openPorts = hostOpen
                            // Try the known port first, then every open port that may speak DVRIP.
                            val tryPorts = ArrayList<Int>()
                            if (hostOpen.isEmpty() || candidate.port in hostOpen) tryPorts.add(candidate.port)
                            for (port in NvrLocator.DVRIP_PORTS) {
                                if (port in hostOpen && port !in tryPorts) tryPorts.add(port)
                            }
                            for (port in tryPorts) {
                                val client = DvripClient(candidate.host, port)
                                try {
                                    client.login(user, password)
                                    titles = client.channelTitles()
                                    nvr = candidate.copy(port = port)
                                    break
                                } catch (e: NvrLoginException) {
                                    // The NVR answered on this port and refused the user or password.
                                    authError = e.message
                                    break
                                } catch (_: NvrException) {
                                    // Not the control service. Try the next port.
                                } catch (_: Exception) {
                                    // Not the control service. Try the next port.
                                } finally {
                                    client.close()
                                }
                            }
                            if (nvr != null || authError != null) break
                        }
                        val device = nvr
                        if (device == null) {
                            val base = if (authError != null) {
                                getString(R.string.nvr_login_failed, authError)
                            } else {
                                getString(R.string.nvr_no_service)
                            }
                            val portsLine = if (openPorts.isEmpty()) {
                                getString(R.string.nvr_ports_none, found.first().host)
                            } else {
                                getString(
                                    R.string.nvr_ports_open,
                                    found.first().host,
                                    openPorts.joinToString(", ")
                                )
                            }
                            var kp2pLine = ""
                            var kp2pOk = false
                            if (10000 in openPorts) {
                                val kp2p = Kp2pProbe.check(found.first().host, user, password)
                                when (kp2p.status) {
                                    Kp2pStatus.OK -> {
                                        kp2pOk = true
                                        kp2pLine = getString(R.string.kp2p_ok)
                                    }
                                    Kp2pStatus.LOGIN_REFUSED ->
                                        kp2pLine = getString(R.string.kp2p_refused, kp2p.detail)
                                    else -> kp2pLine = getString(R.string.kp2p_not, kp2p.detail)
                                }
                            }
                            if (kp2pOk) {
                                // Add kp2p camera links: channels start at 0, sub stream (1) for the grid.
                                val hub = found.first().host
                                val count = channelLimit
                                feeds = (1..count).map { number ->
                                    CameraFeed(
                                        "Camera $number",
                                        Kp2pUrls.build(hub, number - 1, KP2P_SUB_STREAM)
                                    )
                                }
                                ok = true
                                val baseOk = getString(R.string.kp2p_found, hub, count)
                                message = if (hadFeeds) {
                                    baseOk + "\n" + getString(R.string.nvr_replaced)
                                } else {
                                    baseOk
                                }
                            } else {
                                message = buildString {
                                    append(base)
                                    append("\n")
                                    append(portsLine)
                                    if (kp2pLine.isNotEmpty()) {
                                        append("\n")
                                        append(kp2pLine)
                                    }
                                }
                            }
                        } else {
                            val rtspPort = NvrLocator.pickRtspPort(openPorts)
                            val count = when {
                                titles.isNotEmpty() -> titles.size
                                device.channels > 0 -> device.channels
                                else -> 1
                            }.coerceIn(1, channelLimit)
                            feeds = (1..count).map { channel ->
                                val rawName = titles.getOrNull(channel - 1)?.trim().orEmpty()
                                val name = rawName.ifEmpty { "Camera $channel" }
                                    .replace("|", "-")
                                    .replace("\n", " ")
                                    .replace("\r", " ")
                                CameraFeed(
                                    name,
                                    NvrLocator.rtspUrl(device.host, rtspPort, user, password, channel)
                                )
                            }
                            ok = true
                            val base = getString(R.string.nvr_found, device.host, count)
                            message = if (hadFeeds) base + "\n" + getString(R.string.nvr_replaced) else base
                        }
                    }
                }
            } catch (e: Exception) {
                message = getString(
                    R.string.nvr_login_failed,
                    e.message ?: getString(R.string.nvr_unknown_error)
                )
            }
            mainHandler.post {
                scanning = false
                if (isFinishing || isDestroyed) return@post
                val list = feeds
                if (list != null) {
                    feedsEdit.setText(list.joinToString("\n") { "${it.name} | ${it.url}" })
                }
                showStatus(message, isError = !ok)
            }
        }
    }

    /** Removes a scheme, path or port from the NVR address. Returns null when it looks invalid. */
    private fun cleanHost(text: String): String? {
        val cleaned = text.trim()
            .removePrefix("rtsp://")
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore('/')
            .substringBefore(':')
            .trim()
        if (cleaned.isEmpty()) return null
        if (!cleaned.all { it.isLetterOrDigit() || it == '.' || it == '-' }) return null
        return cleaned
    }

    private fun testConnection() {
        val text = feedsEdit.text.toString().trim()
        val feeds = SettingsStore.parseFeeds(text)
        if (feeds.isEmpty()) {
            showStatus(getString(R.string.no_cameras_to_test), isError = false)
            return
        }
        showStatus(getString(R.string.testing), isError = false)

        executor.execute {
            var allOk = true
            val lines = feeds.map { feed ->
                val (result, ok) = when {
                    feed.url.startsWith("kp2p://", ignoreCase = true) -> testKp2p(feed.url)
                    isRtsp(feed.url) -> testRtsp(feed.url)
                    else -> testHttp(feed.url)
                }
                if (!ok) allOk = false
                getString(R.string.test_result_line, feed.name, result)
            }
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                showStatus(lines.joinToString("\n"), isError = !allOk)
            }
        }
    }

    private fun isRtsp(url: String): Boolean {
        val lower = url.lowercase()
        return lower.startsWith("rtsp://") || lower.startsWith("rtsps://")
    }

    private fun testHttp(url: String): Pair<String, Boolean> {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "CameraWall/1.0")
            }
            val code = connection.responseCode
            if (code in 200..299) {
                "OK (HTTP $code)" to true
            } else {
                "Error: HTTP $code" to false
            }
        } catch (e: Exception) {
            "Error: ${e.javaClass.simpleName}: ${e.message ?: "failed"}" to false
        } finally {
            connection?.disconnect()
        }
    }

    private fun testKp2p(url: String): Pair<String, Boolean> {
        val target = Kp2pUrls.parse(url) ?: return "Error: bad kp2p link" to false
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(target.host, target.port), 4000)
            }
            "OK (kp2p port ${target.port} reachable)" to true
        } catch (e: Exception) {
            "Error: ${e.javaClass.simpleName}: ${e.message ?: "failed"}" to false
        }
    }

    private fun testRtsp(url: String): Pair<String, Boolean> {
        val uri = Uri.parse(url)
        val host = uri.host
        if (host.isNullOrEmpty()) return "Error: no host in URL" to false
        val port = if (uri.port > 0) uri.port else 554
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 6000)
            }
            "OK (RTSP port $port reachable)" to true
        } catch (e: Exception) {
            "Error: ${e.javaClass.simpleName}: ${e.message ?: "failed"}" to false
        }
    }

    private fun showStatus(text: String, isError: Boolean) {
        statusText.text = text
        statusText.setTextColor(
            ContextCompat.getColor(this, if (isError) R.color.error else R.color.ok)
        )
        statusText.visibility = View.VISIBLE
    }
}

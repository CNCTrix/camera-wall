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
    private lateinit var statusText: TextView

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SettingsStore(this)
        setContentView(R.layout.activity_settings)

        gridGroup = findViewById(R.id.gridGroup)
        streamGroup = findViewById(R.id.streamGroup)
        feedsEdit = findViewById(R.id.feedsEdit)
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

        findViewById<View>(R.id.btnSave).setOnClickListener { save() }
        findViewById<View>(R.id.btnTest).setOnClickListener { testConnection() }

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

        store.save(selectedGridSize(), selectedStreamType(), text)
        Toast.makeText(this, R.string.saved, Toast.LENGTH_SHORT).show()
        finish()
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
                val (result, ok) = if (isRtsp(feed.url)) testRtsp(feed.url) else testHttp(feed.url)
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

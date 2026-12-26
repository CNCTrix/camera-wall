package com.firetv.camerawall

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** One camera feed: a display name and the stream URL entered in Settings. */
data class CameraFeed(val name: String, val url: String)

enum class StreamType(val key: String, val label: String) {
    HLS("hls", "HLS"),
    RTSP("rtsp", "RTSP");

    companion object {
        fun fromKey(key: String?): StreamType = entries.firstOrNull { it.key == key } ?: HLS
    }
}

/**
 * Private settings storage for Camera Wall (SharedPreferences, MODE_PRIVATE).
 * Holds the grid size, the stream type and the camera list. No NVR address is built in.
 */
class SettingsStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var gridSize: Int
        get() {
            val value = prefs.getInt(KEY_GRID_SIZE, DEFAULT_GRID_SIZE)
            return if (value in GRID_SIZES) value else DEFAULT_GRID_SIZE
        }
        set(value) {
            val safe = if (value in GRID_SIZES) value else DEFAULT_GRID_SIZE
            prefs.edit().putInt(KEY_GRID_SIZE, safe).apply()
        }

    var streamType: StreamType
        get() = StreamType.fromKey(prefs.getString(KEY_STREAM_TYPE, StreamType.HLS.key))
        set(value) {
            prefs.edit().putString(KEY_STREAM_TYPE, value.key).apply()
        }

    var feedsText: String
        get() = prefs.getString(KEY_FEEDS_TEXT, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_FEEDS_TEXT, value).apply()
        }

    var nvrHost: String
        get() = prefs.getString(KEY_NVR_HOST, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_NVR_HOST, value).apply()
        }

    var nvrChannels: Int
        get() = (prefs.getInt(KEY_NVR_CHANNELS, DEFAULT_NVR_CHANNELS))
            .coerceIn(1, MAX_NVR_CHANNELS)
        set(value) {
            prefs.edit().putInt(KEY_NVR_CHANNELS, value.coerceIn(1, MAX_NVR_CHANNELS)).apply()
        }

    var nvrUser: String
        get() = prefs.getString(KEY_NVR_USER, DEFAULT_NVR_USER) ?: DEFAULT_NVR_USER
        set(value) {
            prefs.edit().putString(KEY_NVR_USER, value).apply()
        }

    var nvrPassword: String
        get() = prefs.getString(KEY_NVR_PASSWORD, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_NVR_PASSWORD, value).apply()
        }

    fun feeds(): List<CameraFeed> = parseFeeds(feedsText)

    fun save(
        gridSize: Int,
        streamType: StreamType,
        feedsText: String,
        nvrHost: String,
        nvrChannels: Int,
        nvrUser: String,
        nvrPassword: String
    ) {
        val safeGrid = if (gridSize in GRID_SIZES) gridSize else DEFAULT_GRID_SIZE
        prefs.edit()
            .putInt(KEY_GRID_SIZE, safeGrid)
            .putString(KEY_STREAM_TYPE, streamType.key)
            .putString(KEY_FEEDS_TEXT, feedsText)
            .putString(KEY_NVR_HOST, nvrHost)
            .putInt(KEY_NVR_CHANNELS, nvrChannels.coerceIn(1, MAX_NVR_CHANNELS))
            .putString(KEY_NVR_USER, nvrUser)
            .putString(KEY_NVR_PASSWORD, nvrPassword)
            .apply()
    }

    companion object {
        const val PREFS_NAME = "camera_wall_settings"
        private const val KEY_GRID_SIZE = "grid_size"
        private const val KEY_STREAM_TYPE = "stream_type"
        private const val KEY_FEEDS_TEXT = "feeds_text"
        private const val KEY_NVR_HOST = "nvr_host"
        private const val KEY_NVR_CHANNELS = "nvr_channels"
        private const val KEY_NVR_USER = "nvr_user"
        private const val KEY_NVR_PASSWORD = "nvr_password"
        const val DEFAULT_NVR_USER = "admin"
        const val DEFAULT_NVR_CHANNELS = 4
        const val MAX_NVR_CHANNELS = 16

        const val DEFAULT_GRID_SIZE = 4
        val GRID_SIZES = intArrayOf(1, 2, 4, 6)

        /**
         * Reads the camera list. Two formats are accepted:
         *  - simple list: one camera per line, "Name | URL" (or just "URL")
         *  - JSON array: [{"name": "Front", "url": "http://..."}]
         * URL schemes: http, https, rtsp, rtsps and kp2p (EseeCloud Wi-Fi NVR hub).
         */
        fun parseFeeds(text: String): List<CameraFeed> {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return emptyList()
            if (trimmed.startsWith("[")) return parseJson(trimmed)

            val list = ArrayList<CameraFeed>()
            var index = 0
            for (raw in trimmed.lines()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                index++
                val separator = line.indexOf('|')
                val feed = if (separator > 0) {
                    val name = line.substring(0, separator).trim().ifEmpty { "Camera $index" }
                    val url = line.substring(separator + 1).trim()
                    CameraFeed(name, url)
                } else {
                    CameraFeed("Camera $index", line)
                }
                if (feed.url.isNotEmpty()) list.add(feed)
            }
            return list
        }

        private fun parseJson(text: String): List<CameraFeed> {
            val list = ArrayList<CameraFeed>()
            try {
                val array = JSONArray(text)
                for (i in 0 until array.length()) {
                    val obj: JSONObject = array.optJSONObject(i) ?: continue
                    val url = obj.optString("url").trim()
                    if (url.isEmpty()) continue
                    val name = obj.optString("name").trim().ifEmpty { "Camera ${i + 1}" }
                    list.add(CameraFeed(name, url))
                }
            } catch (_: Exception) {
                // Bad JSON: no feeds. The settings screen reports it when the user saves or tests.
            }
            return list
        }

        fun isSupportedUrl(url: String): Boolean {
            val lower = url.trim().lowercase()
            return lower.startsWith("http://") ||
                lower.startsWith("https://") ||
                lower.startsWith("rtsp://") ||
                lower.startsWith("rtsps://") ||
                lower.startsWith("kp2p://")
        }
    }
}

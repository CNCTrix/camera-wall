package com.firetv.camerawall

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlin.math.ceil

/**
 * Full-screen camera grid. Each cell plays one feed with AndroidX Media3 (ExoPlayer).
 * Feeds are read from Settings; nothing is hardcoded.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var store: SettingsStore
    private lateinit var gridLayout: GridLayout
    private lateinit var emptyView: TextView
    private lateinit var offlineBanner: TextView
    private lateinit var settingsButton: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val tiles = ArrayList<FeedTile>()
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var isOnline = true
    private var resumed = false
    private var builtSignature = ""
    private var lastBackPressMs = 0L
    private var backKeyDown = false

    private val networkTicker = object : Runnable {
        override fun run() {
            handler.postDelayed(this, 5000)
            refreshNetworkState()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SettingsStore(this)
        setContentView(R.layout.activity_main)

        gridLayout = findViewById(R.id.gridLayout)
        emptyView = findViewById(R.id.emptyView)
        offlineBanner = findViewById(R.id.offlineBanner)
        settingsButton = findViewById(R.id.settingsButton)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyImmersive()

        settingsButton.setOnClickListener { openSettings() }
        settingsButton.setOnLongClickListener {
            openSettings()
            true
        }

        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        registerNetworkCallback()
        buildGrid()
        handler.postDelayed(networkTicker, 5000)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        applyImmersive()
        isOnline = checkOnline()
        updateOfflineBanner()
        if (currentSignature() != builtSignature) buildGrid()
        tiles.forEach { it.resume() }
        settingsButton.requestFocus()
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        // Forget any held Back key and the double-press window when we leave.
        backKeyDown = false
        lastBackPressMs = 0L
        tiles.forEach { it.pause() }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        releaseTiles()
        networkCallback?.let {
            try {
                connectivityManager?.unregisterNetworkCallback(it)
            } catch (_: Exception) {
                // Callback was already removed.
            }
        }
        networkCallback = null
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Back never closes the grid on the first press.
        // Only the first key-down of a press counts; held-key repeats and the key-up are ignored.
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (event.repeatCount == 0 && !backKeyDown) {
                        backKeyDown = true
                        handleBackPress()
                    }
                }
                KeyEvent.ACTION_UP -> backKeyDown = false
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleBackPress() {
        val now = SystemClock.uptimeMillis()
        if (lastBackPressMs != 0L && now - lastBackPressMs < 2000) {
            finish()
        } else {
            lastBackPressMs = now
            Toast.makeText(this, R.string.back_again_to_exit, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    private fun applyImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun currentSignature(): String {
        return "${store.gridSize}|${store.streamType.key}|${store.feedsText}"
    }

    private fun buildGrid() {
        releaseTiles()
        gridLayout.removeAllViews()

        val gridSize = store.gridSize
        val feeds = store.feeds()
        val streamType = store.streamType
        builtSignature = currentSignature()

        val columns = when (gridSize) {
            1 -> 1
            2 -> 2
            4 -> 2
            6 -> 3
            else -> 2
        }
        val rows = ceil(gridSize / columns.toDouble()).toInt()
        gridLayout.columnCount = columns
        gridLayout.rowCount = rows

        val margin = resources.getDimensionPixelSize(R.dimen.tile_margin)
        for (i in 0 until gridSize) {
            val params = GridLayout.LayoutParams(
                GridLayout.spec(i / columns, 1f),
                GridLayout.spec(i % columns, 1f)
            ).apply {
                width = 0
                height = 0
                setMargins(margin, margin, margin, margin)
            }
            val feed = feeds.getOrNull(i)
            if (feed == null) {
                gridLayout.addView(createEmptyTile(), params)
            } else {
                val tile = createTile(feed, streamType)
                gridLayout.addView(tile.root, params)
                tiles.add(tile)
            }
        }

        val hasFeeds = feeds.isNotEmpty()
        gridLayout.visibility = if (hasFeeds) View.VISIBLE else View.GONE
        emptyView.visibility = if (hasFeeds) View.GONE else View.VISIBLE
        updateOfflineBanner()
    }

    private fun createEmptyTile(): View {
        val holder = FrameLayout(this)
        val label = TextView(this).apply {
            text = getString(R.string.empty_slot)
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.text_dim))
            textSize = 14f
            setBackgroundColor(ContextCompat.getColor(context, R.color.tile_bg))
            setPadding(12, 12, 12, 12)
        }
        holder.addView(
            label,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        return holder
    }

    private fun createTile(feed: CameraFeed, streamType: StreamType): FeedTile {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.tile_bg))
        }

        val videoFrame = FrameLayout(this)
        val playerView = PlayerView(this).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setShutterBackgroundColor(Color.BLACK)
            isFocusable = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        val statusView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setBackgroundColor(0x99000000.toInt())
            setPadding(10, 5, 10, 5)
            visibility = View.GONE
        }
        videoFrame.addView(
            playerView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        videoFrame.addView(
            statusView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
        root.addView(videoFrame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val nameView = TextView(this).apply {
            text = feed.name
            textSize = 14f
            setTextColor(ContextCompat.getColor(context, R.color.text))
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(8, 6, 8, 6)
            setBackgroundColor(ContextCompat.getColor(context, R.color.name_bg))
        }
        root.addView(
            nameView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        return FeedTile(root, playerView, statusView, feed, streamType)
    }

    private fun buildSource(feed: CameraFeed, type: StreamType): MediaSource {
        val uri = Uri.parse(feed.url)
        val scheme = uri.scheme?.lowercase()
        // rtsp:// links always use RTSP. Other links follow the stream type in Settings.
        val effectiveType = if (scheme == "rtsp" || scheme == "rtsps") StreamType.RTSP else type

        return when (effectiveType) {
            StreamType.HLS -> {
                val httpFactory = DefaultHttpDataSource.Factory()
                    .setConnectTimeoutMs(8_000)
                    .setReadTimeoutMs(8_000)
                    .setAllowCrossProtocolRedirects(true)
                    .setUserAgent(USER_AGENT)
                HlsMediaSource.Factory(httpFactory)
                    .setAllowChunklessPreparation(true)
                    .createMediaSource(MediaItem.fromUri(uri))
            }
            StreamType.RTSP -> {
                RtspMediaSource.Factory()
                    .setForceUseRtpTcp(true)
                    .setUserAgent(USER_AGENT)
                    .createMediaSource(MediaItem.fromUri(uri))
            }
        }
    }

    private fun isActive(): Boolean = !isFinishing && !isDestroyed

    private fun releaseTiles() {
        tiles.forEach { it.release() }
        tiles.clear()
    }

    private fun checkOnline(): Boolean {
        val cm = connectivityManager ?: return false
        return try {
            val network = cm.activeNetwork ?: return false
            cm.getNetworkCapabilities(network) != null
        } catch (_: Exception) {
            false
        }
    }

    private fun registerNetworkCallback() {
        val cm = connectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                handler.post { refreshNetworkState() }
            }

            override fun onLost(network: Network) {
                handler.post { refreshNetworkState() }
            }
        }
        try {
            cm.registerNetworkCallback(request, callback)
            networkCallback = callback
        } catch (_: Exception) {
            // The 5 s ticker still detects network changes.
        }
    }

    private fun refreshNetworkState() {
        if (!resumed) return
        val online = checkOnline()
        if (!online) {
            isOnline = false
            updateOfflineBanner()
            if (tiles.isNotEmpty()) tiles.forEach { it.showNoNetwork() }
        } else if (!isOnline) {
            isOnline = true
            updateOfflineBanner()
            tiles.forEach { it.preparePlayer() }
        }
    }

    private fun updateOfflineBanner() {
        val show = !isOnline && tiles.isNotEmpty()
        offlineBanner.visibility = if (show) View.VISIBLE else View.GONE
    }

    /** One camera cell: player, status overlay and the camera name under the video. */
    private inner class FeedTile(
        val root: LinearLayout,
        private val playerView: PlayerView,
        private val statusView: TextView,
        private val feed: CameraFeed,
        private val streamType: StreamType
    ) {
        private var player: ExoPlayer? = null
        private var retrying = false
        private val retryRunnable = Runnable {
            retrying = false
            preparePlayer()
        }

        fun resume() {
            if (player == null) {
                start()
            } else if (isOnline) {
                val p = player
                if (p != null && (p.playbackState == Player.STATE_IDLE || p.playerError != null)) {
                    preparePlayer()
                } else {
                    p?.playWhenReady = true
                }
            } else {
                showNoNetwork()
            }
        }

        fun pause() {
            player?.playWhenReady = false
        }

        fun release() {
            handler.removeCallbacks(retryRunnable)
            retrying = false
            playerView.player = null
            player?.release()
            player = null
        }

        private fun start() {
            release()
            val p = ExoPlayer.Builder(this@MainActivity)
                .setWakeMode(C.WAKE_MODE_NONE)
                .build()
            player = p
            p.volume = 0f
            p.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    if (!isActive()) return
                    showStatus(getString(R.string.reconnecting_in, 5))
                    scheduleRetry(5000)
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (!isActive()) return
                    when (playbackState) {
                        Player.STATE_BUFFERING -> showStatus(getString(R.string.connecting))
                        Player.STATE_READY -> hideStatus()
                        Player.STATE_ENDED -> {
                            showStatus(getString(R.string.reconnecting_in, 2))
                            scheduleRetry(2000)
                        }
                        else -> Unit
                    }
                }
            })
            playerView.player = p
            preparePlayer()
        }

        fun preparePlayer() {
            val p = player ?: return
            if (!isActive()) return
            if (!isOnline) {
                showNoNetwork()
                return
            }
            handler.removeCallbacks(retryRunnable)
            retrying = false
            showStatus(getString(R.string.connecting))
            try {
                p.setMediaSource(buildSource(feed, streamType))
                p.prepare()
                p.playWhenReady = true
            } catch (_: Exception) {
                showStatus(getString(R.string.reconnecting_in, 5))
                scheduleRetry(5000)
            }
        }

        private fun scheduleRetry(delayMs: Long) {
            if (retrying) return
            retrying = true
            handler.postDelayed(retryRunnable, delayMs)
        }

        fun showNoNetwork() {
            showStatus(getString(R.string.no_network))
        }

        private fun showStatus(text: String) {
            statusView.text = text
            statusView.visibility = View.VISIBLE
        }

        private fun hideStatus() {
            statusView.visibility = View.GONE
        }
    }

    companion object {
        private const val USER_AGENT = "CameraWall/1.0"
    }
}

package com.example.tpstreamsapiapp

import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.WindowManager
import android.widget.Button
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView
import androidx.media3.ui.TimeBar
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

@UnstableApi
class PlayerActivity : AppCompatActivity() {
    private var player: Player? = null
    private var trackSelector: DefaultTrackSelector? = null
    private var qualityChosen = false
    private var cache: androidx.media3.datasource.cache.SimpleCache? = null
    private var databaseProvider: androidx.media3.database.StandaloneDatabaseProvider? = null
    private var currentAssetId: String = ""
    private var currentStreamTag: String = "?"
    private var currentSpeedIndex = 0
    /** Gradual speed increments from 1x to 3x in 0.25x steps for fine-grained control. */
    private val playbackSpeeds = floatArrayOf(1f, 1.25f, 1.5f, 1.75f, 2f, 2.25f, 2.5f, 2.75f, 3f)

    /** Format a speed float into a human-readable label (e.g. 1f → "1x", 1.25f → "1.25x"). */
    private fun speedLabel(speed: Float): String =
        if (speed % 1f == 0f) "${speed.toInt()}x" else "${speed}x"

    /* ── Accumulated seek with debounce ── */
    private var pendingSeekMs = 0L
    private val seekDebounceMs = 250L
    private val seekHandler = Handler(Looper.getMainLooper())
    private val seekRunnable = Runnable {
        val p = player ?: return@Runnable
        val accumMs = pendingSeekMs
        pendingSeekMs = 0L
        val target = (p.currentPosition + accumMs).coerceIn(0, if (p.duration > 0) p.duration else Long.MAX_VALUE)
        startSeekLogging(target)
        p.seekTo(target)
    }

    /**
     * Wraps the player so that [seekBack] and [seekForward] (called by the default
     * controller's skip buttons) are debounced: rapid clicks accumulate the offset
     * and a single seek is performed after 250ms of inactivity.
     */
    private inner class DebouncingPlayer(player: Player) : ForwardingPlayer(player) {
        override fun seekBack() {
            pendingSeekMs -= 10000L
            scheduleAccumulatedSeek()
        }

        override fun seekForward() {
            pendingSeekMs += 10000L
            scheduleAccumulatedSeek()
        }
    }

    /* ── Debug logging ── */
    private var debugVisible = false
    private val debugLogs = mutableListOf<String>()
    private val debugHandler = Handler(Looper.getMainLooper())
    private val debugTimeFormat = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)

    /* ── Seek event timing tracking ── */
    private data class SeekTiming(
        val seekId: String,
        val targetPositionMs: Long,
        val seekStartMs: Long,
        var networkRequestMs: Long = 0L,
        var dataReceivedMs: Long = 0L,
        var processingCompleteMs: Long = 0L,
        var decryptionCompleteMs: Long = 0L,
        var playbackStartMs: Long = 0L
    )

    private val seekDateFormat = java.text.SimpleDateFormat("yyyy-MM-dd-HHmmss", java.util.Locale.US)
    private var seekCounter = 0
    private var currentSeek: SeekTiming? = null
    private var seekNetworkRequestPending = false
    private val nextSeekId: String
        get() {
            seekCounter++
            return "${seekDateFormat.format(java.util.Date())}-$seekCounter"
        }

    private val seekLogFile: java.io.File by lazy {
        java.io.File(getExternalFilesDir(null) ?: filesDir, "tpstreams.log")
    }

    /** Write a header line to the log file on first access, confirming it's working. */
    private var logInitialized = false
    private fun ensureLogInitialized() {
        if (logInitialized) return
        logInitialized = true
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val header = "# TPStreams Seek Event Log\n" +
                    "# Created: " + java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date()) + "\n" +
                    "# File: " + seekLogFile.absolutePath + "\n\n"
                seekLogFile.appendText(header)
                android.util.Log.i("SEEKING_ONLY", "Log file: " + seekLogFile.absolutePath)
            } catch (e: Exception) {
                android.util.Log.e("TPStreamsAPI", "Cannot create seek log: " + e.message)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)

        val orgCode = intent.getStringExtra("org_code") ?: return
        val assetId = intent.getStringExtra("asset_id") ?: return
        currentAssetId = assetId
        val accessToken = intent.getStringExtra("access_token") ?: return
        val cloudfrontUrl = intent.getStringExtra("cloudfront_url") // if present, use direct CDN URL instead of API
        val drm = intent.getBooleanExtra("drm", false)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        findViewById<Button>(R.id.btn_debug).setOnClickListener {
            debugVisible = !debugVisible
            findViewById<ScrollView>(R.id.debug_overlay)?.visibility =
                if (debugVisible) android.view.View.VISIBLE else android.view.View.GONE
            findViewById<Button>(R.id.btn_debug)?.text =
                if (debugVisible) "Hide" else "Debug"
            if (debugVisible) updateDebugOverlay()
        }

        findViewById<Button>(R.id.btn_speed).setOnClickListener {
            val p = player ?: return@setOnClickListener
            currentSpeedIndex = (currentSpeedIndex + 1) % playbackSpeeds.size
            val newSpeed = playbackSpeeds[currentSpeedIndex]
            p.setPlaybackParameters(PlaybackParameters(newSpeed, /* pitch= */ 1f))
            (it as Button).text = speedLabel(newSpeed)
        }

        findViewById<Button>(R.id.btn_seek_10min).setOnClickListener {
            val p = player ?: return@setOnClickListener
            val dur = if (p.duration > 0) p.duration else Long.MAX_VALUE
            val target = minOf(1_500_000L, dur - 10_000L).coerceAtLeast(0L) // 25 min or near end
            // Flush disk cache so network request is guaranteed
            lifecycleScope.launch(Dispatchers.IO) {
                cache?.let { c -> c.keys.forEach { key -> c.removeResource(key) } }
            }
            startSeekLogging(target)
            p.seekTo(target)
        }

        // Create the player immediately so it overlaps with the API fetch
        initPlayer()

        lifecycleScope.launch {
            fetchAssetAndPlay(orgCode, assetId, accessToken, cloudfrontUrl, drm)
        }
    }

    private fun initPlayer() {
        trackSelector = DefaultTrackSelector(this@PlayerActivity).apply {
            parameters = DefaultTrackSelector.Parameters.Builder(this@PlayerActivity)
                .setAllowVideoMixedMimeTypeAdaptiveness(true)
                .build()
        }

        val bandwidthMeter = DefaultBandwidthMeter.Builder(this@PlayerActivity).build()
        val mainHandler = Handler(Looper.getMainLooper())
        val tvSpeed = findViewById<TextView>(R.id.tv_speed)

        bandwidthMeter.addEventListener(mainHandler, object : androidx.media3.exoplayer.upstream.BandwidthMeter.EventListener {
            override fun onBandwidthSample(elapsedMs: Int, bytesTransferred: Long, bitrateEstimate: Long) {
                val speed = when {
                    bitrateEstimate >= 1_000_000 -> String.format("%.1f Mbps", bitrateEstimate / 1_000_000.0)
                    bitrateEstimate >= 1_000 -> String.format("%.0f Kbps", bitrateEstimate / 1_000.0)
                    else -> "${bitrateEstimate} bps"
                }
                tvSpeed?.text = speed
            }
        })

        // Larger buffers to prevent audio breakage at high playback speeds
        // At 20x speed the buffer is consumed 20x faster, so we need much more headroom
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs =  */ 5000,
                /* maxBufferMs =  */ 200_000,
                /* bufferForPlaybackMs =  */ 2000,
                /* bufferForPlaybackAfterRebufferMs =  */ 2000
            )
            .build()

        val mediaCacheDir = java.io.File(cacheDir, "media3_cache").also { it.mkdirs() }
        androidx.media3.database.StandaloneDatabaseProvider(this).let { db ->
            databaseProvider = db
            cache = androidx.media3.datasource.cache.SimpleCache(
                mediaCacheDir,
                androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor(50L * 1024 * 1024),
                db
            )
        }
        val httpDataSourceFactory = androidx.media3.datasource.DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(30000)
            .setReadTimeoutMs(30000)
            .setAllowCrossProtocolRedirects(true)
            .setUserAgent(Util.getUserAgent(applicationContext, "TPStreamsAPIPlayer"))

        // Logging wrapper: captures X-Cache header from Cloudfront
        val loggingHttpFactory = LoggingDataSourceFactory(
            httpDataSourceFactory,
            onRequestStart = { recordSeekNetworkRequest() }
        ) { url, dur, bytes, success, xCache ->
            recordSeekDataReceived()
            addHttpLog(url, dur, bytes, success, xCache)
        }

        val cacheDataSourceFactory = androidx.media3.datasource.cache.CacheDataSource.Factory()
            .setCache(cache!!)
            .setUpstreamDataSourceFactory(loggingHttpFactory)

        val renderersFactory = DefaultRenderersFactory(applicationContext)
            .setEnableDecoderFallback(true)

        val exoPlayer = ExoPlayer.Builder(this, renderersFactory)
            .setTrackSelector(trackSelector!!)
            .setBandwidthMeter(bandwidthMeter)
            .setLoadControl(loadControl)
            .setSeekParameters(SeekParameters.CLOSEST_SYNC)
            .setMediaSourceFactory(DefaultMediaSourceFactory(cacheDataSourceFactory))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .setAllowedCapturePolicy(C.ALLOW_CAPTURE_BY_NONE)
                    .build(),
                true
            )
            .setSeekBackIncrementMs(10000)
            .setSeekForwardIncrementMs(10000)
            .build()
        player = DebouncingPlayer(exoPlayer)
        findViewById<Button>(R.id.btn_speed)?.visibility = android.view.View.VISIBLE

        exoPlayer.addListener(object : Player.Listener {
            private var prevPlaybackState = Player.STATE_IDLE

            override fun onPlaybackStateChanged(playbackState: Int) {
                val spinner = findViewById<ProgressBar>(R.id.buffer_spinner)
                if (!qualityChosen) {
                    spinner?.visibility =
                        if (playbackState == Player.STATE_BUFFERING)
                            android.view.View.VISIBLE
                        else
                            android.view.View.GONE
                } else {
                    spinner?.visibility = android.view.View.GONE
                }
                // Seek logging: track processing completion (BUFFERING → READY)
                if (currentSeek != null && prevPlaybackState == Player.STATE_BUFFERING && playbackState == Player.STATE_READY) {
                    recordSeekProcessingComplete()
                }
                prevPlaybackState = playbackState
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying && currentSeek != null) {
                    recordSeekPlaybackStart()
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK && currentSeek != null) {
                    // The seek has been applied by the player – finalize if not already done
                    recordSeekProcessingComplete()
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                for (group in tracks.groups) {
                    if (group.type == C.TRACK_TYPE_VIDEO) {
                        if (!qualityChosen) {
                            qualityChosen = true
                            player?.playWhenReady = true
                            selectHighestQuality(group)
                        }
                        break
                    }
                }
            }
        })

        val playerView = findViewById<PlayerView>(R.id.player_view)
        playerView.player = player
        playerView.post { setupSeekBarPrefetch() }
    }

    /** ── Stream resolution (Cloudfront bypass or API fetch) ── */

    private suspend fun fetchAssetAndPlay(
        orgCode: String, assetId: String, accessToken: String,
        cloudfrontUrl: String? = null, drm: Boolean = false
    ) {
        if (cloudfrontUrl != null) {
            playCloudfrontStream(assetId, accessToken, cloudfrontUrl, drm)
            return
        }
        playApiStream(orgCode, assetId, accessToken)
    }

    private fun playCloudfrontStream(assetId: String, accessToken: String,
                                       streamUrl: String, drm: Boolean) {
        currentStreamTag = if (streamUrl.contains("/videos/")) "HYD" else "Mumbai"
        val mediaItemBuilder = MediaItem.Builder()
            .setUri(Uri.parse(streamUrl))
            .setMediaId(assetId)
            .setMediaMetadata(
                androidx.media3.common.MediaMetadata.Builder()
                    .setTitle("Optimized")
                    .build()
            )

        if (drm) {
            val drmLicenseUrl = "https://app.tpstreams.com/api/v1/cg86ff/assets/$assetId/drm_license/?access_token=$accessToken"
            mediaItemBuilder.setDrmConfiguration(
                MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID)
                    .setLicenseUri(drmLicenseUrl)
                    .setMultiSession(true)
                    .build()
            )
        }

        val mediaItem = mediaItemBuilder.build()

        val exoPlayer = player ?: return
        hideLoading()
        exoPlayer.setMediaItem(mediaItem)
        exoPlayer.prepare()
        findViewById<TextView>(R.id.tv_title)?.let {
            it.text = "Optimized"
            it.visibility = android.view.View.VISIBLE
        }
    }

    private suspend fun playApiStream(orgCode: String, assetId: String, accessToken: String) {
        currentStreamTag = "TPStorage"
        val apiUrl = "https://app.tpstreams.com/api/v1/$orgCode/assets/$assetId/?access_token=$accessToken"

        val result = withContext(Dispatchers.IO) {
            try {
                val conn = URL(apiUrl).openConnection() as HttpURLConnection
                conn.connectTimeout = 15000
                conn.readTimeout = 15000
                val responseCode = conn.responseCode
                if (responseCode == 200) {
                    val body = conn.inputStream.bufferedReader().readText()
                    Result.success(JSONObject(body))
                } else {
                    val errorBody = conn.errorStream?.bufferedReader()?.readText() ?: "HTTP $responseCode"
                    Result.failure(Exception(errorBody))
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

        withContext(Dispatchers.Main) {
            if (result.isFailure) {
                showError("Failed to load asset.\n${result.exceptionOrNull()?.message}")
                return@withContext
            }

            val json = result.getOrThrow()
            val title = json.optString("title", "Undefined")
            val contentType = json.optString("type", "video")

            val streamUrl: String
            val isDrm: Boolean
            val contentProtection: String?
            val drmLicenseUrl: String?
            val subtitleTracks: List<MediaItem.SubtitleConfiguration>

            if (contentType == "livestream") {
                val live = json.getJSONObject("live_stream")
                val status = live.getString("status")
                when (status) {
                    "NOT STARTED" -> {
                        showError("Live stream will begin soon"); return@withContext
                    }
                    "COMPLETED" -> {
                        if (json.has("video")) {
                            val info = parseVideoAsset(json.getJSONObject("video"), orgCode, assetId, accessToken)
                            streamUrl = info.streamUrl; isDrm = info.isDrm
                            contentProtection = info.contentProtection
                            drmLicenseUrl = info.drmLicenseUrl; subtitleTracks = info.subtitleTracks
                        } else {
                            showError("Live stream has ended"); return@withContext
                        }
                    }
                    else -> {
                        val useDrm = live.optBoolean("enable_drm", false)
                        if (useDrm) {
                            streamUrl = live.getString("dash_url")
                            drmLicenseUrl = "https://app.tpstreams.com/api/v1/$orgCode/assets/$assetId/drm_license/?access_token=$accessToken"
                        } else {
                            streamUrl = live.optString("hls_url", live.optString("stream_url", ""))
                            drmLicenseUrl = null
                        }
                        isDrm = useDrm; contentProtection = null; subtitleTracks = emptyList()
                    }
                }
            } else {
                val video = json.getJSONObject("video")
                val info = parseVideoAsset(video, orgCode, assetId, accessToken)
                streamUrl = info.streamUrl; isDrm = info.isDrm
                contentProtection = info.contentProtection
                drmLicenseUrl = info.drmLicenseUrl; subtitleTracks = info.subtitleTracks
            }

            if (streamUrl.isEmpty()) {
                showError("No valid stream URL found"); return@withContext
            }

            val finalUri = if (contentProtection == "aes" && accessToken.isNotEmpty()) {
                Uri.parse(streamUrl).buildUpon()
                    .appendQueryParameter("tp_token", accessToken)
                    .build()
            } else {
                Uri.parse(streamUrl)
            }

            val mediaItem = MediaItem.Builder()
                .setUri(finalUri)
                .setMediaId(assetId)
                .setMediaMetadata(
                    androidx.media3.common.MediaMetadata.Builder()
                        .setTitle(title)
                        .build()
                )
                .apply {
                    setSubtitleConfigurations(subtitleTracks)
                    if (isDrm && drmLicenseUrl != null) {
                        setDrmConfiguration(
                            MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID)
                                .setLicenseUri(drmLicenseUrl)
                                .setMultiSession(true)
                                .build()
                        )
                    }
                }
                .build()

            val exoPlayer = player ?: return@withContext
            hideLoading()
            exoPlayer.setMediaItem(mediaItem)
            exoPlayer.prepare()

            findViewById<TextView>(R.id.tv_title)?.let {
                it.text = title; it.visibility = android.view.View.VISIBLE
            }
        }
    }

    /** ── Seek bar prefetch: buffering starts while the user is still scrubbing ── */

    private fun setupSeekBarPrefetch() {
        val timeBar = findViewById<DefaultTimeBar>(androidx.media3.ui.R.id.exo_progress) ?: return
        timeBar.addListener(object : TimeBar.OnScrubListener {
            private var lastSeekTimeMs = 0L
            private var lastSeekPositionMs = -1L
            private val SEEK_THROTTLE_MS = 300L
            private val SEEK_POSITION_THRESHOLD_MS = 5000L
            private val SAME_POSITION_TOLERANCE_MS = 200L

            override fun onScrubStart(timeBar: TimeBar, position: Long) {
                val p = this@PlayerActivity.player ?: return
                lastSeekTimeMs = System.currentTimeMillis()
                lastSeekPositionMs = position
                if (abs(position - p.currentPosition) > SAME_POSITION_TOLERANCE_MS) {
                    startSeekLogging(position)
                    p.seekTo(position)
                }
            }

            override fun onScrubMove(timeBar: TimeBar, position: Long) {
                val now = System.currentTimeMillis()
                val p = this@PlayerActivity.player ?: return
                if (now - lastSeekTimeMs > SEEK_THROTTLE_MS ||
                    abs(position - lastSeekPositionMs) > SEEK_POSITION_THRESHOLD_MS
                ) {
                    startSeekLogging(position)
                    p.seekTo(position)
                    lastSeekTimeMs = now
                    lastSeekPositionMs = position
                }
            }

            override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) {
                if (abs(position - lastSeekPositionMs) > SAME_POSITION_TOLERANCE_MS) {
                    startSeekLogging(position)
                    this@PlayerActivity.player?.seekTo(position)
                }
                lastSeekPositionMs = -1L
            }
        })
    }

    /** ── Quality: auto-select highest available resolution ── */

    private fun selectHighestQuality(group: Tracks.Group) {
        val ts = trackSelector ?: return
        val trackGroup = group.mediaTrackGroup
        var bestIndex = -1
        var bestHeight = 0
        for (i in 0 until trackGroup.length) {
            val h = trackGroup.getFormat(i).height
            if (h > bestHeight) {
                bestHeight = h
                bestIndex = i
            }
        }
        if (bestIndex >= 0) {
            ts.parameters = ts.parameters
                .buildUpon()
                .addOverride(TrackSelectionOverride(trackGroup, listOf(bestIndex)))
                .build()
        }
    }

    /** ── API response parsing ── */

    private fun parseVideoAsset(
        video: JSONObject, orgCode: String, assetId: String, accessToken: String
    ): VideoAssetInfo {
        val isDrm = video.optBoolean("enable_drm", false)
        val contentProtection = if (video.has("content_protection_type")) {
            video.getString("content_protection_type")
        } else null

        val outputUrls = video.optJSONObject("output_urls")
        val h265 = outputUrls?.optJSONObject("h265")

        val streamUrl: String
        val drmLicenseUrl: String?

        if (isDrm) {
            streamUrl = h265?.optString("dash_url", video.getString("dash_url"))
                ?: video.getString("dash_url")
            drmLicenseUrl =
                "https://app.tpstreams.com/api/v1/$orgCode/assets/$assetId/drm_license/?access_token=$accessToken"
        } else {
            streamUrl = h265?.optString("hls_url", video.optString("playback_url"))
                ?: video.optString("playback_url", video.optString("url", video.optString("hls_url", "")))
            drmLicenseUrl = null
        }

        val subtitleTracks = mutableListOf<MediaItem.SubtitleConfiguration>()
        video.optJSONArray("tracks")?.let { tracks ->
            for (i in 0 until tracks.length()) {
                val track = tracks.getJSONObject(i)
                if (track.optString("type", "") == "Subtitle") {
                    subtitleTracks.add(
                        MediaItem.SubtitleConfiguration.Builder(Uri.parse(track.getString("url")))
                            .setLanguage(track.optString("language", ""))
                            .setLabel(track.optString("name", ""))
                            .setMimeType(MimeTypes.TEXT_VTT)
                            .build()
                    )
                }
            }
        }

        return VideoAssetInfo(streamUrl, isDrm, contentProtection, drmLicenseUrl, subtitleTracks)
    }

    /** ── Error / loading UI ── */

    private fun showError(message: String) {
        hideLoading()
        findViewById<TextView>(R.id.tv_error)?.let {
            it.text = message
            it.visibility = android.view.View.VISIBLE
        }
    }

    private fun hideLoading() {
        findViewById<ProgressBar>(R.id.progress_bar)?.visibility = android.view.View.GONE
        findViewById<TextView>(R.id.tv_loading_timer)?.let {
            it.text = ""
            it.visibility = android.view.View.GONE
        }
    }

    /* ── Accumulated seek ── */

    private fun scheduleAccumulatedSeek() {
        seekHandler.removeCallbacks(seekRunnable)
        seekHandler.postDelayed(seekRunnable, seekDebounceMs)
    }

    /* ── HTTP logging with X-Cache: Hit/Miss from cloudfront ── */

    private class LoggingDataSourceFactory(
        private val delegate: DataSource.Factory,
        private val onRequestStart: () -> Unit,
        private val onResponse: (url: String, durationMs: Long, bytes: Long, success: Boolean, xCache: String) -> Unit
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            LoggingDataSource(delegate.createDataSource(), onRequestStart, onResponse)
    }

    private class LoggingDataSource(
        private val delegate: DataSource,
        private val onRequestStart: () -> Unit,
        private val onResponse: (url: String, durationMs: Long, bytes: Long, success: Boolean, xCache: String) -> Unit
    ) : DataSource {
        private var startTime = 0L
        private var currentUri = ""
        private var bytesRead = 0L
        private var requestSuccess = true
        private var xCache = ""

        override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
            delegate.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            currentUri = dataSpec.uri.toString()
            startTime = System.currentTimeMillis()
            bytesRead = 0L
            requestSuccess = true
            onRequestStart()
            return try {
                val result = delegate.open(dataSpec)
                // Read X-Cache header from the HTTP response
                if (delegate is androidx.media3.datasource.DefaultHttpDataSource) {
                    delegate.responseHeaders?.let { headers ->
                        xCache = headers["X-Cache"]?.firstOrNull() ?:
                                 headers["x-cache"]?.firstOrNull() ?: ""
                    }
                }
                result
            } catch (e: Exception) {
                requestSuccess = false
                throw e
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val read = delegate.read(buffer, offset, length)
            if (read > 0) bytesRead += read
            return read
        }

        override fun close() {
            val dur = System.currentTimeMillis() - startTime
            delegate.close()
            onResponse(currentUri, dur, bytesRead, requestSuccess, xCache)
        }

        override fun getUri(): Uri? = delegate.uri
    }

    /* ── Log helpers ── */

    private fun providerTag(url: String): String = when {
        url.contains("d3nhdut4hu7d0f.cloudfront.net") -> "OPT"
        url.contains("d2j1jicdnk6d2v.cloudfront.net") -> "STR"
        url.contains("app.tpstreams.com") -> "API"
        else -> "CDN"
    }

    /** Shorthand: 'Hit' or 'Miss' from the X-Cache header value. */
    private fun xCacheStatus(xCache: String): String = when {
        xCache.contains("Hit", ignoreCase = true) -> "HIT"
        xCache.contains("Miss", ignoreCase = true) -> "MISS"
        else -> "?"
    }

    private fun addHttpLog(url: String, durationMs: Long, bytes: Long, success: Boolean, xCache: String) {
        val abbr = abbreviateUrl(url)
        val prov = providerTag(url)
        val cacheStatus = xCacheStatus(xCache)
        val tag = "$cacheStatus/$prov"
        val sizeStr = when {
            bytes >= 1_000_000 -> "%.1fMB".format(bytes / 1_000_000.0)
            bytes >= 1_000 -> "%dKB".format(bytes / 1000)
            else -> "%dB".format(bytes)
        }
        val line = if (success) {
            "← %s in %dms (%s) [%s]".format(abbr, durationMs, sizeStr, xCache)
        } else {
            "← %s FAILED in %dms".format(abbr, durationMs)
        }
        addLogEntry(tag, line)
    }

    private fun addLogEntry(tag: String, message: String) {
        val time = debugTimeFormat.format(java.util.Date())
        val entry = "[%s] [%s] %s".format(time, tag, message)
        synchronized(debugLogs) {
            debugLogs.add(entry)
            if (debugLogs.size > 200) debugLogs.removeAt(0)
        }
        android.util.Log.d("TPStreamsAPI", entry)
        debugHandler.post { updateDebugOverlay() }
    }

    private fun updateDebugOverlay() {
        if (!debugVisible) return
        val tv = findViewById<TextView>(R.id.debug_log) ?: return
        val sb = SpannableStringBuilder()
        synchronized(debugLogs) {
            for (entry in debugLogs) {
                val start = sb.length
                sb.append(entry).append('\n')
                val color = when {
                    entry.contains("FAIL") || entry.contains("FAILED") ->
                        0xFFFF4444.toInt()
                    entry.contains("HIT") ->
                        0xFF66BB66.toInt()
                    entry.contains("MISS") ->
                        0xFFFFCC00.toInt()
                    entry.contains("[API]") ->
                        0xFF44AAFF.toInt()
                    else -> 0xFFE0E0E0.toInt()
                }
                sb.setSpan(ForegroundColorSpan(color), start, sb.length - 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        tv.text = sb
        (tv.parent.parent as? ScrollView)?.fullScroll(android.view.View.FOCUS_DOWN)
    }

    private fun abbreviateUrl(url: String): String {
        var s = url.removePrefix("https://").removePrefix("http://")
        val qIdx = s.indexOf('?')
        if (qIdx >= 0) s = s.substring(0, qIdx) + "?..."
        if (s.length > 70) s = ".." + s.substring(s.length - 68)
        return s
    }

    /* ── Seek event logging ── */

    private fun startSeekLogging(targetPositionMs: Long) {
        ensureLogInitialized()
        val seekId = nextSeekId
        val now = System.currentTimeMillis()
        currentSeek?.let { finalizeSeek(it, cancelled = true) }
        val timing = SeekTiming(
            seekId = seekId,
            targetPositionMs = targetPositionMs,
            seekStartMs = now
        )
        currentSeek = timing
        seekNetworkRequestPending = true
        // Safety timeout: finalize after 2s if not already completed
        seekHandler.removeCallbacks(seekFinalizeRunnable)
        seekHandler.postDelayed(seekFinalizeRunnable, 2000L)
        addLogEntry("SEEK", "Seek #$seekId started → ${targetPositionMs}ms")
        android.util.Log.i("SEEKING_ONLY", "[" + currentStreamTag + "] [" + currentAssetId + "] Seek #" + seekId + " → " + targetPositionMs + "ms")
        // Write START line immediately (real-time), rest comes at finalize
        lifecycleScope.launch(Dispatchers.IO) {
            val ts = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
            val line = "[$ts] [SEEK/START] [" + currentStreamTag + "] [" + currentAssetId + "] Seek #" + seekId + " → " + targetPositionMs + "ms"
            try { seekLogFile.appendText(line + "\n") } catch (_: Exception) {}
        }
    }

    private fun recordSeekNetworkRequest() {
        val seek = currentSeek ?: return
        if (seek.networkRequestMs == 0L) {
            seek.networkRequestMs = System.currentTimeMillis()
        }
    }

    private fun recordSeekDataReceived() {
        val seek = currentSeek ?: return
        if (seek.dataReceivedMs == 0L && seek.networkRequestMs != 0L) {
            seek.dataReceivedMs = System.currentTimeMillis()
        }
    }

    private val seekFinalizeRunnable = Runnable {
        val seek = currentSeek ?: return@Runnable
        // Safety timeout: finalize with whatever timestamps we have
        if (seek.playbackStartMs == 0L) {
            seek.playbackStartMs = System.currentTimeMillis()
        }
        if (seek.processingCompleteMs == 0L) {
            seek.processingCompleteMs = seek.playbackStartMs
        }
        if (seek.decryptionCompleteMs == 0L) {
            seek.decryptionCompleteMs = seek.processingCompleteMs
        }
        finalizeSeek(seek, cancelled = false)
        currentSeek = null
    }

    private fun recordSeekProcessingComplete() {
        val seek = currentSeek ?: return
        if (seek.processingCompleteMs == 0L) {
            seek.processingCompleteMs = System.currentTimeMillis()
            // If decryption wasn't separately tracked, approximate it
            if (seek.decryptionCompleteMs == 0L) {
                seek.decryptionCompleteMs = seek.processingCompleteMs
            }
        }
    }

    private fun recordSeekDecryptionComplete() {
        val seek = currentSeek ?: return
        if (seek.decryptionCompleteMs == 0L) {
            seek.decryptionCompleteMs = System.currentTimeMillis()
        }
    }

    private fun recordSeekPlaybackStart() {
        val seek = currentSeek ?: return
        if (seek.playbackStartMs == 0L) {
            seek.playbackStartMs = System.currentTimeMillis()
            seekHandler.removeCallbacks(seekFinalizeRunnable)
            finalizeSeek(seek, cancelled = false)
            currentSeek = null
        }
    }

    private fun finalizeSeek(seek: SeekTiming, cancelled: Boolean) {
        lifecycleScope.launch(Dispatchers.IO) {
            writeSeekLogToFile(seek, cancelled)
        }
    }

    private fun writeSeekLogToFile(seek: SeekTiming, cancelled: Boolean) {
        val sid = seek.seekId
        val tf = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
        val sb = StringBuilder()

        val isCacheHit = seek.networkRequestMs == 0L
        val cacheLabel = if (isCacheHit) "Cache Hit" else "Cache Miss"

        // Header
        sb.append("## AWS (").append(currentStreamTag).append(") — Asset ")
            .append(currentAssetId).append(" (").append(cacheLabel).append(")\n\n")

        // Events
        sb.append("Seek started:         ").append(tf.format(java.util.Date(seek.seekStartMs))).append(" (T+0 ms)\n")

        if (!isCacheHit) {
            val d = seek.networkRequestMs - seek.seekStartMs
            sb.append("Network request:      ").append(tf.format(java.util.Date(seek.networkRequestMs))).append(" (T+").append(d).append(" ms)\n")
            val d2 = seek.dataReceivedMs - seek.seekStartMs
            sb.append("Data received:        ").append(tf.format(java.util.Date(seek.dataReceivedMs))).append(" (T+").append(d2).append(" ms)\n")
        } else {
            sb.append("Network request:      Not Required (Cached)\n")
            sb.append("Data received:        Not Required (Cached)\n")
        }

        if (seek.playbackStartMs > 0) {
            val d = seek.playbackStartMs - seek.seekStartMs
            sb.append("Playback started:     ").append(tf.format(java.util.Date(seek.playbackStartMs))).append(" (T+").append(d).append(" ms)\n")
        }

        // Phase metrics
        val total = if (seek.playbackStartMs > 0) seek.playbackStartMs - seek.seekStartMs else -1L
        val reqLat = if (seek.networkRequestMs > 0) seek.networkRequestMs - seek.seekStartMs else 0L
        val xfer = if (seek.dataReceivedMs > 0 && seek.networkRequestMs > 0)
            seek.dataReceivedMs - seek.networkRequestMs else 0L
        val postDl = if (seek.dataReceivedMs > 0 && seek.playbackStartMs > 0)
            seek.playbackStartMs - seek.dataReceivedMs
        else if (seek.playbackStartMs > 0)
            seek.playbackStartMs - seek.seekStartMs
        else 0L

        sb.append("\nRequest latency:      ").append(reqLat).append(" ms\n")
        sb.append("Transfer time:        ").append(xfer).append(" ms\n")
        sb.append("Post-download delay:  ").append(postDl).append(" ms\n")
        sb.append("Total seek time:      ").append(total).append(" ms\n\n")

        val logEntry = sb.toString()
        try { seekLogFile.appendText(logEntry) } catch (_: Exception) {}
        android.util.Log.d("SEEKING_ONLY", logEntry.trimEnd())

        val msg = "[" + currentStreamTag + "] [" + currentAssetId + "] Seek #" + sid + " complete in " + total + "ms"
        addLogEntry("SEEK", msg)
    }

    override fun onDestroy() {
        super.onDestroy()
        player?.release()
        cache?.release()
        databaseProvider?.close()
    }

    private data class VideoAssetInfo(
        val streamUrl: String,
        val isDrm: Boolean,
        val contentProtection: String?,
        val drmLicenseUrl: String?,
        val subtitleTracks: List<MediaItem.SubtitleConfiguration>
    )
}

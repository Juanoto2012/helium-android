package com.example.notifications

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.util.Base64
import androidx.core.app.NotificationManagerCompat
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class MediaPlaybackInfo(
    val title: String,
    val artist: String,
    val album: String,
    val artworkUrl: String,
    val isPlaying: Boolean,
    val durationMs: Long,
    val positionMs: Long,
    val playbackRate: Float,
    val fallbackFavicon: Bitmap? = null
)

sealed interface MediaControlCommand {
    data object Play : MediaControlCommand
    data object Pause : MediaControlCommand
    data object Toggle : MediaControlCommand
    data object Next : MediaControlCommand
    data object Previous : MediaControlCommand
    data object Stop : MediaControlCommand
    data class SeekTo(val positionMs: Long) : MediaControlCommand
}

/**
 * Native Android Media Player integration using platform MediaSession + Notification.MediaStyle.
 * Displays album art, title, artist, interactive seek bar, and transport controls in the
 * notification shade, lock screen, Quick Settings media carousel, and Bluetooth devices
 * without adding any external media dependencies.
 */
class HeliumMediaSessionManager(
    private val context: Context,
    private val onCommand: (MediaControlCommand) -> Unit
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var mediaSession: MediaSession? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var artworkJob: Job? = null

    private var currentTitle = ""
    private var currentArtist = ""
    private var currentAlbum = ""
    private var currentArtworkUrl = ""
    private var currentArtworkBitmap: Bitmap? = null
    private var currentDurationMs = -1L
    private var currentPositionMs = 0L
    private var currentPlaybackRate = 1f
    private var currentIsPlaying = false
    private var sessionActive = false
    private var lastNotificationPostMs = 0L

    private val artworkCache = object : LinkedHashMap<String, Bitmap>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean = size > 6
    }

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (currentIsPlaying) {
                    hasAudioFocus = false
                    onCommand(MediaControlCommand.Pause)
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
            }
        }
    }

    private fun ensureSession(): MediaSession {
        mediaSession?.let { return it }
        return MediaSession(appContext, "HeliumMediaSession").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    requestAudioFocus()
                    onCommand(MediaControlCommand.Play)
                }

                override fun onPause() {
                    onCommand(MediaControlCommand.Pause)
                }

                override fun onSkipToNext() {
                    onCommand(MediaControlCommand.Next)
                }

                override fun onSkipToPrevious() {
                    onCommand(MediaControlCommand.Previous)
                }

                override fun onSeekTo(pos: Long) {
                    val clamped = if (currentDurationMs > 0L) pos.coerceIn(0L, currentDurationMs) else pos.coerceAtLeast(0L)
                    currentPositionMs = clamped
                    updatePlaybackState()
                    onCommand(MediaControlCommand.SeekTo(clamped))
                }

                override fun onStop() {
                    onCommand(MediaControlCommand.Stop)
                }
            })
            val sessionIntent = Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            }
            setSessionActivity(
                PendingIntent.getActivity(
                    appContext,
                    HeliumNotificationHelper.NOTIFICATION_ID_MEDIA,
                    sessionIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            mediaSession = this
        }
    }

    fun update(info: MediaPlaybackInfo) {
        val cleanedTitle = cleanMediaTitle(info.title).ifBlank { currentTitle.ifBlank { "Helium Media" } }
        val cleanedArtist = info.artist.trim().ifBlank { info.album.trim().ifBlank { currentArtist } }
        val cleanedAlbum = info.album.trim().ifBlank { currentAlbum }

        val metadataChanged = cleanedTitle != currentTitle ||
            cleanedArtist != currentArtist ||
            cleanedAlbum != currentAlbum ||
            (info.durationMs > 0L && info.durationMs != currentDurationMs)
        val playingStateChanged = info.isPlaying != currentIsPlaying || !sessionActive

        currentTitle = cleanedTitle
        currentArtist = cleanedArtist
        currentAlbum = cleanedAlbum
        if (info.durationMs > 0L) {
            currentDurationMs = info.durationMs
        } else if (metadataChanged && info.durationMs <= 0L) {
            currentDurationMs = -1L
        }
        currentPositionMs = info.positionMs.coerceAtLeast(0L).let { pos ->
            if (currentDurationMs > 0L) pos.coerceAtMost(currentDurationMs) else pos
        }
        currentPlaybackRate = info.playbackRate.takeIf { it.isFinite() && it > 0f } ?: 1f
        currentIsPlaying = info.isPlaying

        val session = ensureSession()
        if (!sessionActive) {
            session.isActive = true
            sessionActive = true
        }
        if (currentIsPlaying) {
            requestAudioFocus()
        }

        val normalizedArtUrl = info.artworkUrl.trim()
        if (normalizedArtUrl.isNotEmpty() && normalizedArtUrl != currentArtworkUrl) {
            currentArtworkUrl = normalizedArtUrl
            val cached = artworkCache[normalizedArtUrl]
            if (cached != null && !cached.isRecycled) {
                currentArtworkBitmap = cached
                publishMetadataAndNotification(forceNotification = true)
            } else {
                // Immediately show placeholder/favicon while artwork loads
                if (currentArtworkBitmap == null || currentArtworkBitmap?.isRecycled == true) {
                    currentArtworkBitmap = buildFallbackArtwork(info.fallbackFavicon)
                }
                publishMetadataAndNotification(forceNotification = true)
                fetchArtworkAsync(normalizedArtUrl, info.fallbackFavicon)
            }
        } else {
            if (currentArtworkBitmap == null || currentArtworkBitmap?.isRecycled == true) {
                currentArtworkBitmap = buildFallbackArtwork(info.fallbackFavicon)
            }
            if (metadataChanged) {
                publishMetadataAndNotification(forceNotification = playingStateChanged)
            } else {
                updatePlaybackState()
                val now = System.currentTimeMillis()
                if (playingStateChanged || now - lastNotificationPostMs > 15_000L) {
                    postMediaNotification(session)
                }
            }
        }
    }

    fun handleAction(action: String) {
        when (action) {
            HeliumNotificationHelper.ACTION_MEDIA_TOGGLE -> {
                if (currentIsPlaying) {
                    onCommand(MediaControlCommand.Pause)
                } else {
                    requestAudioFocus()
                    onCommand(MediaControlCommand.Play)
                }
            }
            HeliumNotificationHelper.ACTION_MEDIA_PREV -> onCommand(MediaControlCommand.Previous)
            HeliumNotificationHelper.ACTION_MEDIA_NEXT -> onCommand(MediaControlCommand.Next)
            HeliumNotificationHelper.ACTION_MEDIA_STOP -> {
                onCommand(MediaControlCommand.Stop)
                clear()
            }
        }
    }

    fun clear() {
        artworkJob?.cancel()
        artworkJob = null
        currentIsPlaying = false
        sessionActive = false
        currentTitle = ""
        currentArtist = ""
        currentAlbum = ""
        currentArtworkUrl = ""
        currentArtworkBitmap = null
        currentDurationMs = -1L
        currentPositionMs = 0L
        abandonAudioFocus()
        mediaSession?.let { session ->
            runCatching {
                session.setPlaybackState(
                    PlaybackState.Builder()
                        .setState(PlaybackState.STATE_STOPPED, 0L, 0f)
                        .build()
                )
                session.isActive = false
            }
        }
        HeliumNotificationHelper.cancelMediaNotification(appContext)
    }

    fun release() {
        clear()
        mediaSession?.let { runCatching { it.release() } }
        mediaSession = null
        artworkCache.clear()
    }

    private fun publishMetadataAndNotification(forceNotification: Boolean) {
        val session = ensureSession()
        val metaBuilder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, currentTitle.ifBlank { "Helium Media" })
            .putString(MediaMetadata.METADATA_KEY_ARTIST, currentArtist)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, currentTitle.ifBlank { "Helium Media" })
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, currentArtist)
        if (currentAlbum.isNotBlank()) {
            metaBuilder.putString(MediaMetadata.METADATA_KEY_ALBUM, currentAlbum)
            metaBuilder.putString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION, currentAlbum)
        }
        if (currentDurationMs > 0L) {
            metaBuilder.putLong(MediaMetadata.METADATA_KEY_DURATION, currentDurationMs)
        }
        val art = currentArtworkBitmap?.takeIf { !it.isRecycled }
        if (art != null) {
            metaBuilder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art)
            metaBuilder.putBitmap(MediaMetadata.METADATA_KEY_ART, art)
        }
        runCatching { session.setMetadata(metaBuilder.build()) }
        updatePlaybackState()
        if (forceNotification || sessionActive) {
            postMediaNotification(session)
        }
    }

    private fun updatePlaybackState() {
        val session = mediaSession ?: return
        var actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_STOP or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_SKIP_TO_NEXT
        if (currentDurationMs > 0L) {
            actions = actions or PlaybackState.ACTION_SEEK_TO
        }
        val state = if (currentIsPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val speed = if (currentIsPlaying) currentPlaybackRate else 0f
        val playbackState = PlaybackState.Builder()
            .setActions(actions)
            .setState(state, currentPositionMs.coerceAtLeast(0L), speed)
            .build()
        runCatching { session.setPlaybackState(playbackState) }
    }

    @Suppress("DEPRECATION")
    private fun postMediaNotification(session: MediaSession) {
        if (!HeliumNotificationHelper.hasNotificationPermission(appContext)) return
        lastNotificationPostMs = System.currentTimeMillis()

        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        }
        val contentPi = PendingIntent.getActivity(
            appContext,
            HeliumNotificationHelper.NOTIFICATION_ID_MEDIA,
            openIntent,
            pendingFlags
        )

        fun actionPi(intentAction: String, reqOffset: Int): PendingIntent {
            val intent = Intent(appContext, HeliumNotificationReceiver::class.java).apply {
                action = intentAction
            }
            return PendingIntent.getBroadcast(
                appContext,
                HeliumNotificationHelper.NOTIFICATION_ID_MEDIA + reqOffset,
                intent,
                pendingFlags
            )
        }

        val prevAction = Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(appContext, R.drawable.ic_skip_previous),
            "Previous",
            actionPi(HeliumNotificationHelper.ACTION_MEDIA_PREV, 1)
        ).build()

        val toggleAction = Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(
                appContext,
                if (currentIsPlaying) R.drawable.ic_pause else R.drawable.ic_play
            ),
            if (currentIsPlaying) "Pause" else "Play",
            actionPi(HeliumNotificationHelper.ACTION_MEDIA_TOGGLE, 2)
        ).build()

        val nextAction = Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(appContext, R.drawable.ic_skip_next),
            "Next",
            actionPi(HeliumNotificationHelper.ACTION_MEDIA_NEXT, 3)
        ).build()

        val closeAction = Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(appContext, R.drawable.ic_close),
            "Close",
            actionPi(HeliumNotificationHelper.ACTION_MEDIA_STOP, 4)
        ).build()

        val mediaStyle = Notification.MediaStyle()
            .setMediaSession(session.sessionToken)
            .setShowActionsInCompactView(0, 1, 2)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(appContext, HeliumNotificationHelper.CHANNEL_MEDIA)
        } else {
            Notification.Builder(appContext)
        }

        val subtitle = currentArtist.ifBlank { if (currentIsPlaying) "Playing" else "Paused" }
        builder
            .setSmallIcon(if (currentIsPlaying) R.drawable.ic_play else R.drawable.ic_pause)
            .setContentTitle(currentTitle.ifBlank { "Helium Media" })
            .setContentText(subtitle)
            .setSubText(currentAlbum.takeIf { it.isNotBlank() && !it.equals(subtitle, ignoreCase = true) })
            .setContentIntent(contentPi)
            .setDeleteIntent(actionPi(HeliumNotificationHelper.ACTION_MEDIA_STOP, 4))
            .setOngoing(currentIsPlaying)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setStyle(mediaStyle)
            .addAction(prevAction)
            .addAction(toggleAction)
            .addAction(nextAction)
            .addAction(closeAction)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setColorized(false)
        }
        currentArtworkBitmap?.takeIf { !it.isRecycled }?.let { art ->
            builder.setLargeIcon(art)
        }

        runCatching {
            NotificationManagerCompat.from(appContext)
                .notify(HeliumNotificationHelper.NOTIFICATION_ID_MEDIA, builder.build())
        }
    }

    private fun fetchArtworkAsync(artUrl: String, fallbackFavicon: Bitmap?) {
        artworkJob?.cancel()
        artworkJob = scope.launch {
            val bitmap = withContext(Dispatchers.IO) { downloadOrDecodeArtwork(artUrl) }
            if (currentArtworkUrl != artUrl || !sessionActive) return@launch
            if (bitmap != null) {
                artworkCache[artUrl] = bitmap
                currentArtworkBitmap = bitmap
                publishMetadataAndNotification(forceNotification = true)
            } else if (fallbackFavicon != null && currentArtworkBitmap == null) {
                currentArtworkBitmap = buildFallbackArtwork(fallbackFavicon)
                publishMetadataAndNotification(forceNotification = true)
            }
        }
    }

    private fun downloadOrDecodeArtwork(rawUrl: String): Bitmap? {
        if (rawUrl.startsWith("data:image/", ignoreCase = true)) {
            return runCatching {
                val base64Part = rawUrl.substringAfter("base64,", "")
                if (base64Part.isEmpty() || base64Part.length > 3_500_000) return null
                val bytes = Base64.decode(base64Part, Base64.DEFAULT)
                decodeDownsampledBitmap(bytes, MAX_ARTWORK_SIZE_PX)
            }.getOrNull()
        }
        if (!rawUrl.startsWith("https://", ignoreCase = true) && !rawUrl.startsWith("http://", ignoreCase = true)) {
            return null
        }
        var conn: HttpURLConnection? = null
        return try {
            var currentUrl = rawUrl
            var redirects = 0
            while (true) {
                val parsed = URL(currentUrl)
                val scheme = parsed.protocol.lowercase()
                if (scheme != "https" && scheme != "http") return null
                val opened = (parsed.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 6000
                    instanceFollowRedirects = false
                    setRequestProperty("Accept", "image/*")
                }
                conn = opened
                val code = opened.responseCode
                if (code in 300..399) {
                    val loc = opened.getHeaderField("Location")
                    opened.disconnect()
                    conn = null
                    if (loc.isNullOrBlank() || redirects >= 3) return null
                    currentUrl = URL(parsed, loc).toString()
                    redirects++
                    continue
                }
                if (code !in 200..299) return null
                break
            }
            val activeConn = conn ?: return null
            val bytes = activeConn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(buf)
                    if (read == -1) break
                    total += read
                    if (total > MAX_ARTWORK_BYTES) return null
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            }
            decodeDownsampledBitmap(bytes, MAX_ARTWORK_SIZE_PX)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun decodeDownsampledBitmap(bytes: ByteArray, maxSizePx: Int): Bitmap? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > maxSizePx * 2 || bounds.outHeight / sample > maxSizePx * 2) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val maxDim = maxOf(decoded.width, decoded.height)
        return if (maxDim > maxSizePx) {
            val scale = maxSizePx.toFloat() / maxDim.toFloat()
            val scaled = Bitmap.createScaledBitmap(
                decoded,
                (decoded.width * scale).toInt().coerceAtLeast(1),
                (decoded.height * scale).toInt().coerceAtLeast(1),
                true
            )
            if (scaled !== decoded) decoded.recycle()
            scaled
        } else {
            decoded
        }
    }

    private fun buildFallbackArtwork(favicon: Bitmap?): Bitmap? {
        val size = 256
        if (favicon != null && !favicon.isRecycled) {
            return runCatching {
                val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                canvas.drawColor(0xFF1F2330.toInt())
                val pad = 56
                val dst = Rect(pad, pad, size - pad, size - pad)
                canvas.drawBitmap(favicon, null, dst, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
                bmp
            }.getOrNull()
        }
        return runCatching {
            val logo = BitmapFactory.decodeResource(appContext.resources, R.drawable.helium_logo)
            if (logo != null) {
                val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                canvas.drawColor(0xFF1B1F2A.toInt())
                val pad = 48
                val dst = Rect(pad, pad, size - pad, size - pad)
                canvas.drawBitmap(logo, null, dst, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
                logo.recycle()
                bmp
            } else {
                null
            }
        }.getOrNull()
    }

    private fun cleanMediaTitle(raw: String): String {
        var title = raw.trim()
        val suffixes = listOf(
            " - YouTube Music",
            " - YouTube",
            " | YouTube",
            " - SoundCloud",
            " | Spotify",
            " - Twitch"
        )
        for (suffix in suffixes) {
            if (title.endsWith(suffix, ignoreCase = true) && title.length > suffix.length + 2) {
                title = title.dropLast(suffix.length).trim()
                break
            }
        }
        return title
    }

    @Suppress("DEPRECATION")
    private fun requestAudioFocus() {
        if (hasAudioFocus) return
        val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val req = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(audioFocusListener)
                .build()
                .also { audioFocusRequest = it }
            audioManager.requestAudioFocus(req)
        } else {
            audioManager.requestAudioFocus(
                audioFocusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            )
        }
        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    @Suppress("DEPRECATION")
    private fun abandonAudioFocus() {
        if (!hasAudioFocus) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
        } else {
            runCatching { audioManager.abandonAudioFocus(audioFocusListener) }
        }
        hasAudioFocus = false
    }

    companion object {
        private const val MAX_ARTWORK_SIZE_PX = 512
        private const val MAX_ARTWORK_BYTES = 2_500_000
    }
}

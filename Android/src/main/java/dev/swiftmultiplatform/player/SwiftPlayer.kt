/*
 * Copyright 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
// Modified for SwiftMultiplatform: the Kotlin half of ExoPlayerEngine.android.swift.
@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.swiftmultiplatform.player

import android.app.Activity
import android.app.Application
import android.app.PictureInPictureParams
import android.app.UiModeManager
import android.content.ComponentCallbacks
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.MediaCodecList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Rational
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.session.MediaSession
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID

internal tailrec fun Context.activity(): Activity? = this as? Activity ?: (this as? ContextWrapper)?.baseContext?.activity()

/**
 * One Swift player engine. As Media3's guide says, the ExoPlayer is made when the activity starts and released when it stops
 * (unless it plays in the background), and goes on from where it was. Main thread only.
 */
class SwiftPlayer(private val context: Context, private val withSession: Boolean, private val background: Boolean, private val pip: Boolean,
                  private val loops: Boolean, private var muted: Boolean) {
    interface Listener {
        fun onState(state: Int, playWhenReady: Boolean, position: Long, duration: Long, buffered: Long, speed: Float, width: Int, height: Int, fullScreen: Boolean, error: String)
        /** Comes before [onTracks], a line for each of its lines. */
        fun onTrackDetails(details: String)
        fun onTracks(tracks: String)
        /** A subtitle that is a picture (PGS, VobSub, DVB); all of them come before the [onCue] they belong to. [place]: x, y, width and height as
         *  parts of the canvas they were made for, then the canvas's size in pixels. */
        fun onCuePicture(bitmap: Bitmap, place: String)
        fun onCue(text: String)
        fun onPictureInPicture(on: Boolean)
        /** Only after [setStats], about once a second: a line for each value that is known, its name and the value with a tab between. */
        fun onStats(text: String)
    }

    private val activity = context.activity()
    private val main = Handler(Looper.getMainLooper())
    private var listener: Listener? = null
    private var player: ExoPlayer? = null
    private var session: MediaSession? = null
    private var surface: PlayerSurface? = null
    /// The surfaces that asked for this player, the last one shown: when it leaves, the one before it has the picture again.
    private val surfaces = ArrayList<PlayerSurface>()
    // What a new ExoPlayer starts from.
    private var item: MediaItem? = null
    private var headers = mapOf<String, String>()
    private var builtWith = mapOf<String, String>()
    private var position = 0L
    private var playWhenReady = true
    private var speed = 1f
    private var volume = 1f
    private var selection: TrackSelectionParameters? = null
    private var fullScreen = false
    private var orientationBefore = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    /** Full screen turned an upright screen on its side. */
    private var turnedScreen = false
    /** Ends the wait for the screen to be upright again, and puts back what the app asked for. */
    private var putBackOrientation: (() -> Unit)? = null
    private var released = false
    private var stopped = false
    // 0: as Media3 has them.
    private var bufferBytes = 0
    private var backBufferMs = 0
    private var sessionGoesBack = true
    private var builtFor: Uri = Uri.EMPTY

    private val tick = object : Runnable {
        override fun run() {
            report()
            // Watched, the numbers go on while it is paused too, a second apart.
            if (player?.isPlaying == true || player?.playbackState == Player.STATE_BUFFERING) main.postDelayed(this, 250)
            else if (watched && player != null) main.postDelayed(this, 1000)
        }
    }

    // What Media3 tells anyway, noted as it comes. Nothing is asked for until someone watches. No address is kept.
    private var watched = false
    private var statsSent = 0L
    private var openedAt = 0L
    private var loadingMs: Long? = null
    private var firstPictureMs: Long? = null
    private var droppedFrames = 0
    private var bandwidth: Long? = null
    private var loadMs: Long? = null
    private var mediaMs: Long? = null
    private var openRequests = 0
    private var loadErrors = 0
    private var videoFormat: Format? = null
    private var audioFormat: Format? = null
    private var decoder: String? = null
    private var hardware: Boolean? = null
    private fun forgetStats() {
        droppedFrames = 0; bandwidth = null; loadMs = null; mediaMs = null; openRequests = 0; loadErrors = 0
        videoFormat = null; audioFormat = null; decoder = null; hardware = null
    }
    private val analytics = object : AnalyticsListener {
        override fun onDroppedVideoFrames(time: AnalyticsListener.EventTime, count: Int, elapsedMs: Long) { droppedFrames += count }
        override fun onBandwidthEstimate(time: AnalyticsListener.EventTime, totalLoadTimeMs: Int, totalBytesLoaded: Long, bitrateEstimate: Long) { bandwidth = bitrateEstimate }
        override fun onLoadStarted(time: AnalyticsListener.EventTime, info: LoadEventInfo, data: MediaLoadData, retryCount: Int) { openRequests++ }
        override fun onLoadCompleted(time: AnalyticsListener.EventTime, info: LoadEventInfo, data: MediaLoadData) {
            done()
            if (data.dataType != C.DATA_TYPE_MEDIA || data.trackType == C.TRACK_TYPE_TEXT) return
            loadMs = info.loadDurationMs
            mediaMs = if (data.mediaStartTimeMs != C.TIME_UNSET && data.mediaEndTimeMs != C.TIME_UNSET) data.mediaEndTimeMs - data.mediaStartTimeMs else null
        }
        override fun onLoadCanceled(time: AnalyticsListener.EventTime, info: LoadEventInfo, data: MediaLoadData) { done() }
        override fun onLoadError(time: AnalyticsListener.EventTime, info: LoadEventInfo, data: MediaLoadData, error: IOException, wasCanceled: Boolean) { done(); loadErrors++ }
        private fun done() { if (openRequests > 0) openRequests-- }
        override fun onVideoInputFormatChanged(time: AnalyticsListener.EventTime, format: Format, reuse: DecoderReuseEvaluation?) { videoFormat = format }
        override fun onAudioInputFormatChanged(time: AnalyticsListener.EventTime, format: Format, reuse: DecoderReuseEvaluation?) { audioFormat = format }
        override fun onVideoDecoderInitialized(time: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
            decoder = decoderName; hardware = null
        }
        override fun onRenderedFirstFrame(time: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
            val known = loadingMs ?: return
            if (firstPictureMs == null) firstPictureMs = SystemClock.elapsedRealtime() - openedAt - known
        }
    }
    /** Whether someone reads the numbers. */
    fun setStats(on: Boolean) {
        watched = on
        statsSent = 0
        main.removeCallbacks(tick); tick.run()
    }
    /** Asked of the system once for each decoder, and only while watched. Android 10 tells it. */
    private fun isHardware(name: String): Boolean? = if (Build.VERSION.SDK_INT < 29) null
        else MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.firstOrNull { it.name == name }?.isHardwareAccelerated
    private fun sendStats(p: ExoPlayer) {
        val now = SystemClock.elapsedRealtime()
        if (now - statsSent < 900) return
        statsSent = now
        val text = StringBuilder()
        fun put(name: String, value: Any?) { if (value != null) text.append(name).append('\t').append(value.toString().replace('\t', ' ').replace('\n', ' ')).append('\n') }
        p.videoDecoderCounters?.let { it.ensureUpdated(); put("dropped", it.droppedBufferCount); put("rendered", it.renderedOutputBufferCount) } ?: put("dropped", droppedFrames)
        put("bandwidth", bandwidth)
        put("loadMs", loadMs); put("mediaMs", mediaMs)
        put("openRequests", openRequests); put("errors", loadErrors)
        put("loadingMs", loadingMs); put("firstPictureMs", firstPictureMs)
        videoFormat?.let {
            put("videoBitrate", it.bitrate.takeIf { b -> b != Format.NO_VALUE }); put("videoCodecs", it.codecs); put("videoMime", it.sampleMimeType)
            put("frameRate", it.frameRate.takeIf { rate -> rate > 0 })
        }
        audioFormat?.let { put("audioBitrate", it.bitrate.takeIf { b -> b != Format.NO_VALUE }); put("audioCodecs", it.codecs); put("audioMime", it.sampleMimeType) }
        decoder?.let { if (hardware == null) hardware = isHardware(it); put("decoder", it); put("hardware", hardware?.let { h -> if (h) 1 else 0 }) }
        listener?.onStats(text.toString())
    }
    private val events = object : Player.Listener {
        override fun onEvents(p: Player, events: Player.Events) {
            main.removeCallbacks(tick); tick.run()
            if (events.containsAny(Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_VIDEO_SIZE_CHANGED)) { surface?.playing(p.isPlaying); updatePip() }
        }
        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
            if (loadingMs == null && !tracks.isEmpty) loadingMs = SystemClock.elapsedRealtime() - openedAt
            listener?.onTrackDetails(details(tracks)); listener?.onTracks(describe(tracks))
        }
        override fun onCues(cues: CueGroup) {
            cues.cues.forEach { cue -> cue.bitmap?.let { b -> place(cue, b)?.let { listener?.onCuePicture(b, it) } } }
            listener?.onCue(cues.cues.mapNotNull { it.text?.toString() }.joinToString("\n"))
        }
        override fun onVideoSizeChanged(size: VideoSize) { surface?.videoSize(size) }
    }
    private val lifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(a: Activity) { if (a === activity) { stopped = false; if (player == null && item != null) build() } }
        override fun onActivityStopped(a: Activity) { if (a === activity && !background) { stopped = true; stop() } }
        override fun onActivityDestroyed(a: Activity) { if (a === activity) release() }
        override fun onActivityCreated(a: Activity, state: Bundle?) {}
        override fun onActivityResumed(a: Activity) {}
        override fun onActivityPaused(a: Activity) {}
        override fun onActivitySaveInstanceState(a: Activity, state: Bundle) {}
    }

    init { activity?.application?.registerActivityLifecycleCallbacks(lifecycle) }

    fun setListener(l: Listener) { listener = l }

    /** For the next ExoPlayer made: call it before [open]. 0 leaves a value as Media3 has it. */
    fun setBuffers(bytes: Int, backMs: Int) { bufferBytes = bytes; backBufferMs = backMs }

    /** Whether media keys, Assistant and the notification may go back in the video. For the next session made: call it before [open]. */
    /** Also while it plays. */
    fun setSessionGoesBack(on: Boolean) {
        if (on == sessionGoesBack) return
        sessionGoesBack = on
        val s = session ?: return
        s.player = player?.let(::forSession) ?: return
        // Those that are connected already were told what they may do.
        for (c in s.connectedControllers) s.setAvailableCommands(c, MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS, ForwardOnlyPlayer.commands(on))
    }
    private fun forSession(p: Player): Player = if (sessionGoesBack) p else ForwardOnlyPlayer(p)

    /** [headers] and [subtitles]: a line each, parts with tabs between. */
    fun open(url: String, headers: String, startMs: Long, title: String, mimeType: String, subtitles: String) {
        if (released) return
        this.headers = headers.split('\n').filter { '\t' in it }.associate { it.substringBefore('\t') to it.substringAfter('\t') }
        val extra = subtitles.split('\n').map { it.split('\t') }.filter { it.size == 4 }.map { (u, mime, language, label) ->
            MediaItem.SubtitleConfiguration.Builder(uri(u)).setMimeType(mime)
                .setLanguage(language.ifEmpty { null }).setLabel(label.ifEmpty { null }).build()
        }
        item = MediaItem.Builder().setUri(uri(url)).setMimeType(mimeType.ifEmpty { null }).setSubtitleConfigurations(extra)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title.ifEmpty { null }).build()).build()
        position = startMs; playWhenReady = true; selection = null
        forgetStats(); openedAt = SystemClock.elapsedRealtime(); loadingMs = null; firstPictureMs = null
        listener?.onTracks(""); listener?.onCue("")
        // The headers belong to the data source: with others it takes another player. A session shows its player's item, so it stays, and with
        // it the service: Android lets no app start one from the background, where a playlist goes on to its next item.
        val p = player
        if (p != null && this.headers == builtWith && (this.headers.isEmpty() || !ScopedHttpDataSource.leavesServer(builtFor, uri(url)))) {
            p.trackSelectionParameters = TrackSelectionParameters.DEFAULT
            p.setMediaItem(item!!, position); p.playWhenReady = true; p.prepare()
        } else { dispose(); if (!stopped) build() }     // opened behind the app's back: built when it shows again
    }
    private fun uri(s: String): Uri = when {
        s.startsWith("asset:") && !s.startsWith("asset://") -> Uri.parse("asset:///" + s.removePrefix("asset:"))
        s.startsWith("/") -> Uri.fromFile(File(s))
        else -> Uri.parse(s)
    }

    private fun build() {
        val item = item ?: return
        // Headers (a login token, perhaps) are for the video's own server, not for one that a redirect or a playlist names.
        builtFor = item.localConfiguration?.uri ?: Uri.EMPTY
        val http = if (headers.isEmpty()) DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
            else ScopedHttpDataSource.Factory().setGrantedFor(builtFor).setAllowCrossProtocolRedirects(true).setDefaultRequestProperties(headers)
        val builder = ExoPlayer.Builder(context).setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(context, http)))
        if (bufferBytes > 0 || backBufferMs > 0) {
            val load = DefaultLoadControl.Builder()
            if (bufferBytes > 0) load.setTargetBufferBytes(bufferBytes)
            if (backBufferMs > 0) load.setBackBuffer(backBufferMs, /* retainBackBufferFromKeyframe = */ true)
            builder.setLoadControl(load.build())
        }
        val p = builder.build()
        // Audio focus, and a pause when the headphones are pulled out.
        sound(p)
        if (loops) p.repeatMode = Player.REPEAT_MODE_ONE
        builtWith = headers
        p.setHandleAudioBecomingNoisy(true)
        if (background) p.setWakeMode(C.WAKE_MODE_NETWORK)
        p.addListener(events)
        p.addAnalyticsListener(analytics)
        selection?.let { p.trackSelectionParameters = it }
        p.setMediaItem(item, position); p.setPlaybackSpeed(speed); p.playWhenReady = playWhenReady; p.prepare()
        player = p
        surface?.let { p.setVideoSurfaceView(it.view) }
        if (withSession) {
            val s = MediaSession.Builder(context, forSession(p)).setId("compose-${UUID.randomUUID()}").setCallback(ForwardOnlyPlayer.Callback { sessionGoesBack }).build()
            session = s
            if (background) { PlaybackService.sessions.add(s); context.startService(Intent(context, PlaybackService::class.java)) }
        }
        tick.run()
    }
    private fun stop() {
        player?.let { position = it.currentPosition; playWhenReady = it.playWhenReady; selection = it.trackSelectionParameters }
        dispose()
    }
    private fun dispose() {
        main.removeCallbacks(tick)
        session?.let {
            // The service goes with the last player that plays in the background.
            if (PlaybackService.sessions.remove(it) && PlaybackService.sessions.isEmpty()) context.stopService(Intent(context, PlaybackService::class.java))
            it.release()
        }
        session = null
        player?.release(); player = null
        openRequests = 0
        surface?.playing(false)
    }
    fun release() {
        if (released) return
        if (fullScreen) setFullScreen(false)
        released = true; item = null
        dispose(); updatePip()
        surfaces.forEach { it.player = null }; surfaces.clear(); surface = null
        listener = null
        activity?.application?.unregisterActivityLifecycleCallbacks(lifecycle)
    }

    fun play() {
        playWhenReady = true
        player?.let { if (it.playbackState == Player.STATE_ENDED) it.seekTo(0); if (it.playbackState == Player.STATE_IDLE) it.prepare(); it.play() }
    }
    fun pause() { playWhenReady = false; player?.pause() }
    fun seekTo(ms: Long) { position = ms; player?.seekTo(ms); report() }
    /** To the picture nearest to [ms] that stands on its own (a keyframe): it shows sooner. */
    fun seekNear(ms: Long) {
        position = ms
        // Only for this one: the system's controls seek with what is set.
        player?.let { it.setSeekParameters(SeekParameters.CLOSEST_SYNC); it.seekTo(ms); it.setSeekParameters(SeekParameters.EXACT) }
        report()
    }
    fun setVolume(volume: Float) { this.volume = volume; if (!muted) player?.volume = volume }
    fun setMuted(muted: Boolean) { this.muted = muted; player?.let { sound(it) } }
    /** Without sound it doesn't ask for the audio focus: another app's music, and other players here, go on. */
    private fun sound(p: ExoPlayer) {
        p.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), !muted)
        p.volume = if (muted) 0f else volume
    }
    fun setSpeed(speed: Float) { this.speed = speed; player?.setPlaybackSpeed(speed); report() }

    private fun report() {
        val p = player ?: return
        val size = p.videoSize
        val error: PlaybackException? = p.playerError
        if (watched) sendStats(p)
        listener?.onState(p.playbackState, p.playWhenReady, p.currentPosition, p.duration.let { if (it == C.TIME_UNSET || p.isCurrentMediaItemLive) 0 else it }, p.bufferedPosition,
            p.playbackParameters.speed, size.width, size.height, fullScreen, error?.let { it.cause?.message?.let { m -> "${it.errorCodeName}: $m" } ?: it.errorCodeName } ?: "")
    }

    /** Where a picture subtitle goes: its top left corner and size; null when it doesn't say how large it is. */
    private fun place(cue: Cue, bitmap: Bitmap): String? {
        if (cue.size == Cue.DIMEN_UNSET || cue.size <= 0f || bitmap.width == 0 || bitmap.height == 0) return null
        val canvasWidth = bitmap.width / cue.size
        // Without a height of its own the picture keeps its shape, on a 16:9 canvas.
        val canvasHeight = if (cue.bitmapHeight != Cue.DIMEN_UNSET && cue.bitmapHeight > 0f) bitmap.height / cue.bitmapHeight else canvasWidth * 9 / 16
        val height = bitmap.height / canvasHeight
        val x = if (cue.position == Cue.DIMEN_UNSET) (1 - cue.size) / 2 else cue.position - cue.size * part(cue.positionAnchor)
        val y = if (cue.line == Cue.DIMEN_UNSET || cue.lineType != Cue.LINE_TYPE_FRACTION) 0.95f - height else cue.line - height * part(cue.lineAnchor)
        return listOf(x, y, cue.size, height, canvasWidth, canvasHeight).joinToString("\t")
    }
    private fun part(anchor: Int) = when (anchor) { Cue.ANCHOR_TYPE_MIDDLE -> 0.5f; Cue.ANCHOR_TYPE_END -> 1f; else -> 0f }

    // Tracks: "group:track" is a track's id.
    private fun type(kind: Int) = when (kind) { 0 -> C.TRACK_TYPE_VIDEO; 1 -> C.TRACK_TYPE_AUDIO; else -> C.TRACK_TYPE_TEXT }
    /** The id [describe] gives, MIME type, codecs, channels, flags (1 default, 2 forced), the id in the file, 1 for a subtitle file of its own. */
    private fun details(tracks: androidx.media3.common.Tracks): String {
        // With subtitle files of their own Media3 puts "0:" before the ids of the video's tracks, "1:" and on before the files'.
        val merged = item?.localConfiguration?.subtitleConfigurations?.isNotEmpty() == true
        val lines = ArrayList<String>()
        tracks.groups.forEachIndexed { g, group ->
            for (t in 0 until group.length) {
                val f = group.getTrackFormat(t)
                val id = f.id ?: ""
                val source = if (merged) id.substringBefore(':', "").toIntOrNull() else null
                val flags = (if (f.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0) 1 else 0) or (if (f.selectionFlags and C.SELECTION_FLAG_FORCED != 0) 2 else 0)
                // Media3 hands subtitles on as cues; what they were stands in `codecs` then.
                val mime = if (f.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES) f.codecs ?: "" else f.sampleMimeType ?: ""
                lines += listOf("$g:$t", mime, f.codecs ?: "", if (f.channelCount > 0) f.channelCount else 0, flags,
                    if (source != null) id.substringAfter(':') else id, if ((source ?: 0) > 0) 1 else 0).joinToString("\t") { it.toString().replace('\t', ' ').replace('\n', ' ') }
            }
        }
        return lines.joinToString("\n")
    }
    private fun describe(tracks: androidx.media3.common.Tracks): String {
        val lines = ArrayList<String>()
        tracks.groups.forEachIndexed { g, group ->
            val kind = when (group.type) { C.TRACK_TYPE_VIDEO -> 0; C.TRACK_TYPE_AUDIO -> 1; C.TRACK_TYPE_TEXT -> 2; else -> return@forEachIndexed }
            for (t in 0 until group.length) {
                if (!group.isTrackSupported(t)) continue
                val f = group.getTrackFormat(t)
                val language = f.language?.takeIf { it != "und" } ?: ""
                val label = f.label ?: if (kind == 0 && f.height > 0) "${f.height}p" else if (language.isNotEmpty()) Locale.forLanguageTag(language).displayLanguage else "Track ${lines.size + 1}"
                lines += "$kind\t$g:$t\t$language\t${if (group.isTrackSelected(t)) 1 else 0}\t${label.replace('\t', ' ').replace('\n', ' ')}"
            }
        }
        return lines.joinToString("\n")
    }
    /** [id] null: subtitles off; for audio and video the player chooses again. */
    fun selectTrack(kind: Int, id: String?) {
        val p = player ?: return
        val type = type(kind)
        val b = p.trackSelectionParameters.buildUpon().clearOverridesOfType(type).setTrackTypeDisabled(type, id == null && type == C.TRACK_TYPE_TEXT)
        if (id != null) {
            val group = p.currentTracks.groups.getOrNull(id.substringBefore(':').toInt()) ?: return
            b.addOverride(TrackSelectionOverride(group.mediaTrackGroup, id.substringAfter(':').toInt()))
        }
        p.trackSelectionParameters = b.build()
    }

    // The surface the picture goes to.
    internal fun attach(s: PlayerSurface) {
        surfaces.remove(s); surfaces.add(s)
        if (surface !== s) show(s)
    }
    internal fun detach(s: PlayerSurface) {
        surfaces.remove(s)
        if (surface !== s) return
        player?.clearVideoSurfaceView(s.view)
        surface = null
        surfaces.lastOrNull()?.let { show(it) } ?: updatePip()
    }
    private fun show(s: PlayerSurface) {
        surface?.playing(false)
        surface = s
        player?.let { it.setVideoSurfaceView(s.view); s.videoSize(it.videoSize); s.playing(it.isPlaying) }
        updatePip()
    }

    // Picture in picture.
    fun supportsPictureInPicture() = pip && activity?.packageManager?.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) == true
    private fun pipParams(): PictureInPictureParams {
        val b = PictureInPictureParams.Builder()
        val size = player?.videoSize
        // Android takes nothing narrower or wider than 1:2.39 and 2.39:1.
        if (size != null && size.width > 0 && size.height > 0) b.setAspectRatio(Rational((size.width.toFloat() / size.height).coerceIn(0.42f, 2.38f).times(1000).toInt(), 1000))
        if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(player?.isPlaying == true && surface != null)
        return b.build()
    }
    private fun updatePip() { if (supportsPictureInPicture()) runCatching { activity?.setPictureInPictureParams(pipParams()) } }
    fun enterPictureInPicture() { if (supportsPictureInPicture()) runCatching { activity?.enterPictureInPictureMode(pipParams()) }.onFailure { android.util.Log.w("Compose", "No picture in picture", it) } }
    internal fun pictureInPicture(on: Boolean) { listener?.onPictureInPicture(on) }

    /**
     * A phone that lies flat tells Android no direction, so an app without a wish of its own would stay on its side.
     * Upright is asked for first, and what the app had comes back when the screen has turned, or after a second where it can't.
     */
    private fun turnUpright(a: Activity) {
        val before = orientationBefore
        val callbacks = object : ComponentCallbacks {
            override fun onConfigurationChanged(c: Configuration) { if (c.orientation == Configuration.ORIENTATION_PORTRAIT) putBackOrientation?.invoke() }
            @Deprecated("Deprecated in Java") override fun onLowMemory() {}
        }
        val late = Runnable { putBackOrientation?.invoke() }
        putBackOrientation = {
            putBackOrientation = null
            main.removeCallbacks(late)
            a.unregisterComponentCallbacks(callbacks)
            a.requestedOrientation = before
        }
        a.registerComponentCallbacks(callbacks)
        main.postDelayed(late, 1000)
        a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
    }

    fun setFullScreen(on: Boolean) {
        val a = activity ?: return
        if (on == fullScreen) return
        fullScreen = on
        val tv = a.getSystemService(UiModeManager::class.java).currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        if (Build.VERSION.SDK_INT >= 30) a.window.insetsController?.let {
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (on) it.hide(WindowInsets.Type.systemBars()) else it.show(WindowInsets.Type.systemBars())
        } else @Suppress("DEPRECATION") {
            val flags = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            a.window.decorView.let { it.systemUiVisibility = if (on) it.systemUiVisibility or flags else it.systemUiVisibility and flags.inv() }
        }
        val size = player?.videoSize
        if (!tv) {
            if (on) {
                // Back in before the screen was upright again: it still has to be turned at the end.
                val stillTurned = putBackOrientation != null
                putBackOrientation?.invoke()
                // Kept every time: leaving puts back what the app had, a lock of its own for one.
                orientationBefore = a.requestedOrientation
                turnedScreen = false
                if (size != null && size.width > size.height) {
                    turnedScreen = stillTurned || a.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
                    a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                }
            } else if (turnedScreen && a.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) turnUpright(a)
            else a.requestedOrientation = orientationBefore
        }
        if (player == null) listener?.onState(Player.STATE_IDLE, false, position, 0, 0, speed, 0, 0, on, "") else report()
    }
}

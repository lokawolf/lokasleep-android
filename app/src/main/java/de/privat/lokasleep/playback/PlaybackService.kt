// SPDX-License-Identifier: GPL-3.0-or-later
package de.privat.lokasleep.playback

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.AlarmManager
import android.content.Intent
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Resources
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.CommandButton
import androidx.media3.session.CustomCommandPendingIntentBuilder
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.MediaStyleNotificationHelper
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import de.privat.lokasleep.MainActivity
import de.privat.lokasleep.AppLanguage
import de.privat.lokasleep.playlistLabel
import de.privat.lokasleep.R
import de.privat.lokasleep.data.PlaylistProgress
import de.privat.lokasleep.data.Progress
import de.privat.lokasleep.data.ProgressStore
import de.privat.lokasleep.links.VideoLink
import de.privat.lokasleep.links.PlaylistLink
import de.privat.lokasleep.links.YoutubeLinks
import de.privat.lokasleep.source.AudioSource
import de.privat.lokasleep.source.SourceFailure
import de.privat.lokasleep.source.SourceProblem
import de.privat.lokasleep.source.YtDlpResolver
import de.privat.lokasleep.source.PlaylistResolver
import de.privat.lokasleep.source.PlaylistEntry
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private lateinit var engine: ExoPlayer
    private lateinit var session: MediaSession
    private lateinit var store: ProgressStore
    private lateinit var activity: PendingIntent
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val gate = StartGate()
    private var task: Future<*>? = null
    private var canceled = AtomicBoolean(false)
    private var wake: PowerManager.WakeLock? = null
    private var source: AudioSource? = null
    private var ready = false
    private var preparing = false
    private var loadingTitle: (Resources) -> String = { "" }
    private var ending = false
    private var sessionReleased = false
    private val timer = SleepTimer { SystemClock.elapsedRealtime() }
    private val playbackIntent = PlaybackIntent(timer)
    private var desiredPlayback: Boolean
        get() = playbackIntent.wanted
        set(value) { if (value) playbackIntent.start(explicit = true) else playbackIntent.pause() }
    private data class LoadedPlaylist(val id: String, val entries: List<PlaylistEntry>, val order: PlaylistOrder) {
        fun linkAt(position: Int, videoId: String) = VideoLink(videoId, playlistId = id, playlistIndex = position + 1)
    }
    private var playlist: LoadedPlaylist? = null
    private var playlistRevision = 0L
    private var sourcePlaylist: PlaylistProgress? = null
    private val sourcePlaylistPosition get() = sourcePlaylist?.index?.minus(1)
    private var playlistNote: Int? = null
    private var listGeneration = 0L
    private var listTask: Future<*>? = null
    private var listCanceled = AtomicBoolean(false)
    private lateinit var alarms: AlarmManager
    private var fadeWake: PowerManager.WakeLock? = null
    private val timerAlarm = AlarmManager.OnAlarmListener { updateTimer() }
    private var refreshed = false
    private var startedAt = 0L
    private var status = R.string.state_idle
    private var safeProblem = ""
    private lateinit var audioManager: AudioManager
    private val languagePreferences by lazy { AppLanguage.preferences(this) }
    private lateinit var appResources: Resources
    private val languageListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AppLanguage.KEY && !ending) {
            loadAppResources()
            updateNotificationChannel()
            session.setMediaButtonPreferences(listOf(endButton()))
            publish()
            triggerNotificationUpdate()
            Log.i(TAG, "app_language_changed trackId=${engine.currentMediaItem?.mediaId} positionMs=${engine.currentPosition} deadlineMs=${timer.deadline}")
        }
    }

    private fun loadAppResources() {
        appResources = (AppLanguage.selected(languagePreferences) ?: AppLanguage.GERMAN).resources(this)
    }

    private fun updateNotificationChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, appResources.getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW).apply {
                setSound(null, null); enableVibration(false)
            })
    }

    private fun endButton() = CommandButton.Builder(CommandButton.ICON_STOP)
        .setDisplayName(appResources.getString(R.string.end_session)).setSessionCommand(SessionCommand(END, Bundle.EMPTY))
        .setSlots(CommandButton.SLOT_FORWARD).setExtras(Bundle().apply {
            putInt(DefaultMediaNotificationProvider.COMMAND_KEY_COMPACT_VIEW_INDEX, 1)
        }).build()
    private val routeCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.any { it.isSink && it.type in setOf(AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_BLE_HEADSET) }) {
                desiredPlayback = false
                if (preparing) cancelPreparation() else engine.pause()
                Log.i(TAG, "headphone_route_removed paused=true")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        // Media3-Ausnahmen können Quell-URLs enthalten. Nur eigene sichere Diagnosen ausgeben.
        androidx.media3.common.util.Log.setLogLevel(androidx.media3.common.util.Log.LOG_LEVEL_OFF)
        loadAppResources()
        updateNotificationChannel()
        activity = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        engine = ExoPlayer.Builder(this).setUsePlatformDiagnostics(false)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true)
            .setHandleAudioBecomingNoisy(true).setWakeMode(C.WAKE_MODE_NETWORK)
            .setSeekBackIncrementMs(15000).setSeekForwardIncrementMs(30000)
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(15000, 45000, 1000, 2000).build()).build()
        store = ProgressStore(this)
        alarms = getSystemService(AlarmManager::class.java)
        audioManager = getSystemService(AudioManager::class.java)
        audioManager.registerAudioDeviceCallback(routeCallback, main)
        session = MediaSession.Builder(this, engine).setSessionActivity(activity)
            .setMediaButtonPreferences(listOf(endButton())).setCallback(object : MediaSession.Callback {
            override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
                val own = controller.uid == android.os.Process.myUid() && controller.packageName == packageName
                if (ending || (!own && !controller.isTrusted && !session.isMediaNotificationController(controller))) return MediaSession.ConnectionResult.reject()
                val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                commands.add(SessionCommand(END, Bundle.EMPTY))
                if (own) {
                    for (action in listOf(START, RESUME, CANCEL, TIMER, NEXT, PLAYLIST_PAGE, SELECT_TITLE)) {
                        commands.add(SessionCommand(action, Bundle.EMPTY))
                    }
                }
                // Externe Controller dürfen keine unaufgelösten URLs/Medienlisten einschleusen.
                val playerCommands = Player.Commands.Builder().addAllCommands()
                    .remove(Player.COMMAND_SET_MEDIA_ITEM).remove(Player.COMMAND_CHANGE_MEDIA_ITEMS)
                    .remove(Player.COMMAND_SET_VOLUME).remove(Player.COMMAND_ADJUST_DEVICE_VOLUME)
                    .remove(Player.COMMAND_SET_DEVICE_VOLUME).build()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller).setAvailableSessionCommands(commands.build())
                    .setAvailablePlayerCommands(playerCommands).build()
            }
            override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, command: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
                if (ending) return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
                if (command.customAction == END && (controller.isTrusted || session.isMediaNotificationController(controller) ||
                        (controller.uid == android.os.Process.myUid() && controller.packageName == packageName))) {
                    endSession("media_action")
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                if (controller.uid != android.os.Process.myUid() || controller.packageName != packageName) return Futures.immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
                when (command.customAction) {
                    START -> {
                        val input = YoutubeLinks.parseInput(args.getString("link").orEmpty())
                            ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                        if (!ready) return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
                        when (input) {
                            is PlaylistLink -> beginPlaylist(input.playlistId)
                            is VideoLink -> startVideo(input)
                        }
                    }
                    RESUME -> {
                        val last = store.current
                        if (!ready || last == null) return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
                        resume(last)
                    }
                    PLAYLIST_PAGE -> return Futures.immediateFuture(playlistPage(args))
                    SELECT_TITLE -> if (!selectTitle(args)) {
                        return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
                    }
                    CANCEL -> cancelPreparation()
                    NEXT -> advancePlaylist(args.getString("fromId"), args.getInt("fromPosition", -1), explicit = true)
                    TIMER -> {
                        val minutes = args.getInt("minutes", -1)
                        if (minutes !in 0..150) return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                        if (minutes == 0) timer.off() else timer.set(minutes)
                        Log.i(TAG, "timer_set minutes=$minutes deadlineMs=${timer.deadline}")
                        scheduleTimer(); updateTimer()
                    }
                    else -> return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            override fun onPlayerInteractionFinished(session: MediaSession, controller: MediaSession.ControllerInfo, commands: Player.Commands) {
                if (ending) return
                if (commands.contains(Player.COMMAND_STOP)) { endSession("media_stop_or_dismiss"); return }
                if (commands.contains(Player.COMMAND_PLAY_PAUSE)) {
                    desiredPlayback = engine.playWhenReady
                    if (!desiredPlayback && preparing) cancelPreparation()
                    updateTimer()
                }
                checkpoint(); publish()
            }
        }).build()
        val notificationContext = object : ContextWrapper(this) {
            override fun getResources(): Resources = appResources
        }
        setMediaNotificationProvider(DefaultMediaNotificationProvider(notificationContext, { NOTIFICATION }, CHANNEL,
            R.string.notification_channel).apply { setSmallIcon(R.drawable.ic_headphones) })
        languagePreferences.registerOnSharedPreferenceChangeListener(languageListener)
        setShowNotificationForIdlePlayer(SHOW_NOTIFICATION_FOR_IDLE_PLAYER_NEVER)
        engine.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                val videoTracks = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }.sumOf { it.length }
                if (videoTracks > 0) {
                    cancelPreparation(); desiredPlayback = false; engine.stop(); status = R.string.error_audio; safeProblem = "VIDEO_TRACK_REJECTED"; publish()
                }
                tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.forEach { group ->
                    for (i in 0 until group.length) {
                        val format = group.getTrackFormat(i)
                        Log.i(TAG, "tracks audioMime=${format.sampleMimeType} codec=${format.codecs} channels=${format.channelCount} sampleRate=${format.sampleRate} videoTracks=$videoTracks")
                    }
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                Log.i(TAG, "playing active=$isPlaying state=${engine.playbackState}")
                checkpoint(); publish()
            }
            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                if (playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                    desiredPlayback = false
                    if (preparing) cancelPreparation()
                    engine.pause()
                    Log.i(TAG, "playback_suppressed paused=true reason=$playbackSuppressionReason")
                }
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                // Eigene stop/pause-Aufrufe beim Quellwechsel sind keine neue Nutzerabsicht.
                // Explizite Controllerbefehle werden nach ihrer Ausführung verarbeitet.
                if (!playWhenReady && reason != Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
                    desiredPlayback = false
                    if (preparing) cancelPreparation()
                }
                Log.i(TAG, "play_intent ready=$playWhenReady reason=$reason desired=$desiredPlayback preparing=$preparing")
                checkpoint(); publish()
            }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) { checkpoint(); publish() }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED && engine.playbackState == Player.STATE_ENDED) {
                    checkpoint()
                    if (!advancePlaylist(source?.videoId, sourcePlaylistPosition, explicit = false)) {
                        desiredPlayback = false
                        engine.pause()
                        if (sourcePlaylist != null) playlistNote = when {
                            timer.expired -> R.string.timer_finished
                            playlist?.order?.atEnd == true -> R.string.playlist_end
                            else -> R.string.playlist_stopped
                        }
                    }
                }
                publish()
            }
            override fun onPlayerError(error: PlaybackException) {
                if (ending) return
                checkpoint()
                val current = source
                if (desiredPlayback && !refreshed && current != null && error.errorCode in setOf(
                        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)) {
                    refreshed = true
                    begin(VideoLink(current.videoId, playlistId = sourcePlaylist?.id, playlistIndex = sourcePlaylist?.index),
                        engine.currentPosition.coerceAtLeast(0), isRefresh = true, automatic = true)
                } else {
                    cancelPreparation()
                    desiredPlayback = false; status = R.string.error_playback; safeProblem = "PLAYER_${error.errorCode}"
                    Log.i(TAG, "playback_error code=${error.errorCode}"); publish()
                }
            }
        })
        engine.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) {
                if (ending || !preparing || !engine.isPlaying || !playbackIntent.permits() || eventTime.timeline.isEmpty) return
                val item = eventTime.timeline.getWindow(eventTime.windowIndex, Timeline.Window()).mediaItem
                val token = item.localConfiguration?.tag as? Long ?: return
                if (!gate.valid(token)) return
                preparing = false; gate.finish(token); status = R.string.state_ready
                releaseWake(); checkpoint(); publish(); triggerNotificationUpdate()
                Log.i(TAG, "audio_advancing id=${item.mediaId} positionMs=${engine.currentPosition} playlistPosition=${sourcePlaylist?.index} elapsedMs=${SystemClock.elapsedRealtime() - startedAt}")
            }
        })
        store.load { main.post { ready = true; publish() } }
        main.post(ticker)
    }

    private fun startVideo(link: VideoLink) {
        if (gate.preparingId == link.identity) return
        val remembered = store.current?.takeIf { it.videoId == link.videoId }
        val position = if (link.startMs > 0) link.startMs else remembered?.let {
            if (it.durationMs > 0 && it.positionMs >= it.durationMs - 1000) 0 else it.positionMs
        } ?: 0
        if (link.playlistId == null && sourcePlaylist == null && !preparing && source?.videoId == link.videoId &&
            engine.playerError == null && engine.playbackState != Player.STATE_IDLE) {
            if (link.startMs > 0) engine.seekTo(link.startMs)
            else if (engine.playbackState == Player.STATE_ENDED) engine.seekTo(0)
            if (!engine.isPlaying) { desiredPlayback = true; updateTimer(); engine.play() }
        } else {
            setPlaylist(link)
            begin(link, position)
        }
    }

    private fun resume(last: Progress) {
        val savedPlaylist = last.playlist
        val playlistReady = savedPlaylist == null || (playlist?.id == savedPlaylist.id && savedPlaylist.index != null)
        if (!preparing && source?.videoId == last.videoId && sourcePlaylist == savedPlaylist && playlistReady &&
            engine.playerError == null && engine.playbackState == Player.STATE_READY) {
            desiredPlayback = true; updateTimer(); engine.play()
        } else if (savedPlaylist != null) {
            beginPlaylist(savedPlaylist.id, last)
        } else {
            val link = VideoLink(last.videoId)
            setPlaylist(link)
            begin(link, last.resumePositionMs)
        }
    }

    private fun begin(link: VideoLink, position: Long, isRefresh: Boolean = false, automatic: Boolean = false) {
        if (ending) return
        if (automatic && !playbackIntent.permits()) { updateTimer(); return }
        val token = gate.begin(if (isRefresh) "refresh:${link.identity}" else link.identity) ?: return
        val permit = playbackIntent.start(explicit = !automatic)
        checkpoint()
        // Das Leeren des Players löst Positionsereignisse aus; sie gehören nicht mehr zum alten Titel.
        source = null; sourcePlaylist = null
        canceled.set(true); task?.cancel(true)
        canceled = AtomicBoolean(false)
        val cancellation = canceled
        engine.pause(); engine.stop(); engine.clearMediaItems()
        preparing = true; safeProblem = ""; status = R.string.state_preparing
        val list = playlist?.takeIf { it.id == link.playlistId }
        val listPosition = list?.order?.position
        val listTitle = listPosition?.let { list.entries[it].title }
        val listSize = list?.entries?.size ?: 0
        loadingTitle = { resources ->
            when {
                listTitle != null -> listTitle
                listPosition != null -> resources.getString(R.string.loading_playlist_title, listPosition + 1, listSize)
                else -> resources.getString(R.string.state_preparing)
            }
        }
        if (listPosition != null) playlistNote = null
        updateTimer()
        if (!isRefresh) refreshed = false
        startedAt = SystemClock.elapsedRealtime()
        if (!keepPreparation(token)) return
        Log.i(TAG, "resolve_start id=${link.videoId} resumeMs=$position playlistPosition=${link.playlistIndex} refresh=$isRefresh")
        publish()
        task = worker.submit {
            try {
                val resolved = YtDlpResolver(applicationContext).resolve(link) { cancellation.get() || Thread.currentThread().isInterrupted }
                main.post {
                    if (!gate.valid(token) || cancellation.get()) return@post
                    if (!playbackIntent.permits(permit)) { cancelPreparation(); updateTimer(); return@post }
                    source = resolved
                    loadingTitle = { resolved.title }
                    sourcePlaylist = playlistProgress(link)
                    val http = DefaultHttpDataSource.Factory().setDefaultRequestProperties(resolved.headers)
                        .setConnectTimeoutMs(8000).setReadTimeoutMs(8000).setAllowCrossProtocolRedirects(false)
                    val item = MediaItem.Builder().setMediaId(resolved.videoId).setUri(resolved.url).setMimeType(resolved.mime)
                        .setTag(token)
                        .setMediaMetadata(MediaMetadata.Builder().setTitle(resolved.title).setArtist(resolved.channel)
                            .setMediaType(MediaMetadata.MEDIA_TYPE_PODCAST).build()).build()
                    val mediaSource = DefaultMediaSourceFactory(this).setDataSourceFactory(http).createMediaSource(item)
                    val seekMs = position.coerceIn(0, (resolved.durationMs - 1).coerceAtLeast(0))
                    engine.setMediaSource(mediaSource, seekMs)
                    engine.prepare()
                    updateTimer()
                    if (playbackIntent.permits(permit)) engine.play()
                    publish(); triggerNotificationUpdate()
                    Log.i(TAG, "source_ready id=${resolved.videoId} durationMs=${resolved.durationMs} seekMs=$seekMs format=${resolved.formatId} mime=${resolved.mime} codec=${resolved.codec} protocol=${resolved.protocol} video=none autoPlay=$desiredPlayback ready=${engine.playWhenReady} suppression=${engine.playbackSuppressionReason} elapsedMs=${SystemClock.elapsedRealtime() - startedAt}")
                }
            } catch (_: java.util.concurrent.CancellationException) {
                // Abbruch ist eine Nutzeraktion, kein Fehler.
            } catch (e: Exception) {
                main.post { finishError(token, (e as? SourceFailure)?.problem ?: SourceProblem.PROVIDER) }
            }
        }
    }

    /** Ein gemeinsamer Übergang: der sichtbare alte Listenplatz ist zugleich die Einmal-Kennung. */
    private fun advancePlaylist(fromId: String?, fromPosition: Int?, explicit: Boolean): Boolean {
        val list = playlist ?: return false
        val order = list.order
        if (ending || preparing || fromId == null || source?.videoId != fromId || fromPosition != sourcePlaylistPosition ||
            fromPosition != order.position || order.next == null) return false
        if (!explicit && !playbackIntent.permits()) { updateTimer(); return false }
        val next = order.advance(fromPosition) ?: return false
        val link = list.linkAt(checkNotNull(order.position), next)
        Log.i(TAG, "playlist_next manual=$explicit from=$fromId to=$next position=${link.playlistIndex} timerRemainingMs=${timer.remaining}")
        begin(link, 0, automatic = !explicit)
        return true
    }

    private fun keepPreparation(token: Long): Boolean {
        if (!gate.valid(token) || !playbackIntent.permits()) { cancelPreparation(); updateTimer(); return false }
        return try {
        ContextCompat.startForegroundService(this, Intent(this, PlaybackService::class.java).setAction(KEEP))
        showPreparing(); releaseWake()
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:prepare")
            .apply { acquire(25000) }
        true
        } catch (_: Exception) { finishError(token, SourceProblem.TOOLS); false }
    }

    private fun beginPlaylist(id: String, saved: Progress? = null) {
        val key = if (saved == null) "playlist:$id" else "resume:$id:${saved.videoId}:${saved.playlist?.index}"
        val token = gate.begin(key) ?: return
        checkpoint()
        source = null; sourcePlaylist = null
        canceled.set(true); task?.cancel(true)
        canceled = AtomicBoolean(false); val cancellation = canceled
        setPlaylist(null)
        val loadingMessage = if (saved == null) R.string.playlist_starting else R.string.playlist_resuming
        loadingTitle = { it.getString(loadingMessage) }
        val permit = playbackIntent.start(explicit = true)
        engine.pause(); engine.stop(); engine.clearMediaItems()
        preparing = true; safeProblem = ""; status = R.string.state_preparing
        startedAt = SystemClock.elapsedRealtime()
        updateTimer()
        if (!keepPreparation(token)) return
        Log.i(TAG, "playlist_start id=$id resume=${saved != null}")
        task = worker.submit {
            try {
                val entries = PlaylistResolver(applicationContext).resolve(id) { cancellation.get() || Thread.currentThread().isInterrupted }
                val ids = entries.map { it.videoId }
                main.post {
                    if (!gate.valid(token) || cancellation.get()) return@post
                    if (!playbackIntent.permits(permit)) { cancelPreparation(); updateTimer(); return@post }
                    val order = if (saved == null) PlaylistOrder.fromStart(ids) ?: PlaylistOrder(ids, null, null)
                        else PlaylistOrder(ids, saved.videoId, saved.playlist?.index)
                    val list = LoadedPlaylist(id, entries, order)
                    updatePlaylist(list)
                    val selected = order.position
                    val videoId = order.ids.getOrNull(selected ?: -1)
                    if (selected == null || videoId == null) {
                        finishError(token, SourceProblem.UNAVAILABLE, if (saved == null) R.string.error_playlist_first
                            else R.string.error_playlist_resume_match)
                        return@post
                    }
                    gate.finish(token)
                    logPlaylist(list, videoId)
                    begin(list.linkAt(selected, videoId), saved?.resumePositionMs ?: 0, automatic = true)
                }
            } catch (_: java.util.concurrent.CancellationException) {
                // Späte oder abgebrochene Listeneinstiege bleiben still.
            } catch (e: Exception) {
                main.post { finishError(token, (e as? SourceFailure)?.problem ?: SourceProblem.PROVIDER,
                    if (saved == null) R.string.error_playlist_start else R.string.error_playlist_resume) }
            }
        }
    }

    private fun cancelPlaylistFetch() {
        listGeneration++
        listCanceled.set(true); listTask?.cancel(true)
    }

    private fun updatePlaylist(list: LoadedPlaylist?) {
        playlist = list
        playlistRevision++
    }

    private fun setPlaylist(link: VideoLink?) {
        cancelPlaylistFetch()
        val generation = listGeneration
        updatePlaylist(null)
        playlistNote = null
        val id = link?.playlistId ?: return
        playlistNote = R.string.playlist_loading
        listCanceled = AtomicBoolean(false); val cancellation = listCanceled
        // Derselbe Executor verhindert konkurrierendes Entpacken der gebündelten Laufzeit.
        // Erst nach dem Startauftrag einreihen: das Startvideo hat immer Vorrang.
        main.post {
            if (generation != listGeneration) return@post
            listTask = worker.submit {
                try {
                    val entries = PlaylistResolver(applicationContext).resolve(id) { cancellation.get() || Thread.currentThread().isInterrupted }
                    val ids = entries.map { it.videoId }
                    main.post result@{
                        if (generation != listGeneration || cancellation.get()) return@result
                        val list = LoadedPlaylist(id, entries, PlaylistOrder(ids, link.videoId, link.playlistIndex))
                        updatePlaylist(list)
                        if (source?.videoId == link.videoId && sourcePlaylist?.id == id) {
                            sourcePlaylist = playlistProgress(link)
                            checkpoint()
                        }
                        playlistNote = if (list.order.position == null) R.string.playlist_ambiguous else null
                        logPlaylist(list, link.videoId)
                        publish()
                    }
                } catch (_: Exception) {
                    main.post {
                        if (generation == listGeneration && !cancellation.get()) {
                            playlistNote = R.string.playlist_failed; publish()
                            Log.i(TAG, "playlist_error")
                        }
                    }
                }
            }
        }
    }

    private fun playlistProgress(link: VideoLink): PlaylistProgress? {
        val id = link.playlistId ?: return null
        val list = playlist?.takeIf { it.id == id }
        val position = list?.order?.position?.takeIf { list.entries[it].videoId == link.videoId }
        return PlaylistProgress(id, position?.plus(1), list?.entries?.size?.takeIf { position != null })
    }

    private fun logPlaylist(list: LoadedPlaylist, videoId: String) {
        Log.i(TAG, "playlist_ready id=${list.id} count=${list.entries.size} selected=$videoId position=${list.order.position?.plus(1)} first=${list.order.ids.firstOrNull()} second=${list.order.ids.getOrNull(1)} next=${list.order.next}")
    }

    private fun playlistPage(args: Bundle): SessionResult {
        val list = playlist?.takeIf { args.getLong("revision") == playlistRevision }
            ?: return SessionResult(SessionError.ERROR_INVALID_STATE)
        val query = args.getString("query").orEmpty()
        val offset = args.getInt("offset")
        if (query.length > 240 || offset !in 0..list.entries.size) return SessionResult(SessionError.ERROR_BAD_VALUE)
        val page = findPlaylistPage(list.entries, query, offset)
        return SessionResult(SessionResult.RESULT_SUCCESS, Bundle().apply {
            putIntArray("positions", page.rows.map { it.position }.toIntArray())
            putStringArrayList("titles", ArrayList(page.rows.map { it.title.orEmpty().take(240) }))
            putBooleanArray("available", page.rows.map { it.available }.toBooleanArray())
            putInt("nextOffset", page.nextOffset)
        })
    }

    private fun selectTitle(args: Bundle): Boolean {
        val list = playlist?.takeIf { !preparing && args.getLong("revision") == playlistRevision } ?: return false
        val index = args.getInt("position", -1)
        val id = list.order.ids.getOrNull(index) ?: return false
        if (source?.videoId == id && sourcePlaylistPosition == index && engine.playerError == null &&
            engine.playbackState in listOf(Player.STATE_READY, Player.STATE_BUFFERING)) return true
        list.order.select(index)
        Log.i(TAG, "playlist_select id=$id position=${index + 1} timerDeadlineMs=${timer.deadline}")
        begin(list.linkAt(index, id), 0)
        return true
    }

    private fun scheduleTimer() {
        alarms.cancel(timerAlarm)
        fadeWake?.let { if (it.isHeld) it.release() }; fadeWake = null
        timer.deadline?.let { deadline ->
            // Listener benötigt keine neue Alarmberechtigung; nur für diesen lebenden Dienst.
            val trigger = if (timer.remaining > 30000) deadline - 30000 else deadline
            try {
                alarms.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, "LokaSleep-Timer", timerAlarm, main)
            } catch (_: SecurityException) { Log.i(TAG, "timer_alarm_unavailable monotonicGuard=true") }
        }
    }

    private fun updateTimer() {
        if (ending) return
        if (timer.deadline != null && timer.expired) {
            timer.finish(); desiredPlayback = false
            cancelPreparation(); engine.pause(); engine.volume = 1f; checkpoint()
            status = R.string.timer_finished
            alarms.cancel(timerAlarm)
            fadeWake?.let { if (it.isHeld) it.release() }; fadeWake = null
            Log.i(TAG, "timer_expired id=${source?.videoId} positionMs=${engine.currentPosition} playing=${engine.isPlaying}")
        } else {
            engine.volume = timer.gain
            if (timer.deadline != null && timer.remaining in 1..30000 && fadeWake == null) {
                // Nur die letzten höchstens 30 s wach halten, auch bei pausiertem Player.
                fadeWake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:timer-fade")
                    .apply { acquire(timer.remaining + 2000) }
                Log.i(TAG, "timer_fade remainingMs=${timer.remaining}")
            }
        }
        publish()
    }

    private fun finishError(token: Long, problem: SourceProblem, overrideStatus: Int? = null) {
        if (!gate.valid(token)) return
        cancelPreparation(); safeProblem = problem.name
        status = overrideStatus ?: when (problem) {
            SourceProblem.LIVE -> R.string.error_live
            SourceProblem.NO_AUDIO -> R.string.error_audio
            SourceProblem.UNAVAILABLE -> R.string.error_unavailable
            SourceProblem.TIMEOUT, SourceProblem.NETWORK -> R.string.error_network
            else -> R.string.error_source
        }
        releaseWake(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); publish()
        Log.i(TAG, "resolve_error problem=${problem.name} elapsedMs=${SystemClock.elapsedRealtime() - startedAt}")
    }

    private fun cancelPreparation() {
        if (!preparing) return
        gate.cancel(); canceled.set(true); task?.cancel(true)
        cancelPlaylistFetch()
        // Eine nur ermittelte/gepufferte Quelle ist noch kein gültiger neuer Hörstand.
        source = null; sourcePlaylist = null
        preparing = false; desiredPlayback = false; status = R.string.state_canceled; safeProblem = ""
        playlistNote = null
        engine.pause(); engine.stop(); engine.clearMediaItems()
        releaseWake(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); publish()
        Log.i(TAG, "resolve_canceled")
    }
    private fun showPreparing() {
        if (ending) return
        val end = CustomCommandPendingIntentBuilder(this, PlaybackService::class.java, SessionCommand(END, Bundle.EMPTY))
            .setSessionId(session.id).build()
        val notification = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_headphones)
            .setContentTitle(appResources.getString(R.string.app_name)).setContentText(loadingTitle(appResources))
            .setContentIntent(activity).setDeleteIntent(end).setOngoing(false).setSilent(true).setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(androidx.media3.session.R.drawable.media3_icon_stop, appResources.getString(R.string.end_session), end)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setStyle(MediaStyleNotificationHelper.MediaStyle(session).setShowActionsInCompactView(0)).build()
        startForeground(NOTIFICATION, notification)
    }
    override fun onUpdateNotificationAsync(session: MediaSession, startInForegroundRequired: Boolean): ListenableFuture<Void?> {
        if (ending) return Futures.immediateVoidFuture()
        return if (preparing) { showPreparing(); Futures.immediateVoidFuture() }
        else super.onUpdateNotificationAsync(session, startInForegroundRequired)
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val result = super.onStartCommand(intent, flags, startId)
        if (intent?.action == KEEP) { if (preparing) showPreparing(); return START_NOT_STICKY }
        return result
    }
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        session.takeIf { !ending && (controllerInfo.packageName == packageName || controllerInfo.isTrusted || session.isMediaNotificationController(controllerInfo)) }

    private fun checkpoint() {
        if (preparing || ending) return
        val current = source ?: return
        store.save(Progress(current.videoId, current.title, current.channel,
            engine.currentPosition.coerceIn(0, current.durationMs), current.durationMs, sourcePlaylist))
    }
    private fun publish() {
        if (sessionReleased) return
        val last = store.current
        session.setSessionExtras(Bundle().apply {
            putBoolean("ready", ready); putBoolean("preparing", preparing)
            putString("loadingTitle", loadingTitle(appResources)); putBoolean("ending", ending)
            putString("preparingId", gate.preparingId); putString("status", appResources.getString(status)); putString("problem", safeProblem)
            putInt("statusResource", status)
            putBoolean("storeError", store.readFailed || store.writeFailed)
            putLong("timerRemaining", timer.remaining); putBoolean("timerActive", timer.deadline != null)
            putLong("timerDeadline", timer.deadline ?: 0)
            putBoolean("timerStopped", timer.stopped)
            playlistNote?.let { putInt("playlistNoteResource", it); putString("playlistNote", appResources.getString(it)) }
            putBoolean("hasPlaylist", playlist != null)
            putLong("playlistRevision", if (playlist != null) playlistRevision else 0)
            putInt("playlistPosition", sourcePlaylistPosition ?: -1)
            putBoolean("canNext", playlist?.order?.next != null && sourcePlaylistPosition != null && !preparing)
            sourcePlaylist?.let { putPlaylistLabel("playlist", it) }
            putString("lastId", last?.videoId); putString("lastTitle", last?.title); putLong("lastPosition", last?.positionMs ?: 0)
            last?.playlist?.let { putPlaylistLabel("lastPlaylist", it) }
            source?.let { putString("format", "${it.formatId} · ${it.codec} · ${it.mime}"); putLong("duration", it.durationMs) }
        })
    }
    private fun Bundle.putPlaylistLabel(key: String, progress: PlaylistProgress) {
        val index = progress.index
        val size = progress.size
        val numbers = if (index != null && size != null) intArrayOf(index, size) else intArrayOf()
        putIntArray("${key}Numbers", numbers)
        putString(key, appResources.playlistLabel(numbers))
    }

    private val ticker = object : Runnable {
        private var lastCheckpoint = 0L
        override fun run() {
            updateTimer()
            val now = SystemClock.elapsedRealtime()
            if (engine.isPlaying && now - lastCheckpoint >= 5000) { checkpoint(); lastCheckpoint = now }
            main.postDelayed(this, if (timer.deadline != null && timer.remaining <= 30000) 100 else 1000)
        }
    }
    private fun releaseWake() { wake?.let { if (it.isHeld) it.release() }; wake = null }
    private fun endSession(reason: String) {
        if (ending) return
        checkpoint()
        ending = true; desiredPlayback = false; gate.cancel(); canceled.set(true); task?.cancel(true)
        setPlaylist(null)
        timer.off(); alarms.cancel(timerAlarm)
        fadeWake?.let { if (it.isHeld) it.release() }; fadeWake = null
        preparing = false; source = null; sourcePlaylist = null
        engine.pause(); engine.stop(); engine.clearMediaItems(); engine.volume = 1f
        status = R.string.state_session_ended; safeProblem = ""; publish(); releaseWake()
        Log.i(TAG, "session_ended reason=$reason savedId=${store.current?.videoId} savedPositionMs=${store.current?.positionMs} timer=false preparing=false")
        // Erst Befehlsantwort/Extras zustellen, dann auch noch gebundene Controller trennen.
        main.post {
            if (!sessionReleased) { removeSession(session); session.release(); sessionReleased = true }
            stopForeground(STOP_FOREGROUND_REMOVE)
            getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
            stopSelf()
        }
    }
    override fun onTaskRemoved(rootIntent: Intent?) { endSession("task_removed") }
    override fun onDestroy() {
        languagePreferences.unregisterOnSharedPreferenceChangeListener(languageListener)
        checkpoint(); gate.cancel(); canceled.set(true); task?.cancel(true)
        cancelPlaylistFetch(); worker.shutdownNow()
        alarms.cancel(timerAlarm); fadeWake?.let { if (it.isHeld) it.release() }
        audioManager.unregisterAudioDeviceCallback(routeCallback)
        main.removeCallbacksAndMessages(null); releaseWake(); engine.release()
        if (!sessionReleased) { session.release(); sessionReleased = true }
        Log.i(TAG, "service_destroyed")
        super.onDestroy()
    }
    companion object {
        const val START = "de.privat.lokasleep.START"
        const val RESUME = "de.privat.lokasleep.RESUME"
        const val CANCEL = "de.privat.lokasleep.CANCEL"
        const val TIMER = "de.privat.lokasleep.TIMER"
        const val NEXT = "de.privat.lokasleep.NEXT"
        const val PLAYLIST_PAGE = "de.privat.lokasleep.PLAYLIST_PAGE"
        const val SELECT_TITLE = "de.privat.lokasleep.SELECT_TITLE"
        const val END = "de.privat.lokasleep.END"
        private const val KEEP = "de.privat.lokasleep.KEEP_PREPARATION"
        private const val TAG = "SleepProbe"
        private const val CHANNEL = "sleep_playback"
        private const val NOTIFICATION = 1001
    }
}

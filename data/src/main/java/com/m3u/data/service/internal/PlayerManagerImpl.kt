package com.m3u.data.service.internal

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.datasource.rtmp.RtmpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.MediaExtractorCompat
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.TrackSelector
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS
import androidx.media3.session.MediaSession
import com.m3u.core.foundation.architecture.Publisher
import com.m3u.core.foundation.architecture.preferences.BufferSize
import com.m3u.core.foundation.architecture.preferences.NetworkTimeout
import com.m3u.core.foundation.architecture.preferences.PreferencesKeys
import com.m3u.core.foundation.architecture.preferences.ReconnectMode
import com.m3u.core.foundation.architecture.preferences.Settings
import com.m3u.core.foundation.architecture.preferences.VideoQuality
import com.m3u.core.foundation.architecture.preferences.get
import com.m3u.data.SSLs
import com.m3u.data.api.OkhttpClient
import com.m3u.data.api.ProviderOkhttpClient
import com.m3u.data.database.model.Channel
import com.m3u.data.database.model.Playlist
import com.m3u.data.database.model.copyXtreamEpisode
import com.m3u.data.database.model.copyXtreamSeries
import com.m3u.data.repository.channel.ChannelRepository
import com.m3u.data.repository.playlist.PlaylistRepository
import com.m3u.data.repository.providerAccountIdOrNull
import com.m3u.data.repository.provider.ProviderOperationException
import com.m3u.data.repository.provider.ProviderPlaybackCloseReason
import com.m3u.data.repository.provider.ProviderPlaybackSession
import com.m3u.data.repository.provider.SubscriptionProviderRepository
import com.m3u.data.service.MediaCommand
import com.m3u.data.service.PlayerManager
import dagger.hilt.android.qualifiers.ApplicationContext
import io.ktor.http.Url
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy

private const val THUMBNAIL_PARALLELISM = 2
private const val THUMBNAIL_PURGE_AGE_MS = 7L * 24 * 60 * 60 * 1000

class PlayerManagerImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    @OkhttpClient(false) private val okHttpClient: OkHttpClient,
    @param:ProviderOkhttpClient private val providerOkHttpClient: OkHttpClient,
    private val playlistRepository: PlaylistRepository,
    private val channelRepository: ChannelRepository,
    private val subscriptionProviderRepository: SubscriptionProviderRepository,
    private val cache: Cache,
    private val settings: Settings,
    publisher: Publisher,
) : PlayerManager, MediaSession.Callback {
    private val timber = Timber.tag("PlayerManagerImpl")
    private val mainCoroutineScope = CoroutineScope(Dispatchers.Main)
    private val ioCoroutineScope = CoroutineScope(Dispatchers.IO)

    private val streamRecorder = StreamRecorder(context)
    override val isRecording = streamRecorder.isRecording

    override fun startRecording() {
        streamRecorder.start()
    }

    override fun stopRecording() {
        streamRecorder.stop()
    }

    private val channelPreferenceProvider = ChannelPreferenceProvider(
        directory = context.cacheDir.resolve("channel-preferences"),
        appVersion = publisher.versionCode
    )

    private val continueWatchingCondition = ContinueWatchingCondition.getInstance<Player>()

    override val player = MutableStateFlow<ExoPlayer?>(null)
    override val size = MutableStateFlow(Rect())

    private val mediaCommand = MutableStateFlow<MediaCommand?>(null)
    private val playbackLifecycleMutex = Mutex()
    private val providerSessionState = ProviderPlaybackSessionState()
    private val providerSessionCloseQueue = ProviderSessionCloseQueue(ioCoroutineScope)
    private val playerLifecycleLock = Any()
    private var activePlayerListener: Player.Listener? = null
    private var activePlayerGeneration: Long? = null
    private var activeRequestHeaders: Map<String, String> = emptyMap()
    private var activeProviderPlayback = false
    private var activeProviderPlaybackAllowsCrossOrigin = false

    override val playlist: StateFlow<Playlist?> = mediaCommand.flatMapLatest { command ->
        when (command) {
            is MediaCommand.Common -> {
                val channel = channelRepository.get(command.channelId)
                channel?.let { playlistRepository.observe(it.playlistUrl) } ?: flow { }
            }

            is MediaCommand.XtreamEpisode -> {
                val channel = channelRepository.get(command.channelId)
                channel?.let {
                    playlistRepository
                        .observe(it.playlistUrl)
                        .map { prev -> prev?.copyXtreamSeries(channel) }
                } ?: flowOf(null)
            }

            null -> flowOf(null)
        }
    }
        .stateIn(
            scope = ioCoroutineScope,
            initialValue = null,
            started = SharingStarted.WhileSubscribed(5_000L)
        )

    override val channel: StateFlow<Channel?> = mediaCommand
        .onEach { timber.d("received media command: $it") }
        .flatMapLatest { command ->
            when (command) {
                is MediaCommand.Common -> channelRepository.observe(command.channelId)
                is MediaCommand.XtreamEpisode -> channelRepository
                    .observe(command.channelId)
                    .map { it?.copyXtreamEpisode(command.episode) }

                else -> flowOf(null)
            }
        }
        .stateIn(
            scope = ioCoroutineScope,
            initialValue = null,
            started = SharingStarted.WhileSubscribed(5_000L)
        )

    override val playbackState = MutableStateFlow<@Player.State Int>(Player.STATE_IDLE)
    override val playbackException = MutableStateFlow<PlaybackException?>(null)
    override val isPlaying = MutableStateFlow(false)
    override val tracksGroups = MutableStateFlow<List<Tracks.Group>>(emptyList())

    private val playbackPosition = MutableStateFlow(-1L)
    private val playbackStateEvent = MutableStateFlow(
        PlaybackStateEvent(
            generation = 0L,
            state = Player.STATE_IDLE,
        )
    )

    init {
        mainCoroutineScope.launch {
            playbackStateEvent.collectLatest { event ->
                if (!providerSessionState.isCurrent(event.generation)) return@collectLatest
                timber.d("onPlaybackStateChanged: ${event.state}")
                when (event.state) {
                    Player.STATE_IDLE -> onPlaybackIdle()
                    Player.STATE_BUFFERING -> onPlaybackBuffering()
                    Player.STATE_READY -> onPlaybackReady(event.generation)
                    Player.STATE_ENDED -> onPlaybackEnded(event.generation)
                }
            }
        }
        // Apply quality changes immediately, without restarting the channel.
        mainCoroutineScope.launch {
            settings.data
                .map { it[PreferencesKeys.VIDEO_QUALITY] ?: VideoQuality.P240 }
                .distinctUntilChanged()
                .collect { quality ->
                    player.value?.let { activePlayer ->
                        activePlayer.trackSelectionParameters = activePlayer
                            .trackSelectionParameters
                            .withVideoQuality(quality)
                    }
                }
        }
        mainCoroutineScope.launch {
            while (true) {
                ensureActive()
                playbackPosition.value = player.value?.currentPosition ?: -1L
                delay(1.seconds)
            }
        }
    }

    override suspend fun play(
        command: MediaCommand,
        applyContinueWatching: Boolean
    ) {
        streamRecorder.stop() // a new channel ends any recording
        val generation = providerSessionState.beginGeneration()
        playbackStateEvent.value = PlaybackStateEvent(
            generation = generation.value,
            state = Player.STATE_IDLE,
        )
        closeProviderSessionAsync(
            session = generation.detachedSession,
            reason = ProviderPlaybackCloseReason.CHANNEL_CHANGED,
        )
        playbackLifecycleMutex.withLock {
            startPlayback(
                generation = generation.value,
                command = command,
                applyContinueWatching = applyContinueWatching,
            )
        }
    }

    private suspend fun startPlayback(
        generation: Long,
        command: MediaCommand,
        applyContinueWatching: Boolean,
    ) {
        timber.d("play")
        if (!providerSessionState.isCurrent(generation)) return
        releasePlayer()
        val commandAccepted = providerSessionState.runIfCurrent(generation) {
            mediaCommand.value = command
        }
        if (!commandAccepted) return
        val channel = when (command) {
            is MediaCommand.Common -> channelRepository.get(command.channelId)
            is MediaCommand.XtreamEpisode -> channelRepository
                .get(command.channelId)
                ?.copyXtreamEpisode(command.episode)
        }
        if (!providerSessionState.isCurrent(generation)) return
        if (channel != null) {
            channel.playlistUrl.providerAccountIdOrNull()?.let { accountId ->
                providerSessionCloseQueue.awaitDrained(accountId)
                if (!providerSessionState.isCurrent(generation)) return
            }
            val providerSource = subscriptionProviderRepository.resolvePlayback(channel.id)
            if (!providerSessionState.isCurrent(generation)) {
                closeProviderSessionAsync(
                    session = providerSource?.session,
                    reason = ProviderPlaybackCloseReason.CHANNEL_CHANGED,
                )
                return
            }
            val channelUrl = providerSource?.url
                ?: channel.url.takeUnless { url -> url == Channel.URL_DYNAMIC }
                ?: throw ProviderOperationException("Dynamic playback reference was not found")
            val attachment = providerSessionState.attach(
                generation = generation,
                session = providerSource?.session,
            )
            closeProviderSessionAsync(
                session = attachment.sessionToClose,
                reason = ProviderPlaybackCloseReason.CHANNEL_CHANGED,
            )
            if (!attachment.accepted) return
            val sourceAccepted = providerSessionState.runIfCurrent(generation) {
                activeRequestHeaders = providerSource?.headers.orEmpty()
                activeProviderPlayback = providerSource != null
                activeProviderPlaybackAllowsCrossOrigin =
                    providerSource?.allowCrossOriginRequests == true
            }
            if (!sourceAccepted) return
            try {
                val channelPreference = getChannelPreference(channelUrl)
                if (!providerSessionState.isCurrent(generation)) return
                val licenseType = channel.licenseType.orEmpty()
                val licenseKey = channel.licenseKey.orEmpty()

                schedulePlayedReport(channel.id)
                if (!providerSessionState.isCurrent(generation)) return

                val playlist = playlistRepository.get(channel.playlistUrl)
                if (!providerSessionState.isCurrent(generation)) return
                val userAgent = getUserAgent(channelUrl, playlist)

                val chainAccepted = providerSessionState.runIfCurrent(generation) {
                    this.chain = channelPreference?.mineType
                        ?.let { MimetypeChain.Remembered(channelUrl, it) }
                        ?: MimetypeChain.Unspecified(channelUrl)
                }
                if (!chainAccepted) return

                timber.d("init mimetype chain: ${chain::class.simpleName}")

                tryPlay(
                    generation = generation,
                    url = channelUrl,
                    userAgent = userAgent,
                    requestHeaders = activeRequestHeaders,
                    licenseType = licenseType,
                    licenseKey = licenseKey,
                    applyContinueWatching = applyContinueWatching
                )
            } catch (exception: Exception) {
                val failedSession = providerSessionState.detach(generation)
                withContext(NonCancellable) {
                    closeProviderSession(
                        session = failedSession,
                        reason = ProviderPlaybackCloseReason.PLAYBACK_FAILED,
                    )
                }
                if (providerSessionState.isCurrent(generation)) {
                    releasePlayer()
                }
                throw exception
            }
        }
    }

    private var extractor: MediaExtractorCompat? = null
    private suspend fun tryPlay(
        generation: Long,
        url: String = chain.url,
        userAgent: String? = getUserAgent(chain.url, playlist.value),
        requestHeaders: Map<String, String> = activeRequestHeaders,
        providerPlayback: Boolean = activeProviderPlayback,
        providerPlaybackAllowsCrossOrigin: Boolean = activeProviderPlaybackAllowsCrossOrigin,
        licenseType: String = channel.value?.licenseType.orEmpty(),
        licenseKey: String = channel.value?.licenseKey.orEmpty(),
        applyContinueWatching: Boolean
    ) {
        if (!providerSessionState.isCurrent(generation)) return
        val rtmp: Boolean = Url(url).protocol.name == "rtmp"
        val tunneling = settings[PreferencesKeys.TUNNELING]
        val tuning = PlaybackTuning(
            videoQuality = settings[PreferencesKeys.VIDEO_QUALITY],
            bufferSize = settings[PreferencesKeys.BUFFER_SIZE],
            networkTimeout = settings[PreferencesKeys.NETWORK_TIMEOUT],
            retryCount = settings[PreferencesKeys.RETRY_COUNT],
            liveDelaySeconds = settings[PreferencesKeys.LIVE_DELAY],
            smoothQualitySwitching = settings[PreferencesKeys.SMOOTH_QUALITY_SWITCHING],
        )

        val mimeType = when (val chain = chain) {
            is MimetypeChain.Remembered -> chain.mimeType
            is MimetypeChain.Trying -> chain.mimetype
            is MimetypeChain.Unspecified -> {
                val nextAccepted = providerSessionState.runIfCurrent(generation) {
                    this.chain = chain.next()
                }
                if (!nextAccepted) return
                return tryPlay(
                    generation = generation,
                    url = url,
                    userAgent = userAgent,
                    requestHeaders = requestHeaders,
                    providerPlayback = providerPlayback,
                    providerPlaybackAllowsCrossOrigin = providerPlaybackAllowsCrossOrigin,
                    licenseType = licenseType,
                    licenseKey = licenseKey,
                    applyContinueWatching = applyContinueWatching,
                )
            }

            is MimetypeChain.Unsupported -> throw UnsupportedOperationException()
        }

        timber.d("tryPlay, mimetype: $mimeType, rtmp: $rtmp")
        val dataSourceFactory = if (rtmp) {
            RtmpDataSource.Factory()
        } else {
            createHttpDataSourceFactory(
                url = url,
                userAgent = userAgent,
                requestHeaders = requestHeaders,
                providerPlayback = providerPlayback,
                providerPlaybackAllowsCrossOrigin = providerPlaybackAllowsCrossOrigin,
                networkTimeout = tuning.networkTimeout,
            )
        }
        val extractorsFactory = DefaultExtractorsFactory().setTsExtractorFlags(
            FLAG_ALLOW_NON_IDR_KEYFRAMES and FLAG_DETECT_ACCESS_UNITS
        )
        val mediaExtractor = MediaExtractorCompat(extractorsFactory, dataSourceFactory)
        val mediaSourceFactory = when (mimeType) {
            MimeTypes.APPLICATION_M3U8 -> HlsMediaSource.Factory(
                RecordingHlsDataSourceFactory(dataSourceFactory, streamRecorder)
            )
                .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(tuning.retryCount))
                .setExtractorFactory(DefaultHlsExtractorFactory())

            MimeTypes.APPLICATION_SS -> ProgressiveMediaSource.Factory(
                RecordingDataSourceFactory(dataSourceFactory, streamRecorder),
                extractorsFactory
            )

            MimeTypes.APPLICATION_RTSP -> RtspMediaSource.Factory()
                .setDebugLoggingEnabled(true)
                .setForceUseRtpTcp(true)
                .setSocketFactory(SSLs.TLSTrustAll.socketFactory)

            else -> DefaultMediaSourceFactory(
                if (mimeType == MimeTypes.APPLICATION_MPD || url.contains(".m3u8", ignoreCase = true)) {
                    dataSourceFactory // playlists/manifests: not recordable here
                } else {
                    RecordingDataSourceFactory(dataSourceFactory, streamRecorder)
                },
                extractorsFactory
            )
        }
        timber.d("media-source-factory: ${mediaSourceFactory::class.qualifiedName}")
        if (licenseType.isNotEmpty()) {
            val drmCallback = when {
                (licenseType in arrayOf(
                    Channel.LICENSE_TYPE_CLEAR_KEY,
                    Channel.LICENSE_TYPE_CLEAR_KEY_2
                )) && !licenseKey.startsWith("http") -> LocalMediaDrmCallback(licenseKey.toByteArray())

                else -> HttpMediaDrmCallback(
                    licenseKey,
                    dataSourceFactory
                )
            }
            val uuid = when (licenseType) {
                Channel.LICENSE_TYPE_CLEAR_KEY, Channel.LICENSE_TYPE_CLEAR_KEY_2 -> C.CLEARKEY_UUID
                Channel.LICENSE_TYPE_WIDEVINE -> C.WIDEVINE_UUID
                Channel.LICENSE_TYPE_PLAY_READY -> C.PLAYREADY_UUID
                else -> C.UUID_NIL
            }
            if (uuid != C.UUID_NIL && FrameworkMediaDrm.isCryptoSchemeSupported(uuid)) {
                val drmSessionManager = DefaultDrmSessionManager.Builder()
                    .setUuidAndExoMediaDrmProvider(uuid, FrameworkMediaDrm.DEFAULT_PROVIDER)
                    .setMultiSession(
                        licenseType !in arrayOf(
                            Channel.LICENSE_TYPE_CLEAR_KEY,
                            Channel.LICENSE_TYPE_CLEAR_KEY_2
                        )
                    )
                    .build(drmCallback)
                mediaSourceFactory.setDrmSessionManagerProvider { drmSessionManager }
            }
        }
        val mediaItem = MediaItem.Builder()
            .setUri(url)
            .setLiveConfiguration(
                MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs(tuning.liveDelaySeconds * 1_000L)
                    .build()
            )
            .build()
        val mediaSource: MediaSource = mediaSourceFactory.createMediaSource(mediaItem)
        val preparedPlayer = preparePlayer(
            generation = generation,
            mediaSourceFactory = mediaSourceFactory,
            mediaSource = mediaSource,
            mediaExtractor = mediaExtractor,
            tunneling = tunneling,
            tuning = tuning,
        ) ?: return
        mainCoroutineScope.launch {
            if (!providerSessionState.isCurrent(generation)) return@launch
            if (applyContinueWatching) {
                restoreContinueWatching(preparedPlayer, url)
            } else {
                cwPosition.emit(-1L)
            }
        }
    }

    override suspend fun replay() {
        val prev = mediaCommand.value
        val generation = providerSessionState.beginGeneration()
        replay(
            generation = generation,
            command = prev,
        )
    }

    private suspend fun replay(
        generation: ProviderPlaybackGeneration,
        command: MediaCommand?,
    ) {
        playbackStateEvent.value = PlaybackStateEvent(
            generation = generation.value,
            state = Player.STATE_IDLE,
        )
        closeProviderSessionAsync(
            session = generation.detachedSession,
            reason = ProviderPlaybackCloseReason.STOPPED,
        )
        playbackLifecycleMutex.withLock {
            if (command == null) {
                if (providerSessionState.isCurrent(generation.value)) {
                    releasePlayer()
                }
            } else {
                startPlayback(
                    generation = generation.value,
                    command = command,
                    applyContinueWatching = false,
                )
            }
        }
    }

    override fun release() {
        timber.d("release")
        val generation = providerSessionState.beginGeneration()
        playbackStateEvent.value = PlaybackStateEvent(
            generation = generation.value,
            state = Player.STATE_IDLE,
        )
        closeProviderSessionAsync(
            session = generation.detachedSession,
            reason = ProviderPlaybackCloseReason.STOPPED,
        )
        releasePlayer()
    }

    private fun releasePlayer() {
        val startedAt = SystemClock.elapsedRealtime()
        // Closing the recording file can block on disk, so keep it off the main thread.
        ioCoroutineScope.launch { streamRecorder.stop() }
        flushPlayedReport()
        synchronized(playerLifecycleLock) {
            extractor = null
            activeRequestHeaders = emptyMap()
            activeProviderPlayback = false
            activeProviderPlaybackAllowsCrossOrigin = false
            mediaCommand.value = null
            size.value = Rect()
            playbackState.value = Player.STATE_IDLE
            isPlaying.value = false
            playbackException.value = null
            tracksGroups.value = emptyList()
            chain = MimetypeChain.Unsupported("")
            player.value?.let { activePlayer ->
                activePlayerListener?.let(activePlayer::removeListener)
                activePlayer.stop()
                activePlayer.release()
            }
            activePlayerListener = null
            activePlayerGeneration = null
            player.value = null
        }
        val took = SystemClock.elapsedRealtime() - startedAt
        if (took > 200) {
            timber.w("releasePlayer took ${took}ms on ${Thread.currentThread().name}")
        } else {
            timber.d("releasePlayer took ${took}ms")
        }
    }

    /**
     * Stops loading and playing right away but keeps the player instance.
     * Called when the player screen starts closing, so by the time the player is
     * released its connection is already closed and release() returns quickly.
     */
    override fun stopPlayback() {
        val startedAt = SystemClock.elapsedRealtime()
        player.value?.stop()
        timber.d("stopPlayback took ${SystemClock.elapsedRealtime() - startedAt}ms")
    }

    // Writing "seen" changes the streams table, which makes every channel list query
    // run again. Do it a while after playback starts (or when it ends, whichever is
    // first) instead of at the exact moment a channel opens.
    private val playedReportLock = Any()
    private var pendingPlayedChannelId: Int? = null
    private var pendingPlayedJob: Job? = null

    private fun schedulePlayedReport(channelId: Int) {
        flushPlayedReport()
        synchronized(playedReportLock) {
            pendingPlayedChannelId = channelId
            pendingPlayedJob = ioCoroutineScope.launch {
                delay(PLAYED_REPORT_DELAY_SECONDS.seconds)
                flushPlayedReport()
            }
        }
    }

    private fun flushPlayedReport() {
        val channelId: Int?
        val job: Job?
        synchronized(playedReportLock) {
            channelId = pendingPlayedChannelId
            job = pendingPlayedJob
            pendingPlayedChannelId = null
            pendingPlayedJob = null
        }
        job?.cancel()
        if (channelId != null) {
            ioCoroutineScope.launch {
                runCatching { channelRepository.reportPlayed(channelId) }
                    .onFailure { timber.w(it, "reportPlayed failed") }
            }
        }
    }

    override fun clearCache() {
        cache.keys.forEach {
            cache.getCachedSpans(it).forEach { span ->
                cache.removeSpan(span)
            }
        }
    }

    override fun chooseTrack(group: TrackGroup, index: Int) {
        val currentPlayer = player.value ?: return
        val type = group.type
        val override = TrackSelectionOverride(group, index)
        currentPlayer.trackSelectionParameters = currentPlayer.trackSelectionParameters
            .buildUpon()
            .setOverrideForType(override)
            .setTrackTypeDisabled(type, false)
            .build()
    }

    override fun clearTrack(type: @C.TrackType Int) {
        val currentPlayer = player.value ?: return
        val builder = currentPlayer.trackSelectionParameters
            .buildUpon()
            .clearOverridesOfType(type)
        if (type == C.TRACK_TYPE_TEXT) {
            builder.setTrackTypeDisabled(type, true)
        } else {
            builder.setTrackTypeDisabled(type, false)
        }
        currentPlayer.trackSelectionParameters = builder.build()
    }

    override val cacheSpace: Flow<Long> = flow {
        while (true) {
            emit(cache.cacheSpace)
            delay(1.seconds)
        }
    }
        .flowOn(Dispatchers.IO)

    override suspend fun reloadThumbnail(channelUrl: String): Uri? {
        val channelPreference = getChannelPreference(channelUrl)
        // A thumbnail whose file was purged must not be handed to the UI as if it still existed.
        return channelPreference?.thumbnail?.takeIf { uri ->
            uri.scheme != "file" || uri.toLocalFile()?.isFile == true
        }
    }

    private val thumbnailDir by lazy {
        context.cacheDir.resolve("thumbnails").apply {
            if (!exists()) {
                mkdirs()
            }
        }
    }

    private val thumbnailPolicy = ThumbnailRefreshPolicy()

    // Each capture opens the live stream and decodes a frame, so only a couple may run at once.
    // Waiting for a permit is cancellable: channels scrolled off screen leave the queue before
    // any network or decoding work has started for them.
    private val thumbnailPermits = Semaphore(THUMBNAIL_PARALLELISM)
    private val thumbnailsPurged = AtomicBoolean(false)

    private fun Uri?.toLocalFile(): File? =
        this?.takeIf { it.scheme == "file" }?.path?.let { File(it) }

    private fun purgeStaleThumbnails() {
        if (!thumbnailsPurged.compareAndSet(false, true)) return
        val cutoff = System.currentTimeMillis() - THUMBNAIL_PURGE_AGE_MS
        thumbnailDir.listFiles()?.forEach { file ->
            if (file.isFile && file.lastModified() < cutoff) file.delete()
        }
    }

    override suspend fun syncThumbnail(channelUrl: String): Uri? = withContext(Dispatchers.IO) {
        purgeStaleThumbnails()
        thumbnailPermits.withPermit {
            val now = System.currentTimeMillis()
            // Read inside the permit: a request queued ahead of this one may just have captured it.
            val existingUri = getChannelPreference(channelUrl)?.thumbnail
            val existingFile = existingUri.toLocalFile()
            val existingUsable = existingFile != null && existingFile.isFile
            val existing = existingUri.takeIf { existingUsable }

            if (existingFile != null && existingUsable &&
                thumbnailPolicy.isFresh(existingFile.lastModified(), now)
            ) {
                return@withPermit existing
            }
            if (thumbnailPolicy.isBackedOff(channelUrl, now)) {
                return@withPermit existing
            }

            val thumbnail = Codecs.getThumbnail(context, channelUrl.toUri())
            if (thumbnail == null) {
                thumbnailPolicy.recordFailure(channelUrl, now)
                // Keep showing the old thumbnail rather than dropping back to the plain cover.
                return@withPermit existing
            }
            thumbnailPolicy.recordSuccess(channelUrl)
            ensureActive()

            val filename = UUID.randomUUID().toString() + ".jpeg"
            val file = File(thumbnailDir, filename)
            while (!file.createNewFile()) {
                ensureActive()
                file.delete()
            }
            FileOutputStream(file).use {
                thumbnail.compress(Bitmap.CompressFormat.JPEG, 50, it)
            }
            val uri = file.toUri()
            addChannelPreference(
                channelUrl,
                getChannelPreference(channelUrl)?.copy(
                    thumbnail = uri
                ) ?: ChannelPreference(thumbnail = uri)
            )
            // Replaced thumbnails used to pile up in the cache forever.
            if (existingFile != null && existingFile.parentFile == thumbnailDir) {
                existingFile.delete()
            }
            uri
        }
    }

    private fun createPlayer(
        mediaSourceFactory: MediaSource.Factory,
        tunneling: Boolean,
        tuning: PlaybackTuning,
        listener: Player.Listener,
    ): ExoPlayer = ExoPlayer.Builder(context)
        .setMediaSourceFactory(mediaSourceFactory)
        .setRenderersFactory(renderersFactory)
        .setTrackSelector(createTrackSelector(tunneling, tuning))
        .setLoadControl(createLoadControl(tuning.bufferSize))
        .setHandleAudioBecomingNoisy(true)
        .build()
        .apply {
            val attributes = AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build()
            setAudioAttributes(attributes, true)
            playWhenReady = true
            addListener(listener)
        }

    private fun preparePlayer(
        generation: Long,
        mediaSourceFactory: MediaSource.Factory,
        mediaSource: MediaSource,
        mediaExtractor: MediaExtractorCompat,
        tunneling: Boolean,
        tuning: PlaybackTuning,
    ): ExoPlayer? {
        var result: ExoPlayer? = null
        providerSessionState.runIfCurrent(generation) {
            synchronized(playerLifecycleLock) {
                val preparedPlayer = player.value ?: run {
                    val listener = createPlayerListener(generation)
                    createPlayer(
                        mediaSourceFactory = mediaSourceFactory,
                        tunneling = tunneling,
                        tuning = tuning,
                        listener = listener,
                    ).also { createdPlayer ->
                        timber.d("player instance updated")
                        activePlayerListener = listener
                        activePlayerGeneration = generation
                        player.value = createdPlayer
                    }
                }
                if (activePlayerGeneration == generation) {
                    extractor = mediaExtractor
                    preparedPlayer.setMediaSource(mediaSource)
                    preparedPlayer.prepare()
                    result = preparedPlayer
                }
            }
        }
        return result
    }

    private fun createPlayerListener(generation: Long): Player.Listener =
        object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                handleVideoSizeChanged(generation, videoSize)
            }

            override fun onPlaybackStateChanged(state: Int) {
                handlePlaybackStateChanged(generation, state)
            }

            override fun onPlayerErrorChanged(exception: PlaybackException?) {
                handlePlayerErrorChanged(generation, exception)
            }

            override fun onTracksChanged(tracks: Tracks) {
                handleTracksChanged(generation, tracks)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                handleIsPlayingChanged(generation, isPlaying)
            }
        }

    private val renderersFactory: RenderersFactory by lazy {
        Codecs.createRenderersFactory(context)
    }

    private fun createLoadControl(bufferSize: Int): DefaultLoadControl {
        val (min, max, forPlayback, afterStall) = BufferSize.durations(bufferSize)
        return DefaultLoadControl.Builder()
            .setBufferDurationsMs(min, max, forPlayback, afterStall)
            .setPrioritizeTimeOverSizeThresholds(true)
            .setBackBuffer(0, false)
            .build()
    }

    private fun createTrackSelector(
        tunneling: Boolean,
        tuning: PlaybackTuning,
    ): TrackSelector {
        val adaptiveFactory = if (tuning.smoothQualitySwitching) {
            // Go up slowly, come down quickly, trust less of the measured bandwidth.
            AdaptiveTrackSelection.Factory(20_000, 8_000, 25_000, 0.6f)
        } else {
            AdaptiveTrackSelection.Factory(20_000, 25_000, 25_000, 0.65f)
        }
        return DefaultTrackSelector(context, adaptiveFactory).apply {
            setParameters(
                buildUponParameters()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .setTunnelingEnabled(tunneling)
                    .also { it.applyVideoQuality(tuning.videoQuality) }
            )
        }
    }

    private fun createHttpDataSourceFactory(
        url: String,
        userAgent: String?,
        requestHeaders: Map<String, String>,
        providerPlayback: Boolean,
        providerPlaybackAllowsCrossOrigin: Boolean,
        networkTimeout: Int,
    ): DataSource.Factory {
        val baseClient = if (providerPlayback) {
            providerOkHttpClient.withProviderPlaybackHeaders(
                entryUrl = url,
                headers = requestHeaders,
                allowCrossOriginRequests = providerPlaybackAllowsCrossOrigin,
            )
        } else {
            okHttpClient
        }
        val client = NetworkTimeout.seconds(networkTimeout)
            ?.let { (connect, read) ->
                // Slow networks need more time to connect and to deliver each chunk.
                baseClient.newBuilder()
                    .connectTimeout(connect, TimeUnit.SECONDS)
                    .readTimeout(read, TimeUnit.SECONDS)
                    .build()
            }
            ?: baseClient
        val upstream = OkHttpDataSource.Factory(client)
            .setUserAgent(userAgent)
        if (!providerPlayback) {
            upstream.setDefaultRequestProperties(requestHeaders)
        }
//        return if (cache) {
//            CacheDataSource.Factory()
//                .setUpstreamDataSourceFactory(upstream)
//                .setCache(cache)
//                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
//        }
        return upstream
    }

    private fun handleVideoSizeChanged(
        generation: Long,
        videoSize: VideoSize,
    ) {
        providerSessionState.runIfCurrent(generation) {
            timber.d("onVideoSizeChanged, [${videoSize.toRect()}]")
            size.value = videoSize.toRect()
        }
    }

    private fun handlePlaybackStateChanged(
        generation: Long,
        state: Int,
    ) {
        providerSessionState.runIfCurrent(generation) {
            playbackState.value = state
            if (state == Player.STATE_ENDED) {
                closeProviderSessionAsync(
                    session = providerSessionState.detach(generation),
                    reason = ProviderPlaybackCloseReason.ENDED,
                )
            }
            playbackStateEvent.value = PlaybackStateEvent(
                generation = generation,
                state = state,
            )
        }
    }

    // "Only when failed": when playback fails (not when it ends), try again a few times.
    @Volatile
    private var failureReconnectAttempts = 0

    @Volatile
    private var failureReconnectUrl = ""

    private fun isTransientNetworkError(errorCode: Int): Boolean = when (errorCode) {
        PlaybackException.ERROR_CODE_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> true

        else -> false
    }

    private fun reconnectAfterFailure(generation: Long) {
        mainCoroutineScope.launch {
            val mode = settings[PreferencesKeys.RECONNECT_MODE]
            if (mode != ReconnectMode.RETRY && mode != ReconnectMode.RECONNECT) return@launch
            val url = chain.url
            if (url != failureReconnectUrl) {
                failureReconnectUrl = url
                failureReconnectAttempts = 0
            }
            if (failureReconnectAttempts >= 5) return@launch
            failureReconnectAttempts++
            val command = mediaCommand.value
            delay(3_000L * failureReconnectAttempts) // wait longer after each failure
            val replayGeneration = providerSessionState.beginGenerationIfCurrent(generation)
                ?: return@launch
            replay(
                generation = replayGeneration,
                command = command,
            )
        }
    }

    private fun handlePlayerErrorChanged(
        generation: Long,
        exception: PlaybackException?,
    ) {
        providerSessionState.runIfCurrent(generation) {
            when (val errorCode = exception?.errorCode) {
                PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> {
                    timber.w("onPlayerErrorChanged, ERROR_CODE_BEHIND_LIVE_WINDOW, trying to replay")
                    playerForGeneration(generation)?.let {
                        it.seekToDefaultPosition()
                        it.prepare()
                    }
                }

                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED -> {
                    timber.w(
                        "onPlayerErrorChanged, ${PlaybackException.getErrorCodeName(errorCode)}"
                    )
                    when (val chain = chain) {
                        is MimetypeChain.Remembered -> {
                            ioCoroutineScope.launch {
                                val channelPreference = getChannelPreference(chain.url)
                                if (channelPreference != null) {
                                    addChannelPreference(
                                        chain.url,
                                        channelPreference.copy(mineType = null)
                                    )
                                }
                            }
                        }

                        else -> {}
                    }
                    if (chain.hasNext()) {
                        val next = chain.next()
                        chain = next
                        when (next) {
                            is MimetypeChain.Unsupported -> {
                                playbackException.value = exception
                                closeProviderSessionForGenerationAsync(
                                    generation = generation,
                                    reason = ProviderPlaybackCloseReason.PLAYBACK_FAILED,
                                )
                            }

                            else -> mainCoroutineScope.launch {
                                tryPlay(
                                    generation = generation,
                                    applyContinueWatching = false,
                                )
                            }
                        }
                    }
                }

                PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> {
                    playbackException.value = exception
                    closeProviderSessionForGenerationAsync(
                        generation = generation,
                        reason = ProviderPlaybackCloseReason.PLAYBACK_FAILED,
                    )
                    reconnectAfterFailure(generation)
                }

                else -> {
                    if (exception != null) {
                        timber.e(exception, PlaybackException.getErrorCodeName(exception.errorCode))
                        closeProviderSessionForGenerationAsync(
                            generation = generation,
                            reason = ProviderPlaybackCloseReason.PLAYBACK_FAILED,
                        )
                        // Retrying cannot fix a decoder, DRM, cleartext or "file not found"
                        // error; it would only keep the loading screen up for minutes.
                        if (isTransientNetworkError(exception.errorCode)) {
                            reconnectAfterFailure(generation)
                        }
                    }
                    playbackException.value = exception
                }
            }
        }
    }

    private fun handleTracksChanged(
        generation: Long,
        tracks: Tracks,
    ) {
        providerSessionState.runIfCurrent(generation) {
            tracksGroups.value = tracks.groups
        }
    }

    private fun handleIsPlayingChanged(
        generation: Long,
        isPlaying: Boolean,
    ) {
        providerSessionState.runIfCurrent(generation) {
            this.isPlaying.value = isPlaying
            if (isPlaying) failureReconnectAttempts = 0
        }
    }

    private fun playerForGeneration(generation: Long): ExoPlayer? =
        synchronized(playerLifecycleLock) {
            player.value.takeIf { activePlayerGeneration == generation }
        }

    override fun pauseOrContinue(value: Boolean) {
        player.value?.apply {
            if (!value) pause() else {
                playWhenReady = true
                prepare()
            }
        }
    }

    override fun updateSpeed(race: Float) {
        player.value?.apply {
            setPlaybackSpeed(race.coerceAtLeast(0.1f))
        }
    }

    override val cwPosition = MutableSharedFlow<Long>(replay = 1)

    override suspend fun onResetPlayback(channelUrl: String) {
        cwPosition.emit(-1L)
        resetContinueWatching(channelUrl, ignorePositionCondition = true)
        val currentPlayer = player.value ?: return
        if (currentPlayer.isCommandAvailable(Player.COMMAND_SEEK_TO_DEFAULT_POSITION)) {
            currentPlayer.seekToDefaultPosition()
        }
    }

    override suspend fun getCwPosition(channelUrl: String): Long {
        val channelPreference = getChannelPreference(channelUrl)
        return channelPreference?.cwPosition ?: -1L
    }

    private suspend fun onPlaybackIdle() {}
    private suspend fun onPlaybackBuffering() {}

    private suspend fun onPlaybackReady(generation: Long) {
        if (!providerSessionState.isCurrent(generation)) return
        timber.d("onPlaybackReady, trying the playChain $chain")
        when (val chain = chain) {
            is MimetypeChain.Remembered -> {
                storeContinueWatching(chain.url)
            }

            is MimetypeChain.Trying -> {
                val channelPreference = getChannelPreference(chain.url)
                if (!providerSessionState.isCurrent(generation)) return
                addChannelPreference(
                    chain.url,
                    channelPreference?.copy(mineType = chain.mimetype)
                        ?: ChannelPreference(mineType = chain.mimetype)
                )
                storeContinueWatching(chain.url)
            }

            else -> {}
        }
    }

    private suspend fun onPlaybackEnded(generation: Long) {
        if (!providerSessionState.isCurrent(generation)) return
        val channelUrl = chain.url
        if (
            settings[PreferencesKeys.RECONNECT_MODE] == ReconnectMode.RECONNECT &&
            providerSessionState.isCurrent(generation)
        ) {
            val command = mediaCommand.value
            mainCoroutineScope.launch {
                val replayGeneration = providerSessionState.beginGenerationIfCurrent(generation)
                    ?: return@launch
                replay(
                    generation = replayGeneration,
                    command = command,
                )
            }
        }
        if (
            channelUrl.isNotEmpty() &&
            providerSessionState.isCurrent(generation)
        ) {
            resetContinueWatching(channelUrl)
        }
    }

    private fun closeProviderSessionForGenerationAsync(
        generation: Long,
        reason: ProviderPlaybackCloseReason,
    ) {
        closeProviderSessionAsync(
            session = providerSessionState.detach(generation),
            reason = reason,
        )
    }

    private fun closeProviderSessionAsync(
        session: ProviderPlaybackSession?,
        reason: ProviderPlaybackCloseReason,
    ) {
        if (session == null) return
        providerSessionCloseQueue.enqueue(session.accountId) {
            closeProviderSession(session, reason)
        }
    }

    private suspend fun closeProviderSession(
        session: ProviderPlaybackSession?,
        reason: ProviderPlaybackCloseReason,
    ) {
        if (session == null) return
        runCatching {
            subscriptionProviderRepository.closePlayback(session, reason)
        }.onFailure { exception ->
            timber.w(exception, "Failed to close provider playback session")
        }
    }

    @OptIn(FlowPreview::class)
    private suspend fun storeContinueWatching(channelUrl: String) {
        timber.d("start storeContinueWatching")
        // avoid memory leaks caused by loops
        fun checkContinueWatching(): Boolean {
            val currentPlayer = player.value ?: return false
            return continueWatchingCondition.isStoringSupported(currentPlayer)
        }
        if (!checkContinueWatching()) {
            timber.w("failed to storeContinueWatching, playback is not supported.")
            return
        }
        playbackPosition
            .sample(5.seconds)
            .collect { newCwPosition ->
                timber.d("storeContinueWatching, received new position: $newCwPosition")
                if (newCwPosition == -1L) return@collect
                val channelPreference = getChannelPreference(channelUrl)
                addChannelPreference(
                    channelUrl,
                    channelPreference?.copy(cwPosition = newCwPosition)
                        ?: ChannelPreference(cwPosition = newCwPosition)
                )
            }
    }

    private suspend fun restoreContinueWatching(player: Player, channelUrl: String) {
        val channelPreference = getChannelPreference(channelUrl)
        val cachedCwPosition = channelPreference?.cwPosition?.takeIf { it != -1L } ?: run {
            cwPosition.emit(-1L)
            return
        }
        withContext(Dispatchers.Main) {
            if (continueWatchingCondition.isRestoringSupported(player)) {
                timber.d("restoreContinueWatching, $cachedCwPosition")
                cwPosition.emit(cachedCwPosition)
                player.seekTo(cachedCwPosition)
            }
        }
    }

    private suspend fun resetContinueWatching(
        channelUrl: String,
        ignorePositionCondition: Boolean = false
    ) {
        timber.d("resetContinueWatching, channelUrl=$channelUrl, ignorePositionCondition=$ignorePositionCondition")
        val channelPreference = getChannelPreference(channelUrl)
        val player = this@PlayerManagerImpl.player.value
        withContext(Dispatchers.Main) {
            if (player != null && continueWatchingCondition.isResettingSupported(
                    player,
                    ignorePositionCondition
                )
            ) {
                addChannelPreference(
                    channelUrl,
                    channelPreference?.copy(cwPosition = -1L) ?: ChannelPreference(cwPosition = -1L)
                )
            }
        }
    }

    private var chain: MimetypeChain = MimetypeChain.Unsupported("")

    /**
     * Get the kodi url options like this:
     * http://host[:port]/directory/file?a=b&c=d|option1=value1&option2=value2
     * Will get:
     * {option1=value1, option2=value2}
     *
     * https://kodi.wiki/view/HTTP
     */
    private fun String.readKodiUrlOptions(): Map<String, String?> {
        val index = this.indexOf('|')
        if (index == -1) return emptyMap()
        val options = this.drop(index + 1).split("&")
        return options
            .filter { it.isNotBlank() }
            .associate {
                val pair = it.split("=")
                val key = pair.getOrNull(0).orEmpty()
                val value = pair.getOrNull(1)
                key to value
            }
    }

    /**
     * Read user-agent appended to the channelUrl.
     * If there is no result from url, it will use playlist user-agent instead.
     */
    private fun getUserAgent(channelUrl: String, playlist: Playlist?): String? {
        val kodiUrlOptions = channelUrl.readKodiUrlOptions()
        val userAgent = kodiUrlOptions[KodiAdaptions.HTTP_OPTION_UA] ?: playlist?.userAgent
        return userAgent
    }

    private suspend fun getChannelPreference(channelUrl: String): ChannelPreference? {
        if (channelUrl.isEmpty()) return null
        return channelPreferenceProvider[channelUrl]
    }

    private suspend fun addChannelPreference(
        channelUrl: String,
        channelPreference: ChannelPreference
    ) {
        if (channelUrl.isEmpty()) return
        channelPreferenceProvider[channelUrl] = channelPreference
    }
}

private const val PLAYED_REPORT_DELAY_SECONDS = 15

/** Playback options chosen by the user in Settings. */
private data class PlaybackTuning(
    val videoQuality: Int,
    val bufferSize: Int,
    val networkTimeout: Int,
    val retryCount: Int,
    val liveDelaySeconds: Int,
    val smoothQualitySwitching: Boolean,
)

/**
 * Applies the user's video quality choice. [VideoQuality.AUTO] removes every cap.
 * A video track picked manually from the player menu is cleared so the new
 * quality takes effect.
 */
private fun TrackSelectionParameters.Builder.applyVideoQuality(
    quality: Int
): TrackSelectionParameters.Builder {
    clearOverridesOfType(C.TRACK_TYPE_VIDEO)
    setForceLowestBitrate(quality == VideoQuality.LOWEST)
    if (quality == VideoQuality.AUTO || quality == VideoQuality.LOWEST) {
        clearVideoSizeConstraints()
        setMaxVideoBitrate(Int.MAX_VALUE)
    } else {
        setMaxVideoSize(Int.MAX_VALUE, quality)
        setMaxVideoBitrate(VideoQuality.maxBitrate(quality) ?: Int.MAX_VALUE)
    }
    return this
}

private fun TrackSelectionParameters.withVideoQuality(quality: Int): TrackSelectionParameters =
    buildUpon().applyVideoQuality(quality).build()

fun VideoSize.toRect(): Rect {
    return Rect(0, 0, width, height)
}

private data class PlaybackStateEvent(
    val generation: Long,
    val state: @Player.State Int,
)

private sealed class MimetypeChain(val url: String) {
    class Remembered(
        url: String,
        val mimeType: String
    ) : MimetypeChain(url)

    class Unspecified(url: String) : MimetypeChain(url)
    class Trying(url: String, val mimetype: String) : MimetypeChain(url)
    class Unsupported(url: String) : MimetypeChain(url)

    companion object {
        val ORDERS = arrayOf(
            MimeTypes.APPLICATION_SS,
            MimeTypes.APPLICATION_M3U8,
            MimeTypes.APPLICATION_MPD,
            MimeTypes.APPLICATION_RTSP
        )
    }

    override fun toString(): String = when (this) {
        is Unspecified -> "Unspecified[$url]"
        is Trying -> "Trying[$url, $mimetype]"
        is Remembered -> "Remembered[$url, $mimeType]"
        is Unsupported -> "Unsupported[$url]"
    }

    operator fun hasNext(): Boolean = this !is Unsupported

    operator fun next(): MimetypeChain = when (this) {
        is Unspecified -> Trying(url, ORDERS.first())
        is Trying -> {
            ORDERS
                .getOrNull(ORDERS.indexOf(mimetype) + 1)
                ?.let { Trying(url, it) }
                ?: Unsupported(url)
        }

        is Remembered -> Unspecified(url)

        else -> throw IllegalArgumentException()
    }
}

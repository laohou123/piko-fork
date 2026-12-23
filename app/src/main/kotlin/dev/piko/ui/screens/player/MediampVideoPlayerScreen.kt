package dev.piko.ui.screens.player

import dev.piko.shared.i18n.tr
import dev.piko.ui.components.SheetAction

import dev.piko.ui.ObserveMessages

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.view.KeyEvent
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import dev.piko.MainActivity
import dev.piko.R
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import dev.piko.shared.media.player.isPlayerSubtitleName
import dev.piko.shared.naming.av.matchAvFile
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.platform.LocalPikoPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.SnackbarHostState
import dev.piko.ui.components.PikoSnackbarHost
import dev.piko.ui.components.showBrief
import dev.piko.ui.components.showError
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import dev.piko.data.auth.PlayerGestureDefaults
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.piko.PikoApplication
import dev.piko.download.DownloadStatus
import dev.piko.platform.isAndroidLocalPathPresent
import dev.piko.shared.media.player.CloudImageFetchResult
import dev.piko.shared.media.player.KeyframeMark
import dev.piko.shared.media.player.PlayerScreenState
import dev.piko.shared.media.player.SubtitleStylePrefs
import io.github.nihildigit.pikpak.FileStat
import java.io.File
import androidx.compose.runtime.collectAsState
import dev.piko.ui.format.formatDurationMillis

/** 确认云端到底有没有缩略图的最长等待；超时按「无法确认」处理，绝不据此重截。 */
private const val CLOUD_IMAGE_CHECK_TIMEOUT_MILLIS = 10_000L

/**
 * 等目标位置真正出画：位置已跳到附近、不在准备/缓冲/定位中，并且已经开始出帧。
 * 超时返回 false，宁可这次不截，也不要截到旧帧或黑屏。
 */
private suspend fun awaitKeyframeFrameReady(
    state: PlayerScreenState,
    targetMillis: Long,
    timeoutMillis: Long = 15_000L,
): Boolean = withTimeoutOrNull(timeoutMillis) {
    snapshotFlow { Triple(state.positionMillis, state.isLoading, state.isFirstFrameReady) }
        .first { (position, loading, firstFrame) ->
            abs(position - targetMillis) <= 2_000L && !loading && firstFrame
        }
    true
} != null

/**
 * 抓到一张非黑屏截图为止（最多 [attempts] 次，每次间隔 [intervalMillis]）。
 * 平台截图实现会把疑似黑屏的帧判为失败返回 null，所以这里看到 null 就稍等再试。
 */
private suspend fun captureKeyframeWithRetry(
    store: KeyframeImageStore,
    mediaKey: String,
    mark: KeyframeMark,
    attempts: Int = 8,
    intervalMillis: Long = 300L,
): Boolean {
    repeat(attempts) { attempt ->
        if (attempt > 0) delay(intervalMillis)
        if (store.capture(mediaKey, mark.id, mark.positionMillis) != null) return true
    }
    return false
}

/**
 * Android 播放器。取流策略、续播与重连在共用的 [PlayerScreenState]，播放后端是 libmpv，
 * 控件是 ui 模块里两端共用的 [MobilePlayerControls]；这里只负责画面表面与系统胶水
 * （横竖屏、常亮、生命周期、窗口亮度与系统媒体音量）。
 *
 * 名字沿用 MediaMP 时期的入口，导航处的调用无需改动。
 */
@Composable
fun MediampVideoPlayerScreen(
    initialFileId: String,
    initialFileName: String,
    initialLocalPath: String? = null,
    initialStartMillis: Long? = null,
    onBackClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val app = PikoApplication.instance
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val driveRepo = app.driveRepository

    var siblingVideos by remember(initialFileId) { mutableStateOf<List<FileStat>>(emptyList()) }

    val services = LocalPikoServices.current
    val preferences = services.preferences
    val platform = LocalPikoPlatform.current
    val backend = remember(initialFileId) {
        // 启动时已预热内存偏好快照，无锁直取，不在组合首帧阻塞主线程
        val snapshot = preferences.currentSnapshot
        MpvPlaybackBackend(
            context.applicationContext,
            hardwareDecoding = snapshot.hardwareDecoding,
            gpuCompatMode = platform.videoRenderCompatMode?.enabled?.value == true,
            initialSubtitleStyle = snapshot.subtitleStyle,
        )
    }
    val state = remember(initialFileId, backend) {
        PlayerScreenState(
            repository = app.mediampMediaRepository,
            backend = backend,
            scope = scope,
            initialFileId = initialFileId,
            initialFileName = initialFileName,
            initialLocalPath = initialLocalPath,
            initialStartMillis = initialStartMillis,
            resolveLocalPath = { fileId, hint ->
                hint?.takeIf { isAndroidLocalPathPresent(context, it) }
                    ?: completedDownloadPath(context, fileId)
                    ?: siblingVideos.find { it.id == fileId }?.let { app.downloadManager.findCompletedLocalPath(it) }
            },
            defaultMaxHeight = { preferences.playbackMaxHeightFlow.first() },
            aiSubtitleDecoder = AndroidAiSubtitlePcmDecoder(),
            aiSubtitleVadFactory = { dev.piko.shared.media.player.JvmSileroVadLoader.create() },
            initialAiSubtitleLanguage = preferences.currentSnapshot.aiSubtitleLanguage,
            onPersistAiSubtitleLanguage = { preferences.setAiSubtitleLanguage(it) },
            initialAiSubtitleOnDemand = preferences.currentSnapshot.aiSubtitleOnDemand,
            onPersistAiSubtitleOnDemand = { preferences.setAiSubtitleOnDemand(it) },
            initialAiSubtitleSavedSeconds = preferences.currentSnapshot.aiSubtitleSavedSeconds,
            onAddAiSubtitleSavedSeconds = { preferences.addAiSubtitleSavedSeconds(it) },
            calibrationStore = services.subtitleCalibrations,
            driveSubtitleSaver = services.driveSubtitleSaver,
            resolveVideoParentId = { vid ->
                driveRepo.knownParentOf(vid)
                    ?: driveRepo.knownFile(vid)?.parentId
                    ?: driveRepo.locateFolder(vid).getOrNull()?.lastOrNull()?.id
                    ?: driveRepo.getFileDetail(vid).getOrNull()?.parentId
            },
            isTargetFolderLocked = { account, folderId ->
                folderId in services.receivingActivity.exclusiveRoots(account)
            },
            openLocalRandomAccess = { path ->
                openAndroidLocalRandomAccess(context, path)
            },
        ).also { created ->
            // 连播中开出来的这一段：片尾交回连播去换段，别自己跳同作品的下一集
            if (services.randomKeyframes.isPlaying(initialFileId)) created.holdOnEnd = true
        }
    }
    // 作品收藏（与海报墙收藏夹同一份数据）：按文件名认番号，认不出就不给入口
    val currentWorkCode = remember(state.fileId, state.title) { matchAvFile(state.title)?.code }
    var favorite by remember { mutableStateOf(false) }
    LaunchedEffect(state.fileId, currentWorkCode) {
        favorite = currentWorkCode?.let { services.libraryStore?.isWorkFavorite(it) } ?: false
    }
    val aiSubtitleState by state.aiSubtitleState.collectAsStateWithLifecycle()
    DisposableEffect(state, backend) {
        onDispose {
            try {
                state.release()
            } finally {
                backend.release()
            }
        }
    }

    // 是否处于主动开启的沉浸全屏。原先把 isLandscape 当全屏只适合手机：平板本来就是横屏，或手机开启自动旋转后
    // 直接横握打开视频，把 isLandscape 当全屏会导致第一次按返回键只调一次 setPortrait()（平板不转屏或手机转回竖屏），
    // 需要按两次甚至在横屏平板上永远无法通过返回手势退出播放器（Issue #30）。
    var isFullscreen by rememberSaveable { mutableStateOf(false) }
    val orientationController = rememberOrientationController()

    // 全屏时屏幕方向跟着片子走：横片横屏，竖片竖屏。与桌面端转画面时窗口横竖对调是同一件事
    fun enterFullscreen(landscapeVideo: Boolean) {
        isFullscreen = true
        if (landscapeVideo) orientationController.setLandscape() else orientationController.setPortraitFullscreen()
    }

    fun exitFullscreen() {
        isFullscreen = false
        orientationController.resetOrientation()
    }
    val brightness = rememberWindowBrightness()
    val mediaVolume = rememberMediaVolume()
    val snackbarHostState = remember { SnackbarHostState() }
    var playerBusyMessage by remember { mutableStateOf<String?>(null) }
    val isSpoilerBlurEnabled by app.sessionManager.spoilerBlurFlow.collectAsStateWithLifecycle(
        initialValue = app.sessionManager.currentSnapshot.spoilerBlurEnabled,
    )
    val seekStepSeconds by preferences.playerSeekStepSecondsFlow
        .collectAsStateWithLifecycle(initialValue = PlayerGestureDefaults.SEEK_STEP_SECONDS)
    val longPressSpeed by preferences.playerBoostSpeedFlow
        .collectAsStateWithLifecycle(initialValue = PlayerGestureDefaults.BOOST_SPEED)
    val playerLayoutPrefs by preferences.playerLayoutPrefsFlow
        .collectAsStateWithLifecycle(initialValue = preferences.currentSnapshot.playerLayout)
    val subtitleStyle by preferences.subtitleStylePrefsFlow
        .collectAsStateWithLifecycle(initialValue = preferences.currentSnapshot.subtitleStyle)
    LaunchedEffect(backend, subtitleStyle) {
        backend.setSubtitleStyle(subtitleStyle)
    }
    var listenMode by rememberSaveable(initialFileId) { mutableStateOf(false) }
    val showListen = !state.isImage && (state.isAudioFile || listenMode)

    LaunchedEffect(initialFileId) {
        val siblings = driveRepo.siblingMedia(initialFileId)
        siblingVideos = siblings.videos
        state.playlist = playlistOf(siblingVideos, app.sessionManager, siblings.subtitles, currentFileId = initialFileId)
    }

    // 内存任务表 App 重启就空：同目录元数据到了之后，用磁盘再验一次，
    // 下好的片子直接从当前位置换到本地文件，不必再从云端取流
    LaunchedEffect(state.fileId, siblingVideos) {
        if (state.isLocalPlayback) return@LaunchedEffect
        val stat = siblingVideos.find { it.id == state.fileId } ?: return@LaunchedEffect
        app.downloadManager.findCompletedLocalPath(stat)?.let(state::useLocalCopy)
    }

    ObserveMessages(state.messages, snackbarHostState)

    val calibrationHost = rememberSubtitleCalibrationHostController(
        state = state,
        scope = scope,
        snackbarHostState = snackbarHostState,
        platform = LocalPikoPlatform.current,
    )

    // 弹出选择框时正在放的视频。回调只带 URI，选文件与复制期间可能已连播到下一集；
    // 选择框开着时 Activity 可能被重建，所以存进 rememberSaveable
    var subtitlePickedFor by rememberSaveable { mutableStateOf("") }
    val subtitleLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val videoFileId = subtitlePickedFor
        scope.launch {
            when (val copied = withContext(Dispatchers.IO) { copySubtitleToCache(context, uri) }) {
                is LocalSubtitle.Copied -> state.addLocalSubtitle(videoFileId, copied.file.absolutePath, copied.file.name)
                LocalSubtitle.Unsupported -> snackbarHostState.showError(tr("不支持此字幕格式", "Unsupported subtitle format", "未対応の字幕形式です", "지원하지 않는 자막 형식입니다", "不支援此字幕格式"))
                LocalSubtitle.Unreadable -> snackbarHostState.showError(tr("无法读取字幕文件", "Unable to read subtitle file", "字幕ファイルを読み込めません", "자막 파일을 읽을 수 없습니다", "無法讀取字幕檔案"))
            }
        }
    }
    // 字幕的 MIME 类型各家登记得不一，按类型过滤会把 .ass 这类藏起来，只能全列、选完按扩展名判断
    val pickLocalSubtitle: () -> Unit = remember(state, subtitleLauncher) {
        {
            subtitlePickedFor = state.fileId
            subtitleLauncher.launch(arrayOf("*/*"))
        }
    }

    LaunchedEffect(isFullscreen) {
        if (isFullscreen) orientationController.hideSystemBars() else orientationController.showSystemBars()
    }

    LaunchedEffect(showListen) {
        backend.setAudioOnlyMode(showListen)
        if (showListen && isFullscreen) exitFullscreen()
    }

    // 听音频 / 听视频模式允许系统正常息屏，仅在观看视频画面时保持屏幕常亮
    DisposableEffect(showListen) {
        val window = context.findActivity()?.window
        if (!showListen) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    // 视频模式退到后台时暂停（Surface 随 ON_STOP 销毁）；听音频 / 听视频模式允许息屏与后台继续播放
    val latestShowListen by androidx.compose.runtime.rememberUpdatedState(showListen)
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, state) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                state.flushProgress()
                if (!latestShowListen) state.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Android 系统媒体控制（AudioFocus + MediaSession + MediaStyle Notification）：
    // 只有持有 AudioFocus 的活跃 MediaSession 才能稳定接收蓝牙耳机按键路由
    val audioManager = remember(context) { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
    val audioFocusRequest = remember(audioManager, state) {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { focusChange ->
                when (focusChange) {
                    AudioManager.AUDIOFOCUS_LOSS,
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                    -> state.pause()
                }
            }
            .build()
    }
    LaunchedEffect(audioManager, audioFocusRequest, state.isPlaying, state.isImage) {
        if (!state.isImage && state.isPlaying) {
            runCatching { audioManager?.requestAudioFocus(audioFocusRequest) }
        }
    }
    DisposableEffect(audioManager, audioFocusRequest) {
        onDispose {
            runCatching { audioManager?.abandonAudioFocusRequest(audioFocusRequest) }
        }
    }

    val notificationManager = remember(context) { context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager }
    val latestSeekStepSeconds by androidx.compose.runtime.rememberUpdatedState(seekStepSeconds)
    val mediaSession = remember(context, state) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                MEDIA_CHANNEL_ID,
                tr("媒体播放", "Media playback", "メディア再生", "미디어 재생", "媒體播放"),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = tr("视频播放时的系统媒体控制", "System media controls during video playback", "動画再生中のシステムメディア操作", "동영상 재생 중 시스템 미디어 제어", "影片播放時的系統媒體控制")
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
        val sessionActivity = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        MediaSession(context, "PikoPlayer").apply {
            setSessionActivity(sessionActivity)
            setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val event = IntentCompat.getParcelableExtra(mediaButtonIntent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    if (event != null && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        when (event.keyCode) {
                            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                            KeyEvent.KEYCODE_HEADSETHOOK,
                            -> {
                                state.togglePlayPause()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                                state.play()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_PAUSE,
                            KeyEvent.KEYCODE_MEDIA_STOP,
                            -> {
                                state.pause()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                                state.playNext()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                                state.playPrevious()
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                                state.seekBy(latestSeekStepSeconds * 1_000L)
                                return true
                            }
                            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                                state.seekBy(-latestSeekStepSeconds * 1_000L)
                                return true
                            }
                        }
                    }
                    return super.onMediaButtonEvent(mediaButtonIntent)
                }

                override fun onPlay() = state.play()
                override fun onPause() = state.pause()
                override fun onStop() = state.pause()
                override fun onSkipToNext() = state.playNext()
                override fun onSkipToPrevious() = state.playPrevious()
                override fun onFastForward() = state.seekBy(latestSeekStepSeconds * 1_000L)
                override fun onRewind() = state.seekBy(-latestSeekStepSeconds * 1_000L)
                override fun onSeekTo(pos: Long) = state.seekTo(pos)
            })
            isActive = true
        }
    }
    DisposableEffect(mediaSession) {
        onDispose {
            runCatching { notificationManager.cancel(MEDIA_NOTIFICATION_ID) }
            mediaSession.isActive = false
            mediaSession.release()
        }
    }
    val artistLabel = remember(state.currentEntry, state.title) {
        state.currentEntry?.sectionLabel?.takeIf { it.isNotBlank() && it != state.title } ?: "Piko"
    }
    LaunchedEffect(mediaSession, state.title, artistLabel, state.durationMillis, state.isImage) {
        if (!state.isImage) {
            mediaSession.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, state.title)
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, state.title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, artistLabel)
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, artistLabel)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, state.durationMillis.coerceAtLeast(0L))
                    .build(),
            )
        } else {
            runCatching { notificationManager.cancel(MEDIA_NOTIFICATION_ID) }
        }
    }
    LaunchedEffect(mediaSession, state.title, artistLabel, state.isPlaying, state.isImage) {
        if (!state.isImage && state.title.isNotEmpty()) {
            val hasPermission = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            if (hasPermission) {
                val openIntent = PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val notification = Notification.Builder(context, MEDIA_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_piko)
                    .setContentTitle(state.title)
                    .setContentText(artistLabel)
                    .setSubText("Piko")
                    .setContentIntent(openIntent)
                    .setOngoing(state.isPlaying)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setStyle(Notification.MediaStyle().setMediaSession(mediaSession.sessionToken))
                    .build()
                runCatching { notificationManager.notify(MEDIA_NOTIFICATION_ID, notification) }
            }
        }
    }
    LaunchedEffect(mediaSession, state) {
        var lastPlaybackState = -1
        var lastActions = -1L
        var lastSpeed = Float.NaN
        var lastReportedPosMs = -1L
        var lastReportedElapsedMs = 0L
        snapshotFlow {
            Triple(
                state.isPlaying,
                state.isLoading,
                state.positionMillis / 1_000L,
            ) to Triple(
                state.playbackSpeed,
                (state.previousEntry != null) to (state.nextEntry != null),
                state.isImage,
            )
        }.collect { (playInfo, extraInfo) ->
            val (playing, loading, posSeconds) = playInfo
            val (speed, navFlags, isImg) = extraInfo
            val (hasPrev, hasNext) = navFlags
            if (!isImg) {
                var actions = PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_STOP or
                    PlaybackState.ACTION_SEEK_TO or
                    PlaybackState.ACTION_FAST_FORWARD or
                    PlaybackState.ACTION_REWIND
                if (hasPrev) actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
                if (hasNext) actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
                val playbackState = when {
                    loading -> PlaybackState.STATE_BUFFERING
                    playing -> PlaybackState.STATE_PLAYING
                    else -> PlaybackState.STATE_PAUSED
                }
                val effectiveSpeed = speed ?: 1f
                val posMs = (posSeconds * 1_000L).coerceAtLeast(0L)
                val nowElapsedMs = android.os.SystemClock.elapsedRealtime()
                val extrapolatedPosMs = if (lastPlaybackState == PlaybackState.STATE_PLAYING) {
                    lastReportedPosMs + ((nowElapsedMs - lastReportedElapsedMs) * lastSpeed).toLong()
                } else {
                    lastReportedPosMs
                }
                val unchanged = playbackState == lastPlaybackState &&
                    actions == lastActions &&
                    effectiveSpeed == lastSpeed &&
                    lastReportedPosMs >= 0L &&
                    kotlin.math.abs(posMs - extrapolatedPosMs) <= 1_500L
                if (!unchanged) {
                    lastPlaybackState = playbackState
                    lastActions = actions
                    lastSpeed = effectiveSpeed
                    lastReportedPosMs = posMs
                    lastReportedElapsedMs = nowElapsedMs
                    mediaSession.setPlaybackState(
                        PlaybackState.Builder()
                            .setActions(actions)
                            .setState(playbackState, posMs, effectiveSpeed)
                            .build(),
                    )
                }
            }
        }
    }

    val leave = remember(orientationController, onBackClick, calibrationHost) {
        {
            calibrationHost.guardUnsavedOnlineBefore {
                orientationController.resetOrientation()
                onBackClick()
            }
        }
    }

    BackHandler {
        when {
            isFullscreen -> exitFullscreen()
            listenMode && !state.isAudioFile -> listenMode = false
            else -> leave()
        }
    }
    val positionMillisProvider = remember(state) { { state.positionMillis } }
    val bufferedPositionMillisProvider = remember(state) { { state.bufferedPositionMillis } }
    val toggleFullscreen = remember(isFullscreen, orientationController, state) {
        // 比例还没拿到时按横片进，与原先一律横屏全屏相同
        { if (isFullscreen) exitFullscreen() else enterFullscreen(state.isLandscapeVideo != false) }
    }
    val handleSeekStepChange: (Int) -> Unit = remember(scope, preferences) {
        { scope.launch { preferences.setPlayerSeekStepSeconds(it) } }
    }
    val handleLongPressSpeedChange: (Float) -> Unit = remember(scope, preferences) {
        { scope.launch { preferences.setPlayerBoostSpeed(it) } }
    }
    val handleRotationChange: (Int) -> Unit = remember(state, isFullscreen, orientationController) {
        { degrees ->
            // 转了 90 度，片子横竖对调。全屏时屏幕跟着换方向；不在全屏时只转画面，页面照旧，
            // 如同桌面窗口最大化时不动窗口。新比例由后端观察 video-params 异步报回，这里按对调直接推算
            val turned = (degrees - state.rotationDegrees) % 180 != 0
            val landscapeVideo = state.isLandscapeVideo
            state.setRotation(degrees)
            if (turned && isFullscreen && landscapeVideo != null) enterFullscreen(!landscapeVideo)
        }
    }
    val pickDriveSubtitle: (FileStat) -> Unit = remember(state) {
        { file -> state.addDriveSubtitle(file.id, file.name) }
    }
    val mountOnlineSubtitle: (String, String, ByteArray, String?) -> Unit = remember(state) {
        { forFileId, name, utf8Bytes, language -> state.addOnlineSubtitle(forFileId, name, utf8Bytes, language) }
    }
    val handleSubtitleStylePreview: (SubtitleStylePrefs) -> Unit = remember(backend) {
        { backend.setSubtitleStyle(it) }
    }
    val handleSubtitleStyleChange: (SubtitleStylePrefs) -> Unit = remember(backend, scope, preferences) {
        { updated ->
            val sanitized = updated.sanitize()
            backend.setSubtitleStyle(sanitized)
            scope.launch { preferences.setSubtitleStylePrefs(sanitized) }
        }
    }

    // 关键帧标记：主键用 fileId（改名、移动、归档都不变，详情页也一定拿得到），
    // gcid 只作别名 —— 早期版本按 gcid 存过点，合并进来后照常显示。
    // 注意 gcid 要取 mediaInfo 的，storyboardSource 只在有 480P 转码档时才非空，不能当通用来源。
    val keyframeMediaKey = remember(state.fileId) {
        state.fileId.takeIf { it.isNotBlank() }
    }
    val keyframeAliases = remember(state.mediaInfo?.gcid, state.storyboardSource?.gcid) {
        listOfNotNull(
            state.mediaInfo?.gcid?.takeIf { it.isNotBlank() },
            state.storyboardSource?.gcid?.takeIf { it.isNotBlank() },
        ).distinct()
    }
    val keyframeImageStore = remember(backend, context) {
        AndroidKeyframeImageStore(
            filesDir = context.filesDir,
            surfaceView = { backend.videoSurfaceView },
            mpvScreenshot = { file -> backend.screenshotToFile(file.absolutePath) },
        )
    }
    val keyframeMarksFlow = remember(keyframeMediaKey) {
        services.keyframeMarks.marks(keyframeMediaKey.orEmpty())
    }
    val keyframeMarks by keyframeMarksFlow.collectAsState()
    // 从云端补下来的缩略图不会改标记列表，单独跟一个计数让面板重读文件
    val keyframeImageRevision by services.keyframeMarks.imageRevision.collectAsState()
    LaunchedEffect(keyframeMediaKey, keyframeAliases) {
        keyframeMediaKey?.let { services.keyframeMarks.ensureLoaded(it, keyframeAliases) }
    }
    // 从详情页点了没有缩略图的旧标记跳进来：只有云端口清单确认没有这张图时才重截一帧补回云端。
    // 网络不好、未登录等无法确认的情况一律不截，避免误覆盖云端已有的图；抓到的画面若是黑屏也不保存。
    LaunchedEffect(keyframeMediaKey, keyframeMarks, initialStartMillis, keyframeImageStore) {
        val mediaKey = keyframeMediaKey ?: return@LaunchedEffect
        val start = initialStartMillis ?: return@LaunchedEffect
        val mark = keyframeMarks.firstOrNull { abs(it.positionMillis - start) <= 1_500L } ?: return@LaunchedEffect
        if (keyframeImageStore.load(mediaKey, mark.id) != null) return@LaunchedEffect
        val cloud = withTimeoutOrNull(CLOUD_IMAGE_CHECK_TIMEOUT_MILLIS) {
            services.keyframeMarks.fetchImageFromCloud(mediaKey, mark.id)
        } ?: CloudImageFetchResult.FAILED
        if (cloud != CloudImageFetchResult.ABSENT) return@LaunchedEffect
        // 等云端检查期间画面可能已经播离标记点：必要时回到标记位置再截
        if (abs(state.positionMillis - mark.positionMillis) > 2_000L) {
            state.seekTo(mark.positionMillis)
        }
        if (!awaitKeyframeFrameReady(state, mark.positionMillis)) return@LaunchedEffect
        if (captureKeyframeWithRetry(keyframeImageStore, mediaKey, mark)) {
            services.keyframeMarks.notifyImageRestored(mediaKey, mark.id)
        }
    }

    // 「随机关键帧」连播：上下划直接换段（信息流那种手感），实际播满五分钟也自动换。
    // 划与计时是两条路：划走之后这一部会被整页重建，计时自然重来。
    val randomActive by services.randomKeyframes.activeFlow.collectAsState()
    val randomCanGoBack by services.randomKeyframes.canGoBack.collectAsState()
    // 进连播第一段时提一句怎么翻。放在换片之后不重复弹：连刷十几段每段都闪一次太吵
    LaunchedEffect(state.fileId) {
        val random = services.randomKeyframes
        if (randomActive && !random.hintShown) {
            random.hintShown = true
            snackbarHostState.showSnackbar("随机关键帧：上滑下一段，下滑回上一段")
        }
    }

    // 「随机关键帧」连播：这一段从标记点起播，一路放到片尾，播完自动接下一段。
    // 片尾信号由 PlayerScreenState 交回（holdOnEnd + endSignal），这里只负责去要下一个目标：
    // 不再有「播满五分钟」的硬切，一段就是完整的一段。
    LaunchedEffect(state.fileId, state.endSignal) {
        if (state.endSignal <= 0) return@LaunchedEffect
        val random = services.randomKeyframes
        if (!random.isPlaying(state.fileId)) return@LaunchedEffect
        if (random.advance() == null) {
            snackbarHostState.showSnackbar(noMoreKeyframesHint())
        }
    }

    CompositionLocalProvider(
        LocalPlayerLayoutPrefs provides playerLayoutPrefs,
        LocalKeyframeImageStore provides keyframeImageStore,
    ) {
        Box(modifier.fillMaxSize().background(Color.Black)) {
            if (state.isImage) {
                AsyncImage(
                    model = state.mediaInfo?.currentUrl,
                    contentDescription = state.title,
                    modifier = Modifier.fillMaxSize(),
                )
                PlayerTheme {
                    CustomizablePlayerTopBar(
                        title = state.title,
                        episodeLabel = null,
                        isLocalPlayback = state.isLocalPlayback,
                        onBackClick = leave,
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
                }
            } else if (showListen) {
                // 纯音频文件或主动切入「听视频」：不挂载 SurfaceView，mpv 音频不中断继续播放，切回视频无缝重建画面
                ListenScreen(
                    state = state,
                    onBackClick = leave,
                    volumeControl = mediaVolume,
                    onSwitchToVideo = if (!state.isAudioFile) ({ listenMode = false }) else null,
                    modifier = Modifier.fillMaxSize(),
                )
                PikoSnackbarHost(
                    hostState = snackbarHostState,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp),
                )
            } else {
                MpvVideoSurface(backend, Modifier.fillMaxSize())

                val baseFileActions = rememberPlayerFileActions(state.fileId, state.isLocalPlayback) { message ->
                    scope.launch { snackbarHostState.showSnackbar(message, withDismissAction = true) }
                }
                // 作品收藏与海报墙是同一份数据：按文件名认番号，认不出就不给入口
                val favoriteAction = currentWorkCode?.let { code ->
                    SheetAction(
                        icon = if (favorite) Icons.Filled.Star else Icons.Outlined.StarBorder,
                        label = if (favorite) {
                            tr("取消收藏", "Remove from favorites", "お気に入りから削除", "즐겨찾기 해제", "取消收藏")
                        } else {
                            tr("收藏", "Add to favorites", "お気に入りに追加", "즐겨찾기 추가", "收藏")
                        },
                        onClick = { scope.launch { favorite = services.libraryStore?.toggleWorkFavorite(code) ?: false } },
                    )
                }
                val playerFileActions = remember(baseFileActions, favoriteAction) {
                    baseFileActions + listOfNotNull(favoriteAction)
                }

                val platform = LocalPikoPlatform.current
                val scrubFrameCache = rememberScrubFrameCache(
                    state = state,
                    storyboardCache = app.services.storyboardCache,
                    mediaRepository = app.mediampMediaRepository,
                    platform = platform,
                )

                MobilePlayerControls(
                    title = state.title,
                    isLocalPlayback = state.isLocalPlayback,
                    isPlaying = state.isPlaying,
                    isLoading = state.isLoading,
                    loadingSpeedText = state.loadingSpeedText,
                    durationMillis = state.durationMillis,
                    positionMillisProvider = positionMillisProvider,
                    bufferedPositionMillisProvider = bufferedPositionMillisProvider,
                    playbackSpeed = state.playbackSpeed,
                    aspectRatio = state.aspectRatio,
                    cropRegion = state.cropRegion,
                    videoAspect = state.videoAspect,
                    qualityOptions = state.qualityOptions,
                    currentQuality = state.currentQuality,
                    autoResolvedQuality = state.autoResolvedQuality,
                    scrubFrameCache = scrubFrameCache,
                    errorMessage = state.errorMessage,
                    resumedFromMillis = state.resumedFromMillis,
                    onPlayPause = state::togglePlayPause,
                    onSeek = state::seekTo,
                    onSpeedChange = state::setSpeed,
                    onAspectRatioChange = state::setAspectRatio,
                    onCropRegionChange = state::setCropRegion,
                    videoZoomProvider = state::videoZoom,
                    isVideoZoomed = state.isVideoZoomed,
                    supportsVideoZoom = state.supportsVideoZoom,
                    videoZoomUsesCroppedSurface = state.videoZoomUsesCroppedSurface,
                    onVideoZoomChange = state::setVideoZoom,
                    onQualityChange = state::selectQuality,
                    onRetry = state::retry,
                    onRestartFromBeginning = state::restartFromBeginning,
                    onBack = leave,
                    onToggleFullscreen = toggleFullscreen,
                    isFullscreen = isFullscreen,
                    isLandscapeVideo = state.isLandscapeVideo,
                    playlist = state.playlist,
                    currentFileId = state.fileId,
                    // 随机连播时纵划换成「上一段/下一段关键帧」；平时仍是同一作品的上下集
                    hasPrevious = (randomActive && randomCanGoBack) || state.previousEntry != null,
                    hasNext = randomActive || state.nextEntry != null,
                    onPrevious = {
                        if (randomActive) {
                            scope.launch { services.randomKeyframes.goBack() }
                        } else {
                            calibrationHost.guardUnsavedOnlineBefore { state.playPrevious() }
                        }
                    },
                    onNext = {
                        if (randomActive) {
                            scope.launch {
                                if (services.randomKeyframes.advance() == null) {
                                    snackbarHostState.showSnackbar(noMoreKeyframesHint())
                                }
                            }
                        } else {
                            calibrationHost.guardUnsavedOnlineBefore { state.playNext() }
                        }
                    },
                    // 连播时整屏竖划都用来换段（左右两侧仍是亮度音量）
                    feedSwipe = randomActive,
                    onSelectEntry = { entry -> calibrationHost.guardUnsavedOnlineBefore { state.playEntry(entry) } },
                    hideEpisodeThumbnails = isSpoilerBlurEnabled,
                    seekStepSeconds = seekStepSeconds,
                    onSeekStepChange = handleSeekStepChange,
                    longPressSpeed = longPressSpeed,
                    onLongPressSpeedChange = handleLongPressSpeedChange,
                    playbackStats = state::stats,
                    audioTracks = state.audioTracks,
                    selectedAudioTrackId = state.selectedAudioTrackId,
                    onSelectAudioTrack = state::selectAudioTrack,
                    subtitleTracks = state.subtitleTracks,
                    selectedSubtitleTrackId = state.selectedSubtitleTrackId,
                    onSelectSubtitleTrack = state::selectSubtitleTrack,
                    brightness = brightness,
                    volume = mediaVolume,
                    snackbarHost = { PikoSnackbarHost(snackbarHostState, busyMessage = playerBusyMessage) },
                    fileActions = playerFileActions,
                    rotationDegrees = state.rotationDegrees.takeIf { state.supportsRotation },
                    onRotationChange = handleRotationChange,
                    onPickLocalSubtitle = pickLocalSubtitle.takeIf { state.canAddSubtitle },
                    onPickDriveSubtitle = pickDriveSubtitle.takeIf { state.canAddSubtitle },
                    onSwitchToListen = {
                        if (isFullscreen) exitFullscreen()
                        listenMode = true
                    },
                    subtitleOnlineUi = PlayerSubtitleOnlineUi(
                        subtitleDelayMillis = state.subtitleDelayMillis,
                        onSubtitleDelayChange = if (state.supportsSubtitleDelay) state::setSubtitleDelay else null,
                        videoGcid = state.currentGcid,
                        onMountOnlineSubtitle = mountOnlineSubtitle.takeIf { state.canAddSubtitle && app.services.onlineSubtitles != null },
                        subtitleStyle = subtitleStyle,
                        supportsVideoSubtitleStyle = backend.supportsSubtitleStyle,
                        onSubtitleStylePreview = handleSubtitleStylePreview,
                        onSubtitleStyleChange = handleSubtitleStyleChange,
                    ),
                    // AI 翻译字幕：要番号（译文名）与翻译配置都齐了才给入口
                    aiSubtitleUi = PlayerAiAndTranslateUi(
                        originalSubtitleHints = state.originalSubtitleHints,
                        aiSubtitleState = aiSubtitleState,
                        onToggleAiSubtitles = state::setAiSubtitlesEnabled,
                        onSelectAiSubtitleLanguage = state::selectAiSubtitleLanguage,
                        onToggleAiSubtitleOnDemand = state::setAiSubtitleOnDemand,
                        onPausePlayback = state::pause,
                        onResumePlayback = state::play,
                        subtitleTranslateCode = currentWorkCode
                            .takeIf { services.translation != null && state.canAddSubtitle },
                        onTranslatedSubtitle = { fileId, name -> state.addDriveSubtitle(fileId, name) },
                        // 「音轨与字幕」里的网盘字幕行带删除：先卸轨道再删文件，见 state.deleteDriveSubtitle
                        driveSubtitleFiles = state.driveSubtitleFiles,
                        onDeleteDriveSubtitle = state::deleteDriveSubtitle,
                    ),
                    // 关键帧标记：左侧悬浮按钮，长按打点。截图在后台抓，抓不到只记时间点
                    keyframeUi = PlayerKeyframeUi(
                        keyframeMediaKey = keyframeMediaKey,
                        keyframeMarks = keyframeMarks,
                        keyframeImageRevision = keyframeImageRevision,
                        onAddKeyframe = keyframeMediaKey?.let { mediaKey ->
                            {
                                scope.launch {
                                    val position = state.positionMillis
                                    val mark = services.keyframeMarks.add(mediaKey, position)
                                    if (mark == null) {
                                        snackbarHostState.showSnackbar(
                                            tr(
                                                "标记已达 100 个，先删掉几个",
                                                "100 marks reached, delete some first",
                                                "マークが 100 個に達しました。先に削除してください",
                                                "마크가 100개에 도달했습니다. 먼저 삭제하세요",
                                                "標記已達 100 個，先刪掉幾個",
                                            ),
                                            withDismissAction = true,
                                        )
                                    } else {
                                        if (!mark.hasImage) {
                                            val captured = keyframeImageStore.capture(mediaKey, mark.id, position)
                                            if (captured != null) {
                                                services.keyframeMarks.setHasImage(mediaKey, mark.id, true)
                                            }
                                        }
                                        val label = formatDurationMillis(mark.positionMillis, padHours = true)
                                        snackbarHostState.showSnackbar(
                                            tr("已标记 $label", "Marked $label", "$label をマークしました", "$label 마크됨", "已標記 $label"),
                                            withDismissAction = true,
                                        )
                                    }
                                }
                            }
                        },
                        onRemoveKeyframe = keyframeMediaKey?.let { mediaKey ->
                            { markId ->
                                scope.launch {
                                    services.keyframeMarks.remove(mediaKey, markId)
                                    keyframeImageStore.delete(mediaKey, markId)
                                }
                            }
                        },
                        // 旧标记的缩略图丢了（卸载重装、旧版本没传图）：点它跳过去，先问云端要图；
                        // 只有云端清单确认没有这张图、且画面确实已出帧时才重截，黑屏/未加载不保存
                        onRestoreImage = keyframeMediaKey?.let { mediaKey ->
                            { mark ->
                                scope.launch {
                                    state.seekTo(mark.positionMillis)
                                    // 一边等画面到位，一边问云端有没有这张图：有就补下来，别重截
                                    val cloudImage = async {
                                        withTimeoutOrNull(CLOUD_IMAGE_CHECK_TIMEOUT_MILLIS) {
                                            services.keyframeMarks.fetchImageFromCloud(mediaKey, mark.id)
                                        } ?: CloudImageFetchResult.FAILED
                                    }
                                    val cloud = cloudImage.await()
                                    if (cloud != CloudImageFetchResult.ABSENT) return@launch
                                    // 等云端结果的几秒里画面可能已播走，回到标记点再等画面就绪
                                    if (abs(state.positionMillis - mark.positionMillis) > 2_000L) {
                                        state.seekTo(mark.positionMillis)
                                    }
                                    if (!awaitKeyframeFrameReady(state, mark.positionMillis)) return@launch
                                    if (captureKeyframeWithRetry(keyframeImageStore, mediaKey, mark)) {
                                        services.keyframeMarks.notifyImageRestored(mediaKey, mark.id)
                                    }
                                }
                            }
                        },
                    ),
                    calibrationUi = PlayerCalibrationUi(
                        calibrationSession = state.calibrationSession,
                        saveActionKind = state.activeSubtitleSaveActionKind,
                        isSavingSubtitle = state.isSavingSubtitleToDrive,
                        onSaveOrExportSubtitle = calibrationHost::triggerSaveOrExport,
                        onResetCalibration = state::resetSubtitleCalibration,
                        calibrationCues = state.calibrationCues,
                        isLoadingCalibrationCues = state.isLoadingCalibrationCues,
                        availableReferenceSubtitles = state.availableReferenceSubtitles,
                        subToSubState = state.subToSubAlignmentState,
                        vadAlignmentState = state.vadAlignmentState,
                        onLoadCalibrationCues = state::loadCalibrationCues,
                        onAlignSubtitleToCue = state::alignSubtitleToCue,
                        onAddSubtitleCalibrationAnchor = { state.addSubtitleCalibrationAnchor() },
                        onRemoveSubtitleCalibrationAnchor = state::removeSubtitleCalibrationAnchor,
                        onApplySubtitleRatePreset = state::applySubtitleRatePreset,
                        onRunSubToSubAlignment = state::alignSubtitleWithReference,
                        onRunVadAlignment = state::alignSubtitleWithVad,
                        onCancelVadAlignment = state::cancelVadSubtitleAlignment,
                        onApplyAlignmentCandidate = state::applySubtitleAlignmentCandidate,
                    ),
                )
            }
            SubtitleCalibrationDialogsHost(controller = calibrationHost, state = state)
        }
    }
}

private fun openAndroidLocalRandomAccess(
    context: Context,
    path: String,
): dev.piko.shared.media.RandomAccessMediaSource? = runCatching {
    if (!path.startsWith("content:")) {
        return@runCatching dev.piko.shared.media.LocalFileRandomAccessSource(path)
    }
    val pfd = context.contentResolver.openFileDescriptor(Uri.parse(path), "r") ?: return@runCatching null
    val channel = java.io.FileInputStream(pfd.fileDescriptor).channel
    val totalSize = pfd.statSize.takeIf { it > 0L } ?: runCatching { channel.size() }.getOrDefault(0L)
    object : dev.piko.shared.media.RandomAccessMediaSource {
        override val size: Long = totalSize
        override suspend fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int =
            withContext(Dispatchers.IO) {
                if (position >= size) return@withContext -1
                val bb = java.nio.ByteBuffer.wrap(buffer, offset, length)
                channel.read(bb, position)
            }

        override fun close() {
            runCatching { channel.close() }
            runCatching { pfd.close() }
        }
    }
}.getOrNull()

private sealed interface LocalSubtitle {
    class Copied(val file: File) : LocalSubtitle
    data object Unsupported : LocalSubtitle
    data object Unreadable : LocalSubtitle
}

/**
 * 把选中的字幕复制进缓存目录，交给 mpv 的是普通路径。
 *
 * 不交 content: URI：mpv 读不了。也不像本地视频那样交 fdclose:// 描述符：描述符由 mpv 读完即关，
 * 而换清晰度、断线重连都要重开文件、再挂一遍这条字幕，那时描述符早已关掉。字幕只有几十到几百 KB，复制一份最省事。
 * 保留原文件名：mpv 按扩展名认格式，列表里也显示它。
 */
private fun copySubtitleToCache(context: Context, uri: Uri): LocalSubtitle {
    val resolver = context.contentResolver
    val name = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: return LocalSubtitle.Unreadable
    if (!isPlayerSubtitleName(name)) return LocalSubtitle.Unsupported
    val target = File(File(context.cacheDir, "subtitles").apply { mkdirs() }, name.replace('/', '_'))
    return runCatching {
        resolver.openInputStream(uri)?.use { input ->
            if (!dev.piko.shared.media.player.isTextSubtitleName(name)) {
                // 二进制字幕（如 .sup PGS，通常 30–120 MB）严禁整包读入内存，直接流式拷贝
                target.outputStream().use { output -> input.copyTo(output) }
            } else {
                val maxTextBytes = 8 * 1024 * 1024
                val buffer = java.io.ByteArrayOutputStream(minOf(64 * 1024, maxTextBytes))
                val chunk = ByteArray(16 * 1024)
                var exceeded = false
                while (true) {
                    val remaining = (maxTextBytes + 1) - buffer.size()
                    if (remaining <= 0) {
                        exceeded = true
                        break
                    }
                    val n = input.read(chunk, 0, minOf(chunk.size, remaining))
                    if (n <= 0) break
                    buffer.write(chunk, 0, n)
                    if (buffer.size() > maxTextBytes) {
                        exceeded = true
                        break
                    }
                }
                if (exceeded) {
                    target.outputStream().use { output ->
                        buffer.writeTo(output)
                        input.copyTo(output)
                    }
                } else {
                    val normalized = dev.piko.shared.media.player.JvmSubtitleTextTranscoder.normalizeToUtf8(buffer.toByteArray())
                    target.writeBytes(normalized)
                }
            }
        } ?: error(tr("无法打开文件", "Unable to open file", "ファイルを開けません", "파일을 열 수 없습니다", "無法開啟檔案"))
        LocalSubtitle.Copied(target)
    }.getOrElse { LocalSubtitle.Unreadable }
}

private const val MEDIA_CHANNEL_ID = "piko_media_playback"
private const val MEDIA_NOTIFICATION_ID = 9528

/** 「随机关键帧」连播：库里再没有别的标记可换了。 */
private fun noMoreKeyframesHint(): String = tr(
    "没有别的关键帧了，这一段播完就停",
    "No other keyframes left; this segment is the last one",
    "他のキーフレームはありません。この区間で最後です",
    "다른 키프레임이 없습니다. 이 구간이 마지막입니다",
    "沒有其他關鍵影格了，這一段播完就停",
)

/**
 * 这个文件已下载到本地的完整副本，没有则为 null。
 *
 * 分段下载的片段不算，路径对应的文件也要还在。
 */
private fun completedDownloadPath(context: Context, fileId: String): String? =
    PikoApplication.instance.downloadManager.tasks.value.values
        .find { it.fileId == fileId && it.status == DownloadStatus.COMPLETED && !it.isSegment }
        ?.destinationPath
        ?.takeIf { isAndroidLocalPathPresent(context, it) }

package dev.piko.ui

import dev.piko.shared.sync.ArchivePasswordSync
import dev.piko.shared.sync.DriveSettingsStore
import dev.piko.shared.sync.EncryptedSyncApplyOutcome
import dev.piko.shared.sync.EncryptedSyncStatus
import dev.piko.shared.sync.LibrarySync
import dev.piko.shared.sync.MetadataBackupSync
import dev.piko.shared.sync.PikoSettingsSync
import dev.piko.shared.sync.PinnedTabSync
import dev.piko.shared.sync.SyncCipher
import dev.piko.shared.sync.SourceLedgerSync
import dev.piko.shared.sync.VaultTreeSync
import dev.piko.shared.download.DriveDownloadFolderSource
import dev.piko.ui.components.SegmentSession
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import dev.piko.data.auth.PikoUserPreferences
import dev.piko.data.auth.VaultSizeFilter
import dev.piko.data.auth.VaultSizeLimit
import dev.piko.data.repository.DriveRepository
import dev.piko.shared.data.VaultStore
import dev.piko.shared.data.AccountScopedPreferences
import dev.piko.shared.data.ArchivePasswordVault
import dev.piko.shared.data.InstantMagnetRepository
import dev.piko.shared.data.keyframeBackupIo
import dev.piko.shared.data.MoveHistory
import dev.piko.shared.data.OfflinePackTracker
import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.data.PikoTreeDatabaseFactory
import dev.piko.shared.data.PikoAccountRepository
import dev.piko.shared.data.PikoClientManager
import dev.piko.shared.data.PreviewTempFolder
import dev.piko.shared.data.TaskRepository
import dev.piko.shared.download.DownloadService
import dev.piko.shared.download.PikoDownloadCoordinator
import dev.piko.shared.library.LibraryDriverFactory
import dev.piko.shared.library.LibraryScraper
import dev.piko.shared.library.LibraryStore
import dev.piko.shared.library.MetadataBackup
import dev.piko.shared.translate.TranslationGateway
import dev.piko.shared.library.MetaTubeScraper
import dev.piko.shared.library.SubtitleFileSaver
import dev.piko.shared.media.MediaService
import dev.piko.shared.media.PikoMediaRepository
import dev.piko.shared.state.ArchiveBrowser
import dev.piko.shared.state.ArchiveExtractSession
import dev.piko.shared.state.FolderVaultSession
import dev.piko.shared.state.ClipFeedSession
import dev.piko.shared.state.DuplicateFinderState
import dev.piko.shared.state.DuplicateSession
import dev.piko.shared.state.InstantSaveRecords
import dev.piko.shared.state.InstantSession
import dev.piko.shared.state.InstantSheetState
import dev.piko.shared.state.PosterWallState
import dev.piko.shared.state.launchOnAccountLeave
import dev.piko.shared.upload.PikoUploadCoordinator
import dev.piko.shared.upload.PikoUploadSources
import dev.piko.shared.net.PikPakDomainSelector
import dev.piko.shared.log.PikoLog
import dev.piko.shared.log.logFailure
import dev.piko.shared.media.subtitle.OnlineSubtitleService
import dev.piko.shared.scrape.MetaTubeService
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.time.Clock

/**
 * 界面用到的进程级对象。各端在入口按自己的偏好、会话存储与下载实现拼好一份，
 * 经 [LocalPikoServices] 交给界面。这些对象的生命周期是进程，不是某个屏幕。
 */
@Stable
class PikoServices(
    platformPreferences: PikoUserPreferences,
    val clientManager: PikoClientManager,
    val downloadManager: DownloadService,
    val mediaRepository: MediaService,
    uploadSources: PikoUploadSources,
    /** 记下的文件夹内容跨进程保留在这里，见 FolderContentMemory。 */
    val cacheStore: PikoCacheStore? = null,
    /** 压缩包密码同步进网盘前的加密，两端都传 JvmSyncCipher；为 null 时不同步它们（截图环境）。 */
    syncCipher: SyncCipher? = null,
    /** 用户自己部署的 MetaTube，两端传入；为 null 时设置里没有刮削一组（截图环境）。 */
    val metaTube: MetaTubeService? = null,
    /**
     * 海报墙索引库的驱动工厂：每个账号一个 SQLite 文件，Android 与桌面在各自入口实现
     * （见 [LibraryDriverFactory]）。为 null 时整个海报墙不可用（截图环境）。
     */
    libraryDriverFactory: LibraryDriverFactory? = null,
    /**
     * 海报墙刮削源共用的 HTTP 客户端工厂（引擎在各端入口建，原因同 MetaTube）。
     * 为 null 时海报墙只有扫描与列表，不能刮元数据。
     */
    scrapeHttpClientFactory: (() -> HttpClient)? = null,
    /** 播放器在线字幕检索服务（迅雷 / SubtitleCat），两端传入；为 null 时隐藏在线字幕入口（iOS / 截图环境）。 */
    val onlineSubtitles: OnlineSubtitleService? = null,
    /**
     * 翻译用的 HTTP 客户端。单独一个是因为刮削客户端压了 30 秒超时，
     * 而一次翻 550 字可能要几十秒，用同一个会被自己的超时切断。
     */
    translationHttpClientFactory: (() -> HttpClient)? = null,
    /** 抓到的字幕写本机、交出上传 uri 的实现（Android 走 FileProvider，桌面写文件）。 */
    subtitleSaver: SubtitleFileSaver? = null,
    localFileAccess: (((String) -> Unit) -> dev.piko.shared.data.LocalFileAccess)? = null,
    treeDatabaseFactory: PikoTreeDatabaseFactory? = null,
    durableDatabaseFactory: PikoTreeDatabaseFactory? = null,
    val storyboardCache: dev.piko.shared.media.storyboard.StoryboardCache = dev.piko.shared.media.storyboard.InMemoryStoryboardCache(),
    cacheManager: dev.piko.shared.media.cache.PikoCacheManager? = null,
    /**
     * 关键帧缩略图的本机文件读写（备份上传、换机下载都走它）。
     * 为 null 时只备份时间点，图仍留在各自设备上。
     */
    keyframeImageFiles: (() -> dev.piko.shared.media.player.KeyframeImageFiles?)? = null,
) {
    val memoryGovernor = dev.piko.shared.memory.PikoMemoryGovernor.Shared
    val workloadGovernor = dev.piko.shared.runtime.PikoWorkloadGovernor.Shared
    val appPresence = dev.piko.shared.runtime.AppPresence()

    private val appNoticesChannel = Channel<String>(Channel.BUFFERED)
    val appNotices: Flow<String> = appNoticesChannel.receiveAsFlow()
    fun postAppNotice(message: String) {
        appNoticesChannel.trySend(message)
    }

    // 不随任何界面结束的后台工作：离线任务的跟踪与 Piko-Temp 的清理
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 统一缓存管理引擎（图片、播放分块、雪碧图、信息流、目录树统计与 LRU+TTL 自动清理）。 */
    val cacheManager: dev.piko.shared.media.cache.PikoCacheManager = cacheManager
        ?: dev.piko.shared.media.cache.PikoCacheManager(
            backends = mapOf(
                dev.piko.shared.media.cache.CacheCategory.PLAYBACK to downloadManager.fileCachePool.asCacheBackend(),
                dev.piko.shared.media.cache.CacheCategory.STORYBOARD to storyboardCache.asCacheBackend(),
            ),
            scope = backgroundScope,
        )

    /** 平台偏好，其中记着文件夹 ID 的几项换成按账号存的，见 AccountScopedPreferences。 */
    val preferences: PikoUserPreferences =
        cacheStore?.let { AccountScopedPreferences(platformPreferences, clientManager, it) } ?: platformPreferences

    /**
     * 播放器关键帧标记：按 fileId 存时间点，图片由各端自己落文件。
     *
     * 打点后自动往网盘 `.piko-marks/` 传一份，读的时候拉回来合并，换机、多设备都能接上。
     * 备份入口用 lambda 延后取 [driveRepository]（它在本属性之后才初始化）。
     */
    val keyframeMarks: dev.piko.shared.media.player.KeyframeMarkStore =
        dev.piko.shared.media.player.KeyframeMarkStore(
            preferences,
            backupIo = { driveRepository.keyframeBackupIo() },
            imageFiles = keyframeImageFiles,
        )

    val driveRepository: DriveRepository = DriveRepository(
        clientManager,
        preferences,
        cacheStore,
        treeDatabaseFactory = treeDatabaseFactory,
        durableDatabaseFactory = durableDatabaseFactory,
    ).also {
        val repository = it
        it.localMounts.access = localFileAccess?.invoke { folder ->
            repository.applyChange(dev.piko.shared.data.DriveChange.ContentsChanged(setOf(folder)))
        }
        (mediaRepository as? PikoMediaRepository)?.let { repo ->
            repo.localMounts = it.localMounts
            repo.metadataSink = it.metadataSink
            // 播放器删字幕、详情页删原文件都从这里下去：带上索引更新，
            // 否则本地目录缓存会把删掉的文件继续列出来
            repo.cloudFileDeleter = { ids -> repository.delete(ids) }
            repo.cloudFileTrasher = { ids -> repository.trash(ids) }
        }
    }
    val presentationStores = dev.piko.ui.workbench.AccountPresentationStores()
    val fileExecutionScopes = dev.piko.shared.state.AccountExecutionScopes(
        driveRepository, CoroutineScope(backgroundScope.coroutineContext + Dispatchers.Main.immediate),
    )
    val fileWrites = dev.piko.shared.state.FileWriteSession(
        driveRepository, CoroutineScope(backgroundScope.coroutineContext + Dispatchers.Main.immediate),
    )
    val historyEdits = dev.piko.shared.state.HistoryMutations(
        driveRepository, CoroutineScope(backgroundScope.coroutineContext + Dispatchers.Main.immediate),
    )
    val vaultEntryEdits = dev.piko.shared.state.VaultEntryMutations(
        driveRepository, CoroutineScope(backgroundScope.coroutineContext + Dispatchers.Main.immediate),
    )
    val driveWorkspace by lazy { dev.piko.shared.presentation.DriveWorkspace(driveRepository, cacheStore, backgroundScope) }
    val saveTargets = dev.piko.shared.state.SaveTargetBinding({ driveRepository.currentAccount }, driveRepository.accountChanges)
    private val _openDriveRequested = MutableStateFlow(false)
    val openDriveRequested: StateFlow<Boolean> = _openDriveRequested.asStateFlow()
    fun requestOpenDrive() {
        _openDriveRequested.value = true
        driveRepository.refreshActiveListings()
        onAppForegrounded()
    }
    fun consumeOpenDriveRequest() { _openDriveRequested.value = false }
    @Immutable
    class FileHighlightRequest internal constructor(val account: String, val ids: Set<String>)
    private val _fileHighlightRequested = MutableStateFlow<FileHighlightRequest?>(null)
    val fileHighlightRequested: StateFlow<FileHighlightRequest?> = _fileHighlightRequested.asStateFlow()
    fun requestFileHighlight(ids: Set<String>) {
        val account = driveRepository.currentAccount ?: return
        _fileHighlightRequested.value = FileHighlightRequest(account, ids.toSet())
    }
    fun consumeFileHighlight(request: FileHighlightRequest) { _fileHighlightRequested.compareAndSet(request, null) }
    val accountRepository: PikoAccountRepository = PikoAccountRepository(clientManager, driveRepository, backgroundScope)
    val instantMagnetRepository: InstantMagnetRepository = InstantMagnetRepository(clientManager)
    val taskRepository: TaskRepository = TaskRepository(clientManager, driveRepository, instantMagnetRepository)

    val previewTempFolder = PreviewTempFolder(clientManager, driveRepository, instantMagnetRepository, backgroundScope)

    init {
        // 打开归档条目时借的对象放进 Piko-Temp：取到直链就删，偶有删不掉的也随 Piko-Temp 一起清走
        (mediaRepository as? PikoMediaRepository)?.leaseFolder = { owner -> previewTempFolder.folderId(owner).getOrThrow() }
        // 绑定默认文件夹下载源，使在递归列目录（Listing）阶段退出的文件夹下载可在下次冷启动后自动接续展开
        downloadManager.bindDefaultFolderSource(DriveDownloadFolderSource(driveRepository))
        this.cacheManager.startPeriodicMaintenance()
    }

    val vaultStore: VaultStore get() = driveRepository.vault

    val offlinePacks = OfflinePackTracker(instantMagnetRepository, driveRepository, preferences)

    private var taskCenterAccount: String? = null
    private var taskCenterState: dev.piko.shared.state.TransfersState? = null
    internal fun taskCenterFor(account: String): dev.piko.shared.state.TransfersState {
        if (taskCenterAccount != account || taskCenterState == null) {
            taskCenterAccount = account
            taskCenterState = dev.piko.shared.state.TransfersState(
                downloadManager, taskRepository, offlinePacks, fileExecutionScopes.forAccount(account),
                driveRepository, uploadManager, instantSaveRecords, account, archiveExtractSession,
                folderVaultSession, listsServerWork = true, fileWrites = fileWrites,
                receiving = receivingActivity,
            )
        }
        return requireNotNull(taskCenterState)
    }

    val taskCenter: dev.piko.shared.state.TransfersState
        get() = taskCenterFor(requireNotNull(driveRepository.currentAccount))

    val moveHistory = MoveHistory(preferences, driveRepository, backgroundScope)

    /** 部分设置同步到网盘的 .piko 文件夹，登录后自己开始，见 PikoSettingsSync。 */
    val settingsSync = PikoSettingsSync(
        clientManager,
        driveRepository,
        preferences,
        cacheStore,
        backgroundScope,
        preferences.settingsSyncFlow,
        // 翻译 Key 等机密项跟着设置走，但要加密：密钥由账号密码派生
        cipher = syncCipher,
        passwordOf = clientManager::savedPassword,
    )
        .also { it.start() }
    private val vaultTreeSync = VaultTreeSync(clientManager, driveRepository, backgroundScope, preferences.settingsSyncFlow)
        .also { it.start() }
    private val vaultStarSync = dev.piko.shared.sync.VaultStarSync(clientManager, driveRepository, backgroundScope, preferences.settingsSyncFlow)
        .also { it.start() }
    private val sourceLedgerSync = SourceLedgerSync(clientManager, driveRepository, backgroundScope, preferences.settingsSyncFlow)
        .also { it.start() }
    val vaultOpsSync = dev.piko.shared.sync.VaultOpsSync(clientManager, driveRepository, backgroundScope, preferences.settingsSyncFlow)
        .also { it.start() }
    val pinnedTabSync = PinnedTabSync(clientManager, driveRepository, driveWorkspace.pinnedTabs, backgroundScope, preferences.settingsSyncFlow)
        .also { it.start() }
    val subtitleCalibrations = dev.piko.shared.data.SubtitleCalibrationProfileStore(cacheStore, backgroundScope)
        .also { it.switchAccount(clientManager.currentClient.value?.account) }
    val subtitleCalibrationSync = dev.piko.shared.sync.SubtitleCalibrationSync(
        clientManager,
        driveRepository,
        subtitleCalibrations,
        backgroundScope,
        preferences.settingsSyncFlow,
    ).also { it.start() }
    val driveSubtitleSaver = dev.piko.shared.media.subtitle.DriveSubtitleSaver(driveRepository)

    // 进程刚启动时各 Sync.start() 已经发起了首轮同步，初始化为当前时刻可避免开屏窗口首次获得焦点时立刻重复跑第二轮同步
    @Volatile
    private var lastForegroundSyncMs = Clock.System.now().toEpochMilliseconds()

    /** 设置页「立即同步」：一并拉取与推送偏好设置、固定标签、归档树、归档星标、引用账本与来源账本。 */
    suspend fun syncAllNow() {
        kotlinx.coroutines.coroutineScope {
            launch { settingsSync.syncNow() }
            launch { pinnedTabSync.syncNow() }
            launch { subtitleCalibrationSync.syncNow() }
            launch { vaultTreeSync.syncNow() }
            launch { vaultStarSync.syncNow() }
            launch { vaultOpsSync.syncNow() }
            launch { sourceLedgerSync.syncNow() }
            launch { archivePasswordSync?.syncNow() }
            launch { metaTubeSync?.syncNow() }
        }
    }

    fun onWindowFocusChanged(windowId: String, focused: Boolean) {
        if (appPresence.onWindowFocusChanged(windowId, focused)) {
            onAppForegrounded()
        }
    }

    fun onWindowClosed(windowId: String) {
        appPresence.onWindowClosed(windowId)
    }

    /** 窗口重新获得焦点或应用回到前台时轻量增量拉取固定标签与设置（60 秒冷却防抖），无需重启应用即可跨端实时同步。 */
    fun onAppForegrounded() {
        val now = Clock.System.now().toEpochMilliseconds()
        if (now - lastForegroundSyncMs < FOREGROUND_SYNC_COOLDOWN_MS) return
        lastForegroundSyncMs = now
        backgroundScope.launch {
            workloadGovernor.awaitBackgroundSyncAllowed()
            workloadGovernor.awaitNoUrgentPlayback()
            if (clientManager.currentClient.value != null) {
                // 回到前台顺手看一下其它设备有没有新打的关键帧（只列一次目录，没变就不读文件）
                launch {
                    runCatching {
                        io.github.nihildigit.pikpak.withApiPriority(io.github.nihildigit.pikpak.ApiRequestPriority.BACKGROUND) {
                            keyframeMarks.syncAllMarksFromCloud()
                        }
                    }.logFailure(TAG, "Failed to sync keyframe marks on foreground")
                }
            }
            if (clientManager.currentClient.value != null && preferences.settingsSyncFlow.first()) {
                io.github.nihildigit.pikpak.withApiPriority(io.github.nihildigit.pikpak.ApiRequestPriority.BACKGROUND) {
                    pinnedTabSync.syncNow()
                    subtitleCalibrationSync.syncNow()
                    vaultOpsSync.syncIfEnabled()
                    settingsSync.syncNow()
                    metaTubeSync?.syncNow()
                }
            }
        }
    }
    /** 当前账号存过的压缩包密码，解压、浏览压缩包与设置页共用这一个，见 ArchivePasswordVault。 */
    val archivePasswords = ArchivePasswordVault(clientManager, clientManager.archivePasswordStore, preferences)
        .also { it.start(backgroundScope) }

    private val archivePasswordSync = syncCipher?.let {
        ArchivePasswordSync(clientManager, driveRepository, archivePasswords, it, backgroundScope, preferences.settingsSyncFlow).also { sync -> sync.start() }
    }

    private val metaTubeSync = syncCipher?.let {
        dev.piko.shared.sync.MetaTubeSync(clientManager, driveRepository, preferences, cacheStore, it, backgroundScope, preferences.settingsSyncFlow)
            .also { sync -> sync.start() }
    }

    /** 解压密码与 MetaTube 加密同步的综合状态（供设置页提示配置口令或处理密钥不匹配）。 */
    val encryptedSyncStatus: StateFlow<EncryptedSyncStatus> =
        if (archivePasswordSync != null && metaTubeSync != null) {
            kotlinx.coroutines.flow.combine(archivePasswordSync.status, metaTubeSync.status) { a, b ->
                when {
                    a == EncryptedSyncStatus.LockedKeyMismatch || b == EncryptedSyncStatus.LockedKeyMismatch ->
                        EncryptedSyncStatus.LockedKeyMismatch
                    a == EncryptedSyncStatus.CorruptOrUnsupported || b == EncryptedSyncStatus.CorruptOrUnsupported ->
                        EncryptedSyncStatus.CorruptOrUnsupported
                    a == EncryptedSyncStatus.LockedNoKey || b == EncryptedSyncStatus.LockedNoKey ->
                        EncryptedSyncStatus.LockedNoKey
                    a == EncryptedSyncStatus.Unlocked || b == EncryptedSyncStatus.Unlocked ->
                        EncryptedSyncStatus.Unlocked
                    else -> EncryptedSyncStatus.Idle
                }
            }.let { combined ->
                kotlinx.coroutines.flow.MutableStateFlow(EncryptedSyncStatus.Idle).also { out ->
                    backgroundScope.launch { combined.collect { out.value = it } }
                }
            }
        } else {
            MutableStateFlow(EncryptedSyncStatus.Idle)
        }

    val supportsEncryptedSync: Boolean get() = archivePasswordSync != null

    suspend fun hasSyncPassphraseForCurrentAccount(): Boolean {
        val account = clientManager.currentClient.value?.account ?: return false
        return clientManager.hasSyncPassphrase(account)
    }

    suspend fun updateSyncPassphrase(passphrase: String): PassphraseUpdateResult {
        val account = clientManager.currentClient.value?.account ?: return PassphraseUpdateResult.Failed
        return try {
            if (passphrase.isEmpty()) {
                clientManager.setSyncPassphrase(account, "")
                val (archiveOut, metaTubeOut) = coroutineScope {
                    val a = async { archivePasswordSync?.applyPassphrase(account, "", null) ?: EncryptedSyncApplyOutcome.UNLOCKED }
                    val m = async { metaTubeSync?.applyPassphrase(account, "", null) ?: EncryptedSyncApplyOutcome.UNLOCKED }
                    a.await() to m.await()
                }
                return if (archiveOut == EncryptedSyncApplyOutcome.UNLOCKED && metaTubeOut == EncryptedSyncApplyOutcome.UNLOCKED) {
                    PassphraseUpdateResult.SavedAndSynced
                } else {
                    PassphraseUpdateResult.SavedOffline
                }
            }

            val previousPassphrase = clientManager.rawSyncPassphrase(account)
            val previousKey = clientManager.syncKeyFor(account)
            val isKeyRotation = previousKey != null && previousKey.secret != passphrase
            val (archiveCheck, metaTubeCheck) = coroutineScope {
                val a = async { archivePasswordSync?.checkPassphrase(account, passphrase, previousKey) ?: EncryptedSyncApplyOutcome.UNLOCKED }
                val m = async { metaTubeSync?.checkPassphrase(account, passphrase, previousKey) ?: EncryptedSyncApplyOutcome.UNLOCKED }
                a.await() to m.await()
            }
            if (archiveCheck == EncryptedSyncApplyOutcome.KEY_MISMATCH || metaTubeCheck == EncryptedSyncApplyOutcome.KEY_MISMATCH) {
                return PassphraseUpdateResult.KeyMismatch
            }
            // 从已有密钥轮换到新口令时，若离线或远端不可达（DEFERRED），不得覆盖本机旧密钥，否则重启后将丢失自动迁移能力
            if (isKeyRotation && (archiveCheck != EncryptedSyncApplyOutcome.UNLOCKED || metaTubeCheck != EncryptedSyncApplyOutcome.UNLOCKED)) {
                return PassphraseUpdateResult.Failed
            }

            clientManager.setSyncPassphrase(account, passphrase)
            val archiveOut = archivePasswordSync?.applyPassphrase(account, passphrase, previousKey) ?: EncryptedSyncApplyOutcome.UNLOCKED
            if (isKeyRotation && archiveOut != EncryptedSyncApplyOutcome.UNLOCKED) {
                clientManager.setSyncPassphrase(account, previousPassphrase.orEmpty())
                return if (archiveOut == EncryptedSyncApplyOutcome.KEY_MISMATCH) {
                    PassphraseUpdateResult.KeyMismatch
                } else {
                    PassphraseUpdateResult.Failed
                }
            }
            val metaTubeOut = metaTubeSync?.applyPassphrase(account, passphrase, previousKey) ?: EncryptedSyncApplyOutcome.UNLOCKED
            when {
                archiveOut == EncryptedSyncApplyOutcome.KEY_MISMATCH || metaTubeOut == EncryptedSyncApplyOutcome.KEY_MISMATCH -> {
                    if (archiveOut != EncryptedSyncApplyOutcome.UNLOCKED && metaTubeOut != EncryptedSyncApplyOutcome.UNLOCKED) {
                        clientManager.setSyncPassphrase(account, previousPassphrase.orEmpty())
                    }
                    PassphraseUpdateResult.KeyMismatch
                }
                archiveOut == EncryptedSyncApplyOutcome.DEFERRED || metaTubeOut == EncryptedSyncApplyOutcome.DEFERRED ->
                    PassphraseUpdateResult.SavedOffline
                else -> PassphraseUpdateResult.SavedAndSynced
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            PikoLog.w(TAG, "Failed to update sync passphrase: ${e::class.simpleName}")
            PassphraseUpdateResult.Failed
        }
    }

    suspend fun resetEncryptedSyncRemote(): Boolean {
        val account = clientManager.currentClient.value?.account ?: return false
        return coroutineScope {
            val archiveOk = async { archivePasswordSync?.resetRemoteWithCurrentKey(account) ?: true }
            val metaTubeOk = async { metaTubeSync?.resetRemoteWithCurrentKey(account) ?: true }
            archiveOk.await() && metaTubeOk.await()
        }
    }

    /** API 走哪个根域名：用户固定的，或登录后测速自动挑的（冷启动先沿用上次测通的域名），见 PikPakDomainSelector。 */
    val domainSelector = PikPakDomainSelector(clientManager, preferences, backgroundScope, cacheStore).also { it.start() }

    val uploadManager = PikoUploadCoordinator(clientManager, preferences, uploadSources, driveRepository, backgroundScope)

    // 海报墙：索引库（按账号一个 SQLite 文件）+ 刮削源（MetaTube）+ 字幕源。
    // 刮削源的地址与令牌复用设置里的 MetaTube 配置，用户只配一次。
    val libraryStore: LibraryStore? = libraryDriverFactory?.let { factory ->
        // 每次现取当前账号：换号后读写的是新账号的库，provider 在每回操作时被调用
        LibraryStore(factory) { clientManager.currentClient.value?.account }
    }
    /**
     * 刮削走 MetaTube：图片与元数据都经服务端代理，客户端不直连源站
     * （JavBus 直抓那条路已删除——反爬与图片防盗链都绕不过去）。
     */
    val libraryScraper: LibraryScraper? = libraryStore?.let {
        // 必须用带账号作用域的 preferences：MetaTube 地址与令牌按账号存，
        // 平台偏好里的全局旧槽位在新装设备上是空的
        scrapeHttpClientFactory?.let { http -> MetaTubeScraper(preferences, http) }
    }
    val subtitleSaver: SubtitleFileSaver? = subtitleSaver

    /**
     * AI 翻译：片名与字幕共用一套配置（地址 / Key / 模型），每次调用现读偏好，
     * 用户改完设置立即生效。没配齐时 [TranslationGateway.isConfigured] 为 false。
     */
    /** 翻译用的 HTTP 客户端；字幕翻译面板读本机代理流也用它。 */
    val translationHttp: HttpClient? = translationHttpClientFactory?.invoke()

    val translation: TranslationGateway? = translationHttp?.let { http ->
        TranslationGateway(platformPreferences) { http }
    }

    /**
     * 当前生效的引用条目体积上限，null 表示不过滤。
     *
     * 自动模式按账号剩余空间的九成算（与 SDK 借出对象时的预算同一口径），所以开了会员、清了回收站，
     * 额度一变大，藏起来的条目下一轮查询就自己回来，不需要手动改设置。
     * 配额取不到时不过滤：宁可多显示，也不要让人以为片子丢了。
     */
    private suspend fun vaultSizeLimitBytes(): Long? {
        val filter = VaultSizeFilter.fromStorage(preferences.vaultSizeFilterFlow.first())
        if (filter == VaultSizeFilter.OFF) return null
        val manual = preferences.vaultSizeLimitGbFlow.first()
        val remaining = driveRepository.quotaFlow.value?.quota?.remainingBytes
            ?: driveRepository.getQuota().getOrNull()?.quota?.remainingBytes
        return VaultSizeLimit.limitBytes(filter, manual, remaining)
    }

    /** 海报墙页的进程级状态：扫描与补刮不随离开页面而停。 */
    val posterWall: PosterWallState? = libraryStore?.let { store ->        PosterWallState(
            clients = clientManager,
            store = store,
            scraper = libraryScraper,
            metaTubeBase = { preferences.metaTubeUrlFlow.first().trim() },
            translation = translation,
            // 传取值函数：这个状态在启动时就建好，那时多半还没登录，
            // 直接存实例会一直拿着「未登录」占位对象
            vaultStore = { this.vaultStore },
            // 引用条目多大才不列出来，每一轮列表都现算：设置改了、配额刷新了都算数
            vaultSizeLimitBytes = { vaultSizeLimitBytes() },
            vaultSizeFilterChanges = combine(
                preferences.vaultSizeFilterFlow,
                preferences.vaultSizeLimitGbFlow,
                driveRepository.quotaFlow,
            ) { _, _, _ -> Unit },
            // 设置里的「启动时自动补刮元数据」：启动与换号时各读一次，改完下次启动生效
            autoEnrichOnLaunch = { preferences.autoEnrichOnLaunchFlow.first() },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        )
    }

    /**
     * 刚登录/重装时 MetaTube 地址要等加密同步把云端 `metatube-*.json` 拉下来才写进账号槽位。
     * 若进海报墙那会儿地址还是空的，补刮探测失败会跳过整轮；这里等地址从空变为非空再补一轮，
     * 不用等下次回到前台或重新扫描。
     */
    init {
        backgroundScope.launch {
            var wasEmpty = false
            preferences.metaTubeUrlFlow.collectLatest { url ->
                val empty = url.trim().isEmpty()
                if (!empty && wasEmpty) posterWall?.enrich(silent = true)
                wasEmpty = empty
            }
        }
    }

    /**
     * 「随机关键帧」连播：海报墙顶栏按钮触发，从库里随机抽一个关键帧开播，
     * 从那一点放到片尾，播完接下一段。随机单位是标记本身，一部片打了多个点就有多次机会。
     *
     * 用 lazy：它要读海报墙的库，而 [libraryStore] 在上面才初始化。
     */
    val randomKeyframes: dev.piko.ui.random.RandomKeyframes by lazy {
        dev.piko.ui.random.RandomKeyframes(
            marks = keyframeMarks,
            files = { libraryStore?.allFiles().orEmpty() },
            syncScope = backgroundScope,
        )
    }

    /**
     * 译名与收藏（作品/演员/标签）随账号同步到网盘 `.piko/library-*.json`。
     * 单独一份：它们是库数据，体积随作品数长，不该跟着改设置一起重传。
     */
    val librarySync: LibrarySync? = libraryStore?.let { store ->
        LibrarySync(
            clients = clientManager,
            remote = DriveSettingsStore(clientManager, driveRepository, "library-"),
            store = store,
            scope = backgroundScope,
            enabled = preferences.settingsSyncFlow,
            // 别的设备改了译名或收藏：让海报墙重读一遍，不用退出去再进来
            onApplied = { posterWall?.refreshList() },
        ).also { it.start() }
    }

    /**
     * 元数据整份备份/恢复（设置 → 数据 → 元数据备份）。
     *
     * 与 [librarySync] 分工：那个是增量（译名、收藏），这份是手动拍的整份快照，
     * 每次新建 `.piko/meta-backup-<时间戳>.json`，不删旧份。
     */
    val metadataBackup: MetadataBackupSync? = libraryStore?.let { store ->
        MetadataBackupSync(
            clients = clientManager,
            remote = DriveSettingsStore(clientManager, driveRepository, MetadataBackup.FILE_PREFIX),
            store = store,
            // 恢复后海报墙要重读：不然退出去再进来才看得到新数据
            onRestored = { posterWall?.refreshList() },
        )
    }

    val instantSaveRecords = InstantSaveRecords(clientManager, cacheStore, backgroundScope)
    // 主线程且与进程同寿：会话在这个作用域上改 Compose 状态，离开网盘页后解压仍要继续。
    // 这些进程级 Compose 状态持有者须在全局快照中预创建，避免首次在 snapshotFlow 的只读快照或未提交的组合快照里惰性实例化后跨快照读取崩溃。
    val archiveExtractSession: ArchiveExtractSession = ArchiveExtractSession(
        clientProvider = clientManager,
        driveRepository = driveRepository,
        vault = archivePasswords,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    )

    val receivingActivity = dev.piko.shared.presentation.ReceivingActivity(
        instantSaveRecords, uploadManager, instantMagnetRepository.offlineSubmissions, archiveExtractSession, offlinePacks, backgroundScope,
    )

    val instantSession: InstantSession = InstantSession(
        newScope = { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) },
        newState = { scope, magnet ->
            InstantSheetState(
                instantMagnetRepository,
                driveRepository,
                preferences,
                previewTempFolder,
                offlinePacks,
                instantSaveRecords,
                scope,
                magnet,
                saveTargetContext = saveTargets.context,
            )
        },
        newStateForDraft = { scope, saveScope, magnet, target ->
            InstantSheetState(
                instantMagnetRepository, driveRepository, preferences, previewTempFolder,
                offlinePacks, instantSaveRecords, scope, magnet,
                saveTargetContext = target, saveScope = saveScope,
            )
        },
    )

    val addLink by lazy { dev.piko.shared.presentation.AddLinkViewModel(instantSession) }

    /** 挂在进程级服务上，网盘页被压栈页临时盖住而离开组合时状态不丢；主动关掉面板即结束会话，见 [SegmentSession]。 */
    val segmentSession: SegmentSession by lazy { SegmentSession() }

    val duplicateSessions = androidx.compose.runtime.mutableStateListOf<DuplicateSession>()

    fun newDuplicateSession(): DuplicateSession =
        DuplicateSession(
            newScope = { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) },
            newState = { scope, root -> DuplicateFinderState(clientManager, driveRepository, scope, root) },
        ).also(duplicateSessions::add)

    fun releaseDuplicateSession(session: DuplicateSession) {
        session.end()
        duplicateSessions.remove(session)
    }

    val duplicateSession: DuplicateSession by lazy { newDuplicateSession() }

    // 网盘页重建后，进过的压缩包的密码与列过的层还在，见 ArchiveBrowser
    val archiveBrowser: ArchiveBrowser by lazy {
        ArchiveBrowser(clientManager, archivePasswords, scratchFolder = { owner -> previewTempFolder.folderId(owner) })
    }

    // 主线程且与进程同寿：离开网盘页后归档仍要继续（在全局快照中预创建，避免被 snapshotFlow 首次触发）
    val folderVaultSession: FolderVaultSession = FolderVaultSession(
        driveRepository, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    ).also { session ->
        session.conflictReason = { targets ->
            val commands = dev.piko.shared.presentation.FileCommands(driveRepository, fileWrites, vault = session, receiving = receivingActivity)
            (commands.vaultAvailability(targets) as? dev.piko.shared.presentation.ActionAvailability.Blocked)?.reason
        }
    }

    // 点进行中的系统通知要看传输页。应用可能正冷启动、还没登录，所以是待办而不是事件，由主界面组合时取走，
    // 外部通知要求打开任务页，主界面出现后再消费。
    private val _openTransfersRequested = MutableStateFlow(false)
    val openTransfersRequested: StateFlow<Boolean> = _openTransfersRequested.asStateFlow()

    fun requestOpenTransfers() {
        _openTransfersRequested.value = true
    }

    fun consumeOpenTransfersRequest() {
        _openTransfersRequested.value = false
    }

    // 切到传输页时一并给的提示（如刚存下默认下载画质）。发出时传输页还没组合出来，SharedFlow 没有订阅者会丢掉，
    // 所以用 Channel 存着，等传输页取走
    private val transfersNotices = Channel<String>(Channel.BUFFERED)
    val transfersNotice: Flow<String> = transfersNotices.receiveAsFlow()

    fun noticeOnTransfers(message: String) {
        transfersNotices.trySend(message)
    }

    // 主线程且与进程同寿：打开完整播放器时随机片段页可能被销毁，队列要留着回来接着看
    val clipFeedSession: ClipFeedSession by lazy {
        ClipFeedSession(clientManager, driveRepository, mediaRepository, cacheStore, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), preferences)
    }

    init {
        backgroundScope.launch {
            clientManager.currentClient.collect { client ->
                subtitleCalibrations.switchAccount(client?.account)
            }
        }
        val mainSessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        // 登录或切号瞬间在主线程全局快照里预热 taskCenter，避免首次在 snapshotFlow 的只读快照或未提交的组合快照中创建 TransfersState
        mainSessionScope.launch {
            clientManager.currentClient.collect { client ->
                if (client != null) taskCenterFor(client.account)
            }
        }
        // 未完成的添加链接、查重、解压、片段下载、信息流与归档都属于上一个账号：保存目标、文件 ID 都是那边的。
        // 主线程上当场结束，会话的状态只在主线程上改
        mainSessionScope.launchOnAccountLeave(clientManager) { left ->
            val transition = if (clientManager.currentClient.value == null) "Signed out" else "Switched account"
            PikoLog.i(TAG, "$transition: ending process-scoped sessions for previous account")
            presentationStores.leave(left)
            if (taskCenterAccount == left) { taskCenterAccount = null; taskCenterState = null }
            fileWrites.clear(left)
            historyEdits.clear(left)
            vaultEntryEdits.clear(left)
            instantSaveRecords.clearAttempts(left)
            instantMagnetRepository.offlineSubmissions.clear(left)
            driveRepository.localMounts.access?.cancelPending()
            driveRepository.enterAccount(clientManager.currentClient.value?.account)
            subtitleCalibrations.switchAccount(clientManager.currentClient.value?.account)
            _fileHighlightRequested.value?.takeIf { it.account == left }?.let(::consumeFileHighlight)
            instantSession.clear()
            duplicateSessions.toList().forEach { it.end() }
            duplicateSessions.clear()
            archiveExtractSession.clear(left)
            archiveBrowser.clear()
            segmentSession.end()
            clipFeedSession.endAccount(left)
            folderVaultSession.cancel()
            dev.piko.shared.media.proxy.ExternalPlayerStreams.closeAll()
            dev.piko.shared.media.proxy.HtmlDocumentProxySessions.closeAll()
        }
        backgroundScope.launch {
            val cleanedAccounts = mutableSetOf<String>()
            // 海报墙索引按账号各一份。启动时登录态是异步恢复的，PosterWallState.init
            // 往往跑在账号就绪之前——那时库还打不开，列表为空、目录显示「未选择」。
            // 这里在账号第一次就绪时补一次重载，换号与重新登录同样走这条路
            var loadedPosterAccount: String? = null
            clientManager.currentClient.collectLatest { client ->
                if (client == null) {
                    // 登出：海报墙不能留着上一个账号的作品与目录
                    if (loadedPosterAccount != null) {
                        loadedPosterAccount = null
                        posterWall?.onAccountChanged()
                    }
                    return@collectLatest
                }
                // 换号或重新登录：海报墙索引按账号各一份，这里切库重载
                if (client.account != loadedPosterAccount) {
                    loadedPosterAccount = client.account
                    posterWall?.onAccountChanged()
                }
                coroutineScope {
                    // 等目标账号的持久化库与各账号钩子初始化完毕后再触发恢复，避免换号瞬间读到上一账号或空状态
                    driveRepository.durableStore?.readyState?.first { it?.account == client.account }
                    // 触发惰性会话实例化，使未进入任务页/网盘页时服务端解压恢复亦能随账号就绪启动
                    withContext(Dispatchers.Main.immediate) { archiveExtractSession }
                    // 启动时增量检查网盘里的关键帧备份（只读变了的 json 时间点，不下图），
                    // 其它设备新打的点直接合并进本机，「随机关键帧」不用先点进详情页也能用
                    launch {
                        runCatching { keyframeMarks.syncAllMarksFromCloud() }
                            .logFailure(TAG, "Failed to sync keyframe marks on launch")
                    }
                    val pendingInstantJobs = driveRepository.workJournal
                        ?.loadInProgressInstantSaveJobs(client.account)
                        .orEmpty()
                    val hasReusablePreviews = pendingInstantJobs.any { (_, payload) -> payload.reusableIds.isNotEmpty() }
                    if (!hasReusablePreviews && cleanedAccounts.add(client.account)) {
                        previewTempFolder.clear(client).logFailure(TAG, "Failed to clean up Piko-Temp after sign-in")
                    }
                    launch {
                        runCatching {
                            dev.piko.shared.state.InstantSaveRecovery.resumeInProgress(
                                client = client,
                                driveRepo = driveRepository,
                                instantRepo = instantMagnetRepository,
                                saveRecords = instantSaveRecords,
                            )
                            if (hasReusablePreviews && cleanedAccounts.add(client.account)) {
                                previewTempFolder.clear(client).logFailure(TAG, "Failed to clean up Piko-Temp after instant-save recovery")
                            }
                        }.logFailure(TAG, "Failed to resume durable instant-save jobs")
                    }
                    // 换号或退出登录时 collectLatest 取消它，换成新账号的记录重来
                    offlinePacks.run(client.account)
                }
            }
        }
    }
}

private const val TAG = "Services"
private const val FOREGROUND_SYNC_COOLDOWN_MS = 60_000L

enum class PassphraseUpdateResult {
    SavedAndSynced,
    KeyMismatch,
    SavedOffline,
    Failed,
}

val LocalPikoServices = staticCompositionLocalOf<PikoServices> {
    error("PikoServices 未提供，入口要用 PikoApp 包一层")
}

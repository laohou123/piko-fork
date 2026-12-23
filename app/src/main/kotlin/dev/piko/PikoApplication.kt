package dev.piko

import android.app.Application
import android.os.Build
import android.util.Log
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import okio.Path.Companion.toOkioPath
import dev.piko.data.auth.AndroidPikoSessionStore
import dev.piko.data.auth.SessionManager
import dev.piko.data.repository.DriveRepository
import dev.piko.download.AndroidPikoDownloadStorage
import dev.piko.download.AndroidPikoSegmentDownloader
import dev.piko.download.WorkResultNotifier
import dev.piko.library.AndroidLibraryDriverFactory
import dev.piko.library.AndroidSubtitleFileSaver
import dev.piko.platform.AndroidPikoPlatform
import dev.piko.platform.followSystemAnimatorScale
import dev.piko.shared.data.FilePikoCacheStore
import dev.piko.shared.data.streamingCodec
import kotlinx.serialization.json.Json
import dev.piko.shared.sync.JvmSyncCipher
import dev.piko.shared.media.subtitle.OnlineSubtitleService
import dev.piko.shared.network.createPikoAuxiliaryHttpClient
import dev.piko.shared.scrape.MetaTubeService
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import dev.piko.shared.data.InstantMagnetRepository
import dev.piko.shared.data.PikoClientManager
import java.io.File
import dev.piko.shared.download.DownloadService
import okio.Path.Companion.toOkioPath
import dev.piko.shared.download.PikoDownloadCoordinator
import dev.piko.shared.i18n.PikoLocale
import dev.piko.shared.log.LogLevel
import dev.piko.shared.log.PikoLog
import dev.piko.shared.media.FileClipCache
import dev.piko.shared.media.MediaService
import dev.piko.shared.media.PikoMediaRepository
import dev.piko.shared.media.cache.CachePolicy
import dev.piko.shared.media.cache.createJvmCacheManager
import dev.piko.shared.media.storyboard.FileStoryboardCache
import dev.piko.shared.memory.MemoryPolicy
import dev.piko.shared.memory.MemoryTrim
import dev.piko.shared.memory.PikoMemoryGovernor
import dev.piko.shared.memory.cacheBudget
import dev.piko.shared.net.PikoProxySelector
import dev.piko.shared.state.InstantSession
import dev.piko.shared.upload.PikoUploadCoordinator
import dev.piko.ui.PikoServices
import dev.piko.ui.theme.PikoMotionScale
import dev.piko.upload.AndroidPikoUploadSources
import dev.piko.update.AppUpdater
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient

class PikoApplication : Application(), SingletonImageLoader.Factory {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var sessionManager: SessionManager
        private set

    /** 共享界面用到的进程级对象，经 LocalPikoServices 交给界面。 */
    lateinit var services: PikoServices
        private set

    lateinit var platform: AndroidPikoPlatform
        private set

    // 以下几项是 services 的别名：播放器与下载服务还在 app 模块里，经这里取用
    val clientManager: PikoClientManager get() = services.clientManager
    val driveRepository: DriveRepository get() = services.driveRepository
    val instantMagnetRepository: InstantMagnetRepository get() = services.instantMagnetRepository
    val mediampMediaRepository: MediaService get() = services.mediaRepository
    val downloadManager: DownloadService get() = services.downloadManager
    val uploadManager: PikoUploadCoordinator get() = services.uploadManager
    val instantSession: InstantSession get() = services.instantSession

    /** 首次用到时才建：开屏检查要等界面第一次组合，不必在 onCreate 里就先建一个 HTTP 客户端。 */
    val appUpdater by lazy { AppUpdater(this) }

    private val baseTransportBudgetBytes: Long by lazy {
        (Runtime.getRuntime().maxMemory() / 8L).coerceAtMost(48L * 1024 * 1024)
    }

    private val imageMemoryCacheMaxBytes: Long by lazy {
        val maxHeap = Runtime.getRuntime().maxMemory()
        (maxHeap / 8L).coerceIn(ANDROID_IMAGE_MIN_MEMORY_BYTES.coerceAtMost(maxHeap / 4L), ANDROID_IMAGE_MAX_MEMORY_BYTES)
    }

    @Volatile
    private var initializedImageLoader: ImageLoader? = null

    fun restoreTransportMemoryBudget() {
        // Activity resume changes visibility, not the pressure recovery state.
        PikoMemoryGovernor.Shared.onVisibilityChanged(true)
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val governor = PikoMemoryGovernor.Shared
        // Android 14 still delivers these signals. Keep independent checks: BACKGROUND also hides UI.
        if (level >= TRIM_MEMORY_UI_HIDDEN) governor.onVisibilityChanged(false)
        if (level >= TRIM_MEMORY_BACKGROUND) governor.onPlatformTrim(MemoryTrim.Background)
        if (level < TRIM_MEMORY_UI_HIDDEN) {
            when (level) {
                TRIM_MEMORY_RUNNING_CRITICAL -> governor.onPlatformTrim(MemoryTrim.Critical)
                TRIM_MEMORY_RUNNING_LOW -> governor.onPlatformTrim(MemoryTrim.Low)
                TRIM_MEMORY_RUNNING_MODERATE -> governor.onPlatformTrim(MemoryTrim.Moderate)
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        PikoMemoryGovernor.Shared.onPlatformTrim(MemoryTrim.Critical)
    }

    /**
     * 把旧版本留在 cacheDir 的树索引库搬到 filesDir。
     *
     * 只在目标目录还没有任何文件时执行（首次升级到本版本）。
     * `.db` / `.db-wal` / `.db-shm` 必须一起搬，否则 WAL 里的已提交页会丢。
     * 同一分区内 rename 是原子的；rename 不可用时退回拷贝，拷贝失败则清掉半成品，
     * 让上层走一次干净的全量重建，而不是留下一个损坏的库。
     */
    private fun adoptLegacyTreeIndex(legacy: File, target: File) {
        if (target.isDirectory && target.listFiles()?.isNotEmpty() == true) return
        val sources = legacy.listFiles()?.filter { it.isFile } ?: return
        if (sources.isEmpty()) return
        if (!target.isDirectory && !target.mkdirs()) {
            PikoLog.w("App", "Tree index migration skipped: cannot create ${target.path}")
            return
        }
        var moved = 0
        for (src in sources) {
            val dst = File(target, src.name)
            if (dst.exists()) continue
            val ok = runCatching {
                src.renameTo(dst) || src.copyTo(dst, overwrite = true).length() == src.length()
            }.getOrDefault(false)
            if (ok) {
                moved++
                if (src.exists()) src.delete()
            } else {
                dst.delete()
            }
        }
        PikoLog.i("App", "Migrated tree index store cacheDir -> filesDir (files=$moved, dir=${target.path})")
    }

    private fun applyMemoryPolicy(policy: MemoryPolicy) {
        if (::services.isInitialized) {
            services.clientManager.setTransportMemoryBudgetBytes(policy.cacheBudget(baseTransportBudgetBytes))
        }
        initializedImageLoader?.memoryCache?.let { cache ->
            cache.maxSize = policy.cacheBudget(imageMemoryCacheMaxBytes)
            cache.trimToSize(cache.maxSize)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        installLog()

        sessionManager = SessionManager(this).also { it.preloadMainPreferences() }
        // 先于进程级服务与系统通知渠道初始化语言绑定，确保无 Activity 唤起或冷启动时通知渠道按用户语言注册
        val systemLocale = android.content.res.Resources.getSystem().configuration.locales.get(0) ?: java.util.Locale.getDefault()
        PikoLocale.bindSystemLocale(systemLocale.toLanguageTag())
        PikoLocale.apply(sessionManager.currentAppLanguage())
        dev.piko.shared.media.player.SubtitleEncoding.install(dev.piko.shared.media.player.JvmSubtitleTextTranscoder)
        dev.piko.shared.media.reader.DocumentTextDecoder.install(dev.piko.shared.media.reader.JvmDocumentCharsetDecoder)
        installProxy()
        val clientManager = PikoClientManager(
            sessionStore = AndroidPikoSessionStore(this),
            scope = appScope,
            transportMemoryBudgetBytes = baseTransportBudgetBytes,
            restoreLocallyImmediately = true,
        )
        // 目录树索引库（SQLite WAL）放 filesDir，不能放 cacheDir：cacheDir 会被系统空间清理、
        // 手机管家、各类"清理缓存"无通知删除，库一没就得全量重建（本机约 60 秒），
        // 期间切后台还会被回收，形成"一直转圈然后闪退"的循环。
        val treeIndexRoot = File(filesDir, "piko/trees").also { target ->
            adoptLegacyTreeIndex(File(cacheDir, "piko/trees"), target)
        }
        val clipCache = FileClipCache(File(cacheDir, "piko/clip-cache"))
        val mediaRepository = PikoMediaRepository(
            clientManager,
            sessionManager,
            clipCache = clipCache,
        )
        val cacheStore = FilePikoCacheStore(
            File(cacheDir, "piko").path,
            jsonCodec = Json { ignoreUnknownKeys = true }.streamingCodec(),
        )
        val storyboardCache = FileStoryboardCache(File(cacheDir, "piko/storyboards").path)
        val downloadManager = PikoDownloadCoordinator(
            clientProvider = clientManager,
            preferences = sessionManager,
            storage = AndroidPikoDownloadStorage(this, sessionManager, appScope),
            scope = appScope,
            segmentDownloader = AndroidPikoSegmentDownloader(this),
            mediaRepository = mediaRepository,
            cacheStore = cacheStore,
        )
        val initialCacheSnapshot = sessionManager.currentSnapshot
        val cacheManager = createJvmCacheManager(
            scope = appScope,
            imageCacheDir = File(cacheDir, "piko/image-cache"),
            fileCachePool = downloadManager.fileCachePool,
            storyboardCache = storyboardCache,
            clipCache = clipCache,
            treeIndexDir = treeIndexRoot,
            initialPolicy = CachePolicy(
                maxTotalBytes = initialCacheSnapshot.cacheMaxBytes,
                maxAgeDays = initialCacheSnapshot.cacheMaxAgeDays,
            ),
            onClearImages = {
                initializedImageLoader?.let { loader ->
                    loader.memoryCache?.clear()
                    loader.diskCache?.clear()
                }
            },
        )
        services = PikoServices(
            platformPreferences = sessionManager,
            clientManager = clientManager,
            mediaRepository = mediaRepository,
            downloadManager = downloadManager,
            uploadSources = AndroidPikoUploadSources(this),
            localFileAccess = { changed -> dev.piko.platform.AndroidLocalFileAccess(this, appScope, changed) },
            cacheStore = cacheStore,
            treeDatabaseFactory = dev.piko.shared.data.AndroidPikoTreeDatabaseFactory(treeIndexRoot),
            durableDatabaseFactory = dev.piko.shared.data.AndroidPikoTreeDatabaseFactory(File(noBackupFilesDir, "piko/work")),
            storyboardCache = storyboardCache,
            cacheManager = cacheManager,
            syncCipher = JvmSyncCipher(),
            // MetaTube 地址/令牌按账号存，云同步写入的是账号槽位；用账号作用域包装读当前账号
            metaTube = MetaTubeService(
                dev.piko.shared.data.AccountScopedPreferences(sessionManager, clientManager, cacheStore),
                cacheStore = cacheStore,
                scope = appScope,
            ) {
                HttpClient(OkHttp) {
                    engine {
                        config {
                            dispatcher(okhttp3.Dispatcher().apply {
                                maxRequests = 64
                                maxRequestsPerHost = 16
                            })
                        }
                    }
                }
            },
            // 海报墙与刮削：索引库按账号各一个 SQLite，刮削源共用带超时的客户端工厂
            libraryDriverFactory = AndroidLibraryDriverFactory(this),
            scrapeHttpClientFactory = {
                HttpClient(OkHttp) {
                    install(HttpTimeout) {
                        requestTimeoutMillis = 30_000
                        connectTimeoutMillis = 15_000
                        socketTimeoutMillis = 30_000
                    }
                }
            },
            // 在线字幕搜索：上游 1.8.0 的在线检索服务（迅雷 / SubtitleCat 内置于服务）
            onlineSubtitles = OnlineSubtitleService(preferences = sessionManager) {
                createPikoAuxiliaryHttpClient(OkHttp) {
                    engine {
                        config {
                            dispatcher(okhttp3.Dispatcher().apply {
                                maxRequests = 32
                                maxRequestsPerHost = 8
                            })
                        }
                    }
                }
            },
            translationHttpClientFactory = {
                // 翻译一次要几十秒，超时按分钟级给；真正的单批上限在 TranslationClient 里控
                HttpClient(OkHttp) {
                    install(HttpTimeout) {
                        requestTimeoutMillis = 120_000
                        connectTimeoutMillis = 15_000
                        socketTimeoutMillis = 120_000
                    }
                    engine {
                        config {
                            // OkHttp 默认对同一域名只放 5 个并发请求：翻译并发调到 6 以上时，
                            // 多出来的请求会在客户端排队，看起来就是"设了高并发还是慢"
                            dispatcher(
                                okhttp3.Dispatcher().apply {
                                    maxRequests = 64
                                    maxRequestsPerHost = 32
                                },
                            )
                        }
                    }
                }
            },
            subtitleSaver = AndroidSubtitleFileSaver(this),
            // 关键帧缩略图跟着标记一起备份：上传读这里，换机后下载也写这里
            keyframeImageFiles = {
                dev.piko.ui.screens.player.AndroidKeyframeImageFiles(filesDir)
            },
        )
        appScope.launch {
            combine(sessionManager.cacheMaxBytesFlow, sessionManager.cacheMaxAgeDaysFlow) { cap, days -> cap to days }
                .distinctUntilChanged()
                .drop(1)
                .collect { (cap, days) -> cacheManager.applyPolicy(cap, days) }
        }
        appScope.launch {
            PikoMemoryGovernor.Shared.policy.collect(::applyMemoryPolicy)
        }
        appScope.launch {
            val runtime = Runtime.getRuntime()
            while (isActive) {
                PikoMemoryGovernor.Shared.onHeapSample(runtime.totalMemory() - runtime.freeMemory(), runtime.maxMemory())
                delay(5_000)
            }
        }
        val motionScale = PikoMotionScale().apply { followSystemAnimatorScale(this@PikoApplication) }
        appScope.launch { sessionManager.reduceMotionFlow.collect { motionScale.appReduced = it } }
        appScope.launch { sessionManager.einkModeFlow.collect { motionScale.einkReduced = it } }
        platform = AndroidPikoPlatform(this, { appUpdater }, motionScale)
        val notifier = WorkResultNotifier(this, services, appScope).also { it.start() }
        appScope.launch {
            sessionManager.appLanguageFlow.collect { lang ->
                PikoLocale.apply(lang)
                notifier.refreshChannel()
            }
        }
    }

    /**
     * 要赶在 SDK、图片加载与更新检查建出 OkHttpClient 之前：它们建客户端时取走默认的 ProxySelector。
     * 同步读一次设置，手动代理从第一个请求起就生效；之后改设置经 flow 跟上。
     */
    private fun installProxy() {
        PikoProxySelector.install(sessionManager.currentProxySetting())
        appScope.launch { sessionManager.proxySettingFlow.collect(PikoProxySelector::apply) }
    }

    /**
     * 日志放在私有的 files/logs，导出时另拷一份到缓存目录再分享；同时接管未捕获异常确保崩溃栈先落盘。
     * debug 包同时进 logcat；release 包不进，省掉每条一次的 logcat 写入。
     */
    private fun installLog() {
        val echo: ((LogLevel, String, String, Throwable?) -> Unit)? = if (BuildConfig.DEBUG) {
            { level, tag, message, error ->
                val priority = when (level) {
                    LogLevel.DEBUG -> Log.DEBUG
                    LogLevel.INFO -> Log.INFO
                    LogLevel.WARN -> Log.WARN
                    LogLevel.ERROR -> Log.ERROR
                }
                Log.println(priority, "Piko/$tag", if (error == null) message else "$message\n${PikoLog.redact(Log.getStackTraceString(error))}")
            }
        } else {
            null
        }
        PikoLog.install(File(filesDir, "logs").path, echo = echo)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            PikoLog.e("Crash", "Uncaught exception on thread ${thread.name}", error)
            // 进程马上就没了，等写入协程把这条落盘；卡住也只等一秒，不耽误系统的崩溃处理
            runBlocking { withTimeoutOrNull(1_000) { PikoLog.flush() } }
            previous?.uncaughtException(thread, error)
        }
        PikoLog.i(
            "App",
            "App started: Piko ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}), Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}",
        )
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        val okHttpClient = OkHttpClient.Builder()
            .dispatcher(okhttp3.Dispatcher().apply {
                maxRequests = 96
                maxRequestsPerHost = 32
            })
            .connectionPool(okhttp3.ConnectionPool(32, 2, TimeUnit.MINUTES))
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()

        return ImageLoader.Builder(context)
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizeBytes(PikoMemoryGovernor.Shared.policy.value.cacheBudget(imageMemoryCacheMaxBytes))
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "piko/image-cache").toOkioPath())
                    .maxSizeBytes(ANDROID_IMAGE_DISK_CACHE_BYTES)
                    .build()
            }
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { okHttpClient }))
            }
            // 海报墙的封面与截图走 MetaTube 代理，每张都要服务端现取；落到磁盘后
            // 第二次打开直接读本地，不进网络。放 cacheDir（系统空间紧张时可回收），
            // 上限 200MB——按每部约 10 张 × 40KB 算，够存数千部。
            .diskCache {
                DiskCache.Builder()
                    .directory(context.cacheDir.resolve("image_cache").toOkioPath())
                    .maxSizeBytes(200L * 1024 * 1024)
                    .build()
            }
            .build()
            .also {
                initializedImageLoader = it
                applyMemoryPolicy(PikoMemoryGovernor.Shared.policy.value)
            }
    }

    companion object {
        private const val ANDROID_IMAGE_MIN_MEMORY_BYTES = 24L * 1024L * 1024L
        private const val ANDROID_IMAGE_MAX_MEMORY_BYTES = 64L * 1024L * 1024L
        private const val ANDROID_IMAGE_DISK_CACHE_BYTES = 256L * 1024L * 1024L

        lateinit var instance: PikoApplication
            private set
    }
}

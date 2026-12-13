package dev.piko.shared.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.piko.shared.data.DuplicateScanEvent
import dev.piko.shared.data.DuplicateScanner
import dev.piko.shared.data.PikoClientProvider
import dev.piko.shared.data.ScanStop
import dev.piko.shared.data.ScannedFile
import dev.piko.data.repository.isPlayableVideo
import dev.piko.shared.data.VaultEdits
import dev.piko.shared.data.VaultEntry
import dev.piko.shared.data.VaultStore
import dev.piko.shared.library.LibraryStore
import dev.piko.shared.library.LibraryScraper
import dev.piko.shared.library.NamedCount
import dev.piko.shared.library.ScannedWork
import dev.piko.shared.library.ScannedWorkFile
import dev.piko.shared.library.WorkRow
import dev.piko.shared.log.PikoLog
import dev.piko.shared.naming.av.matchAv
import dev.piko.shared.naming.av.matchAvFile
import dev.piko.shared.translate.TranslationGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

/**
 * 海报墙：扫目录 → 按番号归组 → 列表/按演员/按标签 → 补刮元数据。
 *
 * 索引（番号、文件、演员、标签）全在本地 SQLite（[LibraryStore]），网盘只被读：
 * 一轮扫描之后列表、筛选、详情都走本地库，不重复请求网盘。元数据一部一补：
 * 扫到的作品先入库（标题封面都空），[enrich] 再逐个找刮削源补上，失败的留在
 * 「待刮削」里下次补。
 *
 * 扫描复用 [DuplicateScanner]：递归列目录、有并发与上限，按停止键保留已扫部分。
 */
class PosterWallState(
    private val clients: PikoClientProvider,
    private val store: LibraryStore,
    private val scraper: LibraryScraper?,
    /** 当前 MetaTube 地址：换域名后用它把库里的图片地址重拼一遍，不用重新刮削。 */
    private val metaTubeBase: suspend () -> String,
    /** AI 翻译（片名与字幕）。未配置模型时为 null，翻译入口置灰。 */
    private val translation: TranslationGateway? = null,
    /**
     * 归档清单：扫目录时收下的 `.piko-vault-*.json` 由它解析成条目。
     * 为空时引用库一直是空的（不影响普通扫描）。
     *
     * 传的是取值函数而不是实例：海报墙状态在 App 启动时就建好，那时往往还没登录，
     * 仓库给的是一个「未登录」占位对象；把它存下来，登录后读清单永远是未登录。
     * 每轮扫描现取一次才能拿到当前账号的。
     */
    private val vaultStore: () -> VaultStore? = { null },
    /**
     * 引用条目体积上限（字节），null 表示不过滤。传取值函数：设置与账号剩余空间都会变，
     * 每轮回查一次现算，开了会员或清空回收站之后不用重启就能看到藏起来的条目。
     */
    private val vaultSizeLimitBytes: suspend () -> Long? = { null },
    /**
     * 上限可能变了（改设置、配额刷新）。收到就重查列表与统计，不必等用户切筛选或重进页面。
     * 在 init 里收集，状态活多久就听多久。
     */
    private val vaultSizeFilterChanges: Flow<Unit>? = null,
    /**
     * 启动（进海报墙）与换账号时是否自动补刮元数据，对应设置里的开关。
     * 传取值函数而不是布尔：状态在 App 启动时就建好，那时偏好可能还没读出来。
     * 注意只管这两处；扫描完成、换刮削源、手动点「补刮元数据」都不受它影响。
     */
    private val autoEnrichOnLaunch: suspend () -> Boolean = { true },
    private val scope: CoroutineScope,
) {
    enum class Phase { IDLE, SCANNING, DONE, FAILED }

    /**
     * 全部 / 收藏 / 按演员 / 按标签 / 只看已刮削 / 只看未刮削 / 只看引用保存。
     * [filterName] 只在 ACTOR 与 TAG 下有意义。
     */
    enum class Filter { ALL, FAVORITE, ACTOR, TAG, SCRAPED, UNSCRAPED, VAULT }

    var phase by mutableStateOf(Phase.IDLE)
        private set

    /** 扫描根目录：没设过时为 null，界面显示「选择目录」。 */
    var rootFolder by mutableStateOf<Pair<String, String>?>(null)
        private set

    var scannedFolders by mutableStateOf(0)
        private set
    var scannedFiles by mutableStateOf(0)
        private set

    /** 扫描提前结束的原因，完整走完为 null。 */
    var scanStop by mutableStateOf<ScanStop?>(null)
        private set
    var scanError by mutableStateOf<String?>(null)
        private set

    /** 列表筛选：全部 / 按演员 / 按标签。[filterName] 是选中的演员或标签名。 */
    var filter by mutableStateOf(Filter.ALL)
        private set
    var filterName by mutableStateOf<String?>(null)
        private set

    /** 搜索词：番号、标题、演员、标签任一处包含就留下。空串表示不搜。 */
    var query by mutableStateOf("")
        private set

    /**
     * 搜索框是否展开。放在 state 里而不是界面的 remember：海报墙是底部导航的一页，
     * 点进作品详情再返回时这一页会重新组合，remember 的值会丢，搜索框就自己收起来了。
     */
    var searchActive by mutableStateOf(false)
        private set

    /**
     * 这次展开搜索要不要把光标放进输入框。只有用户刚点搜索时为 true；
     * 从详情页返回、切 tab 回来时海报墙会重新组合，若每次都抢焦点就会自动弹起输入法。
     */
    var searchFocusPending by mutableStateOf(false)
        private set

    // 不叫 setSearchActive：var searchActive 的属性 setter 会生成同 JVM 签名的方法，撞名
    fun setSearchOpen(active: Boolean) {
        if (active && !searchActive) searchFocusPending = true
        searchActive = active
        // 收起搜索就把词清掉：留下一个看不见的词，列表还按它过滤，摸不着头脑
        if (!active && query.isNotEmpty()) updateQuery("")
    }

    /** 取走「要不要抢焦点」，取过就清掉：同一次展开只抢一次。 */
    fun consumeSearchFocus(): Boolean {
        val pending = searchFocusPending
        searchFocusPending = false
        return pending
    }

    /**
     * 海报墙的滚动位置（首项下标与像素偏移）。
     *
     * 故意**不是** Compose 的 mutableStateOf：界面只在首次组合时读一次作为初始值，
     * 滚动时每帧都写，若进了快照系统会把整页重组几百次。切到别的 tab 再回来接着看，
     * 进程退出后这里随对象重建归零，正好是"重开 App 回到顶部"。
     */
    var scrollIndex: Int = 0
        private set
    var scrollOffset: Int = 0
        private set

    /** 界面滚动时回写位置。 */
    fun rememberScroll(index: Int, offset: Int) {
        scrollIndex = index
        scrollOffset = offset
    }

    /** 正在单部刮削的番号（详情页「刮削这部」按钮），null 表示没有。 */
    var scrapingCode by mutableStateOf<String?>(null)
        private set

    var works by mutableStateOf<List<WorkRow>>(emptyList())
        private set
    var actors by mutableStateOf<List<NamedCount>>(emptyList())
        private set
    var tags by mutableStateOf<List<NamedCount>>(emptyList())
        private set
    var workCount by mutableStateOf(0L)
        private set

    /** 其中已刮到元数据的数量；[workCount] 减去它就是未刮削的。 */
    var scrapedCount by mutableStateOf(0L)
        private set
    /** 引用保存的作品数：网盘里没有原文件、只记在归档清单里的那批。 */
    var vaultCount by mutableStateOf(0L)
        private set

    /** 因超过体积上限没列出来的引用作品数。界面拿它提示一句，免得以为片子丢了。 */
    var hiddenBySize by mutableStateOf(0L)
        private set
    var loading by mutableStateOf(false)
        private set

    /** 补刮元数据的进度：总数、已完成、失败；enriching 为 true 时进行中。 */
    var enriching by mutableStateOf(false)
        private set
    var enrichTotal by mutableStateOf(0)
        private set
    var enrichDone by mutableStateOf(0)
        private set
    var enrichFailed by mutableStateOf(0)
        private set

    /** 还缺中文标题的作品数（设置页显示「还有 N 部没翻」）。 */
    var titlePending by mutableStateOf(0L)
        private set

    /** 批量翻译片名进行中。 */
    var titleTranslating by mutableStateOf(false)
        private set
    var titleTotal by mutableStateOf(0)
        private set
    var titleDone by mutableStateOf(0)
        private set
    var titleTranslated by mutableStateOf(0)
        private set

    /** 给界面弹的一次性提示（保存成功、刮削源已更改之类）。 */
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private var scanner: DuplicateScanner? = null
    private var scanJob: Job? = null
    private var vaultJob: Job? = null
    private var enrichJob: Job? = null
    /** 补刮进行中又被要求补一轮（典型是扫描后引用条目异步入库），结束后再跑一次。 */
    private var enrichQueued = false
    private var titleJob: Job? = null

    init {
        scope.launch {
            // MetaTube 换了地址（域名/端口/协议）时，把库里拼好的图片地址整体重写，
            // 封面与截图不用重新刮一遍
            runCatching { store.rebuildMetaTubeBase(metaTubeBase()) }
            rootFolder = store.scanState()?.let { state ->
                state.rootFolderId?.takeIf { it.isNotEmpty() }?.let { it to (state.rootFolderName ?: "") }
            }
            workCount = store.workCount()
            scrapedCount = store.scrapedWorkCount()
            refresh()
            // 体积上限变了（改设置、配额刷新）就重查一次：藏起来的条目该回来的自己回来
            vaultSizeFilterChanges?.let { changes -> launch { changes.collect { refresh() } } }
            // 上一轮扫描有没刮到的作品（MetaTube 不通、查询失败）：进海报墙就补，
            // 不用等用户手动再扫一轮。没有待刮作品时 enrich 空转返回，不弹消息
            // 设置里关掉「启动时自动补刮」就跳过：不向刮削源发任何请求，等用户自己点
            if (autoEnrichOnLaunch()) enrich(silent = true)
        }
    }

    /** 换号：索引按账号各一份，重新读当前账号的扫描目录、作品与刮削源。 */
    fun onAccountChanged() {
        scope.launch {
            runCatching { store.rebuildMetaTubeBase(metaTubeBase()) }
            rootFolder = store.scanState()?.let { state ->
                state.rootFolderId?.takeIf { it.isNotEmpty() }?.let { it to (state.rootFolderName ?: "") }
            }
            workCount = store.workCount()
            scrapedCount = store.scrapedWorkCount()
            phase = Phase.IDLE
            scanStop = null
            scanError = null
            enriching = false
            filter = Filter.ALL
            filterName = null
            refresh()
            // 换号后同样把没刮到的补上：新账号的库可能是旧版本扫的，一样会留着没封面的作品
            // 这个开关也管它：关着时换号不自动发请求，免得切账号顺手跑一轮大批刮削
            if (autoEnrichOnLaunch()) enrich(silent = true)
        }
    }

    // ---------------------------------------------------------------- 扫描

    /** 选定了扫描目录：记住并立刻开始扫描。 */
    fun setRootFolder(folderId: String, folderName: String) {
        rootFolder = folderId to folderName
        startScan()
    }

    fun startScan() {
        val (rootId, rootName) = rootFolder ?: return
        // 扫描范围写进日志：引用保存到根目录之外时，墙上永远看不到，先看这一行能省很多猜
        PikoLog.i(TAG, "海报墙开始扫描：$rootName（$rootId）")
        scanJob?.cancel()
        enrichJob?.cancel()
        enriching = false
        val scanner = DuplicateScanner(clients).also { scanner = it }
        phase = Phase.SCANNING
        scannedFolders = 0
        scannedFiles = 0
        scanStop = null
        scanError = null
        scanJob = scope.launch {
            try {
                store.setScanning(true)
                scanner.scan(rootId).collect { event ->
                    when (event) {
                        is DuplicateScanEvent.Progress -> {
                            scannedFolders = event.folders
                            scannedFiles = event.files
                        }

                        is DuplicateScanEvent.Finished -> {
                            scannedFolders = event.folders
                            scannedFiles = event.files.size
                            scanStop = event.stop
                            phase = Phase.DONE
                            val grouped = groupByCode(event.files)
                            // 提前结束（限流、出错、用户点了停止）时不能拿半份结果去删作品，
                            // 否则没扫到的会被判成"网盘里已删除"
                            store.saveScan(
                                rootFolderId = rootId,
                                rootFolderName = rootFolder?.second,
                                works = grouped,
                                complete = event.stop == null,
                            )
                            // 引用库整批对齐：清单没扫全时只增不删，否则半份结果会把没遇到的条目当成已移除。
                            // 解析要逐份下载清单，不挡扫描出结果：先把墙画出来，引用条目在后台补上
                            vaultJob?.cancel()
                            vaultJob = scope.launch {
                                runCatching { syncVault(event.manifests, complete = event.stop == null) }
                                    .onFailure { PikoLog.w(TAG, "解析归档清单失败", it) }
                                vaultCount = store.vaultWorkCount()
                                refresh()
                                // 引用条目是刚入库的，它们的元数据（标题、封面、标签）还没刮过。
                                // 扫描那一轮的补刮已经跑在前面了，这里补一轮；正在跑时它自己会排队
                                enrich(silent = true)
                            }
                            store.setScanning(false)
                            workCount = store.workCount()
                            vaultCount = store.vaultWorkCount()
                            refresh()
                            if (grouped.isNotEmpty()) enrich(silent = true)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                PikoLog.w(TAG, "海报墙扫描失败", e)
                scanError = e.message ?: "未知错误"
                phase = Phase.FAILED
                scope.launch { store.setScanning(false) }
            }
        }
    }

    /** 提前结束扫描，已扫到的部分照常入库。 */
    fun stopScan() {
        scanner?.stop()
    }

    /**
     * 扫描到的文件按番号归成作品：认不出番号、不是视频的都不进索引
     * （字幕、图片、nfo 与海报墙无关，混进来只会把网格撑乱）。
     */
    private fun groupByCode(files: List<ScannedFile>): List<ScannedWork> {
        val byCode = LinkedHashMap<String, MutableList<ScannedWorkFile>>()
        for (scanned in files) {
            val stat = scanned.file
            if (!stat.isPlayableVideo() || stat.trashed) continue
            val stem = stat.name.substringBeforeLast('.')
            if (stem.isBlank()) continue
            val av = matchAv(stem, allowLanguageSuffix = true)
            // 认不出番号的也收：用文件名本身当 key，照样能在列表里看到、能播放。
            // 之前这里直接 continue，用户库里有 1000 个视频却只看到 800 部，剩下的莫名其妙没了。
            val code = av?.info?.code ?: stem
            byCode.getOrPut(code) { mutableListOf() } += ScannedWorkFile(
                fileId = stat.id,
                name = stat.name,
                // FileStat.size 是字符串（SDK 直接透传接口的字段），索引里存字节数
                size = stat.size.toLongOrNull() ?: 0L,
                folderId = stat.parentId,
                part = av?.info?.part,
                // 刮不到封面时用它拼缩略图。PikPak 的 hash 就是 gcid
                gcid = stat.hash.takeIf { it.isNotBlank() },
            )
        }
        return byCode.map { (code, list) -> ScannedWork(code, list.sortedBy { it.name }) }
    }

    /**
     * 把这一轮遇到的归档清单解析成作品。
     *
     * 引用条目没有网盘文件，只能靠清单里的片名、大小与 gcid 摆上墙：片名认番号，gcid 拼缩略图，
     * 播放时按 gcid 借一份对象（见 LeasedFile）。同一份内容被引用到好几个目录时按 gcid + 大小去重，
     * 删除时再把各处条目一起抹掉（[removeVaultWork]）。
     */
    /**
     * 引用条目算不算视频：口径要与网盘文件一致，扩展名之外还认清单里记下的
     * mimeType 与「时长 + 宽高」。
     *
     * 「以引用保存」允许重命名，存下来的名字可能丢了后缀（`SSIS-522` 而不是
     * `SSIS-522.mp4`），也可能是不标准后缀（`.iso`、`.dat`）。只按扩展名判，
     * 这些条目会被当成非视频丢掉——网盘页能正常播，海报墙上却没有。
     */
    private fun VaultEntry.looksLikeVideo(): Boolean =
        name.isPlayableVideo() ||
            mimeType?.startsWith("video/", ignoreCase = true) == true ||
            (!duration.isNullOrBlank() && !width.isNullOrBlank()) ||
            // 名字完全没有扩展名、清单里也没记媒体信息的老条目（早先改名改掉了后缀）：
            // 字幕和图片不会有这么大，按体积兜底，否则这类条目永远上不了墙
            run {
                val ext = name.substringAfterLast('.', "")
                ext.isEmpty() && size >= 100L * 1024 * 1024
            }

    private suspend fun syncVault(manifests: List<ScannedFile>, complete: Boolean = true) {
        val vault = vaultStore() ?: run {
            PikoLog.w(TAG, "引用库：归档存储未就绪，跳过")
            return
        }
        if (manifests.isEmpty()) {
            // 一份清单都没遇到，多半是扫描根没覆盖归档目录，或这轮扫描没走到那层。
            // 不清空已有记录：宁可留着旧数据，也不要因为一次没扫到就让引用库整墙消失
            PikoLog.i(TAG, "引用库：本轮没扫到归档清单（完整走完=$complete），扫描根 $rootFolder")
            return
        }
        // 服务端回来的 parentId 不一定有值，扫描时记下的目录 ID 更可靠
        fun folderOf(item: ScannedFile) = item.folderId ?: item.file.parentId?.takeIf { it.isNotEmpty() }
        // 一个目录可能有历史上写下的好几份清单（旧版本、输掉的竞争），只有胜出的那份算数，
        // 挨个读会把已经移除的条目又翻出来。
        // 但「胜出」不能只认服务端 COMPLETE：刚保存完的清单还在 PENDING，本机明明写过、
        // 解析结果也缓存着，这时把本机可信 ID 传进去，否则那个目录的引用要等下次确认才上墙。
        val trustedIds = vault.trustedManifestIds()
        val withoutWinner = mutableListOf<String>()
        val winners = manifests.groupBy { folderOf(it) ?: "" }
            .mapNotNull { (folderId, group) ->
                if (folderId.isEmpty()) {
                    PikoLog.w(TAG, "引用库：${group.size} 份清单认不出所在目录，跳过")
                    return@mapNotNull null
                }
                val winner = VaultStore.winnerOf(group.map { it.file }, trustedIds)
                if (winner == null) withoutWinner += group.first().path
                winner?.let { it to folderId }
            }
        val skippedManifests = manifests.size - winners.size
        PikoLog.i(
            TAG,
            "引用库：扫到清单 ${manifests.size} 份，按目录取胜出 ${winners.size} 份" +
                // 输掉的清单多半是没写完的空壳，里面的条目这一轮就是拿不到，把目录写进日志便于对账
                if (skippedManifests > 0) {
                    val sample = withoutWinner.take(3).joinToString { it }
                    "（$skippedManifests 份未采用：$sample${if (withoutWinner.size > 3) " 等" else ""}）"
                } else {
                    ""
                },
        )
        // 一次读四份清单：每份都是一次下载，串行读上千个目录会很慢
        val entries = mutableListOf<Triple<VaultEntry, String, String>>()
        var failed = 0
        var notArchived = 0
        var notVideo = 0
        val notVideoSamples = mutableListOf<String>()
        for (batch in winners.chunked(4)) {
            // 每份清单各记各的统计，回到这里再汇总：并发协程里改外面的计数器不是好习惯
            val results = coroutineScope {
                batch.map { (manifest, folderId) ->
                    async {
                        val stat = intArrayOf(0, 0, 0) // 读取失败 / 已取回 / 非视频
                        val dropped = mutableListOf<String>()
                        val parsed = runCatching { vault.entriesIn(manifest) }
                            .onFailure {
                                stat[0] = 1
                                PikoLog.w(TAG, "引用库：读清单失败 ${manifest.name}", it)
                            }
                            .getOrDefault(emptyList())
                        val usable = parsed.mapNotNull { entry ->
                            when {
                                // 已取回的条目在网盘里有真实文件，扫描会收它，这里再来一份就重复了
                                !entry.isArchived -> { stat[1]++; null }
                                !entry.looksLikeVideo() -> {
                                    stat[2]++
                                    if (dropped.size < 3) dropped += entry.name
                                    null
                                }
                                else -> Triple(entry, folderId, manifest.name)
                            }
                        }
                        Triple(usable, stat, dropped)
                    }
                }.awaitAll()
            }
            for ((list, stat, dropped) in results) {
                entries += list
                failed += stat[0]
                notArchived += stat[1]
                notVideo += stat[2]
                notVideoSamples += dropped
            }
        }
        if (failed + notArchived + notVideo > 0) {
            PikoLog.i(
                TAG,
                "引用库：清单解析 ${entries.size} 条可用，丢弃 取回中 $notArchived / 非视频 $notVideo / 读取失败 $failed" +
                    // 被当非视频丢掉的留几个名字：以后有漏网的，看日志就知道是判定错还是真的不是视频
                    if (notVideoSamples.isNotEmpty()) "，非视频示例 ${notVideoSamples.take(5).joinToString()}" else "",
            )
        }
        val seen = HashSet<String>()
        val byCode = LinkedHashMap<String, MutableList<ScannedWorkFile>>()
        val dedupedSamples = mutableListOf<String>()
        var noCode = 0
        val noCodeSamples = mutableListOf<String>()
        for ((entry, folderId, _) in entries) {
            // 同一份内容被引用到多个目录只算一部。gcid 是内容哈希，缺了就按「同名同大小」
            // 退一步——不能只用 size：gcid 为空时 key 会退化成 ":123"，字节数碰巧相同的
            // 两部不同视频会被当成重复，后者整部从墙上消失。
            val dedupeKey = if (entry.gcid.isNotBlank()) {
                "${entry.gcid}:${entry.size}"
            } else {
                "${entry.name}:${entry.size}"
            }
            if (!seen.add(dedupeKey)) {
                if (dedupedSamples.size < 5) dedupedSamples += entry.name
                continue
            }
            val stem = entry.name.substringBeforeLast('.')
            if (stem.isBlank()) continue
            // 认不出番号时用文件名当 code：照样上墙，但用户按番号搜不到。改名把番号去掉的
            // 条目就落在这里，日志里留样例，省得以后再从头查
            val av = matchAv(stem, allowLanguageSuffix = true)
            if (av == null) {
                noCode++
                if (noCodeSamples.size < 5) noCodeSamples += entry.name
            }
            val code = av?.info?.code ?: stem
            byCode.getOrPut(code) { mutableListOf() } += ScannedWorkFile(
                fileId = entry.virtualId,
                name = entry.name,
                size = entry.size,
                folderId = folderId,
                part = null,
                gcid = entry.gcid.takeIf { it.isNotBlank() },
            )
        }
        val works = byCode.map { (code, files) -> ScannedWork(code, files.sortedBy { it.name }) }
        store.saveVaultWorks(works, complete = complete)
        val summary = buildString {
            append("引用库：条目 ${entries.size} 条去重后 ${seen.size} 条，写入 ${works.size} 部（完整走完=$complete）")
            // 番号认错时刮削会整部落空，日志里留几个实际写进去的 code 方便对照
            if (works.isNotEmpty()) append("，番号示例 ${works.take(3).joinToString { it.code }}")
            else if (entries.isNotEmpty()) append("，示例 ${entries.first().first.name}")
            // 被当重复丢掉的条目：同一内容引用到多处很常见，但也可能是哈希缺失时误判
            if (dedupedSamples.isNotEmpty()) append("，去重丢弃示例 ${dedupedSamples.joinToString()}")
            // 认不出番号的条目：按文件名上墙，搜番号搜不到，改名去掉番号的多半在这里
            if (noCode > 0) append("，无番号 $noCode 条（示例 ${noCodeSamples.joinToString()}）")
        }
        PikoLog.i(TAG, summary)
    }

    /**
     * 从海报墙移除一部引用作品：删归档清单里的条目，网盘里没有文件可删。
     *
     * 同一条目可能被引用到多个目录（列表上按 gcid 去重合成一部），所以按文件记录里的目录分组，
     * 每一处都抹掉，否则下次扫描它又会出现。
     */
    suspend fun removeVaultWork(code: String): Result<Unit> {
        val vault = vaultStore() ?: return Result.failure(IllegalStateException("归档清单未就绪"))
        val files = store.workDetail(code)?.files.orEmpty()
        val byFolder = files.mapNotNull { file ->
            val id = VaultEntry.entryIdOf(file.fileId) ?: return@mapNotNull null
            file.folderId to id
        }.groupBy({ it.first }, { it.second })
        if (byFolder.isEmpty()) return Result.failure(IllegalStateException("这部作品下没有引用条目"))
        for ((folderId, ids) in byFolder) {
            vault.update(folderId = folderId, edit = VaultEdits.remove(ids.toSet()))
                .exceptionOrNull()?.let { return Result.failure(it) }
        }
        store.removeWork(code)
        vaultCount = store.vaultWorkCount()
        refresh()
        return Result.success(Unit)
    }

    // ---------------------------------------------------------------- 补刮

    /**
     * 给还没刮到元数据（或封面为空）的作品逐个找刮削源。一部失败不打断整轮：计数后继续。
     * 触发时机：扫描完成后、进海报墙（启动/换号）时、用户更换刮削源后——失败的作品
     * 在这些时机自动重试，不用用户手动干预。
     *
     * 已经有一轮在跑时只记一笔，等它结束再补一轮：扫描结束后引用条目才异步入库，
     * 那一轮的待刮列表里没有它们，不补这一轮，引用作品要等到下次进海报墙才有标题与标签。
     */
    fun enrich(silent: Boolean = false) {
        val scraper = scraper
        if (scraper == null) return
        if (enriching) {
            enrichQueued = true
            return
        }
        enrichJob?.cancel()
        enrichJob = scope.launch {
            try {
                enriching = true
                enrichFailed = 0
                enrichDone = 0
                val pending = store.codesNeedingScrape()
                enrichTotal = pending.size
                // 没有待刮作品：静默返回，不打扰用户（启动与换源都会调到这里）
                if (pending.isEmpty()) return@launch
                // 先探一次源站：不通就别挨个刮了——八百部逐个超时要很久，且每一部都会被算成
                // 「没刮到」，最后只能笼统报一句不可达，分不清是源站不通还是这片子源站里没有
                val unreachable = scraper.probe()
                if (unreachable != null) {
                    PikoLog.w(TAG, "补刮前探测未通过：$unreachable，跳过这一轮（待刮 $enrichTotal 部）")
                    // 自动补刮（启动、换号、扫完）不弹提示：没人在等这个结果，之后还会再试
                    if (!silent) _messages.tryEmit("MetaTube 连不上：$unreachable")
                    return@launch
                }
                for (code in pending) {
                    val movie = runCatching { scraper.scrape(code) }.getOrNull()
                    if (movie == null) {
                        enrichFailed++
                    } else {
                        store.markScraped(
                            code = code,
                            title = movie.title,
                            coverUrl = movie.coverUrl,
                            releaseDate = movie.releaseDate,
                            durationMinutes = movie.durationMinutes,
                            summary = movie.summary,
                            studio = movie.studio,
                            series = movie.series,
                            provider = movie.provider,
                            mtProvider = movie.remoteProvider,
                            mtId = movie.remoteId,
                            previewVideoUrl = movie.previewVideoUrl,
                            previewImages = movie.previewImages,
                            actors = movie.actors,
                            tags = movie.tags,
                        )
                        enrichDone++
                    }
                    refresh()
                }
                // 源站已经探通了，剩下的失败就是「这部片子源站里没有」，不再说成不可达
                _messages.tryEmit(
                    "元数据补刮完成：新刮到 $enrichDone 部" + (if (enrichFailed > 0) "，$enrichFailed 部没找到" else "")
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                PikoLog.w(TAG, "补刮元数据失败", e)
                _messages.tryEmit("补刮失败：${e.message}")
            } finally {
                enriching = false
                refresh()
                // 这一轮跑的时候又有作品入库（典型是扫描刚补进来的引用条目）：接着再补一轮，
                // 不让它们等到下次进海报墙才有标题与标签
                if (enrichQueued) {
                    enrichQueued = false
                    enrich(silent = true)
                }
            }
        }
    }

    // ---------------------------------------------------------------- 单部刮削

    /**
     * 只刮一部（详情页顶栏的「刮削这部」）。成功返回 true；失败时提示原因，调用方据此决定要不要重读详情。
     * 与 [enrich] 落库走同一套字段，区别只是范围。
     */
    suspend fun scrapeOne(code: String): Boolean {
        val scraper = scraper ?: return false
        scrapingCode = code
        return try {
            val movie = runCatching { scraper.scrape(code) }.getOrNull()
            if (movie == null) {
                // 认不出番号时 scrape 根本不会发请求，这时候说「检查地址与令牌」是误导
                _messages.tryEmit(
                    if (matchAvFile(code) == null) {
                        "$code 认不出番号，先把文件名改成 ABC-123 这种写法"
                    } else {
                        "$code 没刮到，检查设置里的 MetaTube 地址与令牌"
                    },
                )
                false
            } else {
                store.markScraped(
                    code = code,
                    title = movie.title,
                    coverUrl = movie.coverUrl,
                    releaseDate = movie.releaseDate,
                    durationMinutes = movie.durationMinutes,
                    summary = movie.summary,
                    studio = movie.studio,
                    series = movie.series,
                    provider = movie.provider,
                    mtProvider = movie.remoteProvider,
                    mtId = movie.remoteId,
                    previewVideoUrl = movie.previewVideoUrl,
                    previewImages = movie.previewImages,
                    actors = movie.actors,
                    tags = movie.tags,
                )
                refresh()
                _messages.tryEmit("已刮削 $code")
                true
            }
        } finally {
            scrapingCode = null
        }
    }

    // ---------------------------------------------------------------- 列表与筛选
    fun selectFilter(filter: Filter, name: String? = null) {
        this.filter = filter
        filterName = name
        // 列表内容整个换了，停在上次的位置没有意义
        scrollIndex = 0
        scrollOffset = 0
        scope.launch { refresh() }
    }

    /**
     * 当前列表的样子：筛的谁、滚到哪。
     *
     * 从详情页点演员/标签会临时把筛选换成那一位，筛选页关掉后要能原样变回去，
     * 所以进去之前先存一份。
     */
    data class FilterSnapshot(
        val filter: Filter,
        val name: String?,
        val scrollIndex: Int,
        val scrollOffset: Int,
    )

    fun filterSnapshot(): FilterSnapshot = FilterSnapshot(filter, filterName, scrollIndex, scrollOffset)

    /**
     * 恢复 [filterSnapshot]：筛选与滚动位置一起回去。
     *
     * 先换列表再给位置：界面要按新列表的长度去滚，早给就会落在旧长度上。
     * 筛选本来就没变（回到的是同一位演员）时不发恢复信号，免得下次切筛选误用这个位置。
     */
    fun restoreFilter(snapshot: FilterSnapshot) {
        if (filter == snapshot.filter && filterName == snapshot.name) {
            scrollIndex = snapshot.scrollIndex
            scrollOffset = snapshot.scrollOffset
            return
        }
        filter = snapshot.filter
        filterName = snapshot.name
        scope.launch {
            refresh()
            pendingScrollRestore = snapshot.scrollIndex to snapshot.scrollOffset
        }
    }

    /**
     * 待恢复的滚动位置，界面滚过去之后取走。
     *
     * [scrollIndex] 是普通字段、写它不触发重组，界面没法"看到"恢复动作，所以另给一个
     * 状态量当信号：不为 null 就是要滚一次。
     */
    var pendingScrollRestore by mutableStateOf<Pair<Int, Int>?>(null)
        private set

    /** 取走待恢复的位置；没有时返回 null。 */
    fun takePendingScrollRestore(): Pair<Int, Int>? {
        val pending = pendingScrollRestore ?: return null
        pendingScrollRestore = null
        return pending
    }

    /**
     * 统计行里点「已刮削 / 未刮削」：已经筛着这一批了再点就回到全部，否则切过去。
     * 入口只有一行小字，做成开关比"再找一个地方点全部"顺手。
     */
    fun toggleScrapeFilter(target: Filter) {
        selectFilter(if (filter == target) Filter.ALL else target)
    }

    /** 搜索框输入：每敲一次重查一遍（数据量是几百条，直接查不卡）。 */
    // 不叫 setQuery：var query 的属性 setter 会生成同 JVM 签名的方法，撞名
    fun updateQuery(value: String) {
        query = value
        scope.launch { refresh() }
    }

    private suspend fun refresh() {
        loading = true
        val maxVaultBytes = vaultSizeLimitBytes()
        works = store.works(
            actor = filterName.takeIf { filter == Filter.ACTOR },
            tag = filterName.takeIf { filter == Filter.TAG },
            favoriteOnly = filter == Filter.FAVORITE,
            query = query,
            scraped = when (filter) {
                Filter.SCRAPED -> true
                Filter.UNSCRAPED -> false
                else -> null
            },
            // 只有顶部的引用库入口单独筛引用条目；其余筛选与「全部」一样两类都看
            vault = if (filter == Filter.VAULT) true else null,
            // 超出上限的引用条目不列出来：点了播不了，还占着一张卡的位置
            maxVaultFileBytes = maxVaultBytes,
        )
        actors = store.actors()
        tags = store.tags()
        // 统计行跟列表用同一套口径：藏起来的那批要从三个数里减掉，否则数字对不上
        val hidden = maxVaultBytes?.let {
            store.hiddenVaultWorkCount(it) to store.hiddenScrapedVaultWorkCount(it)
        } ?: (0L to 0L)
        hiddenBySize = hidden.first
        workCount = (store.workCount() - hidden.first).coerceAtLeast(0)
        scrapedCount = (store.scrapedWorkCount() - hidden.second).coerceAtLeast(0)
        vaultCount = (store.vaultWorkCount() - hidden.first).coerceAtLeast(0)
        titlePending = store.titleTranslationPendingCount()
        loading = false
    }

    fun refreshList() {
        scope.launch { refresh() }
    }

    // ---------------------------------------------------------------- AI 翻译

    /** 翻译模型配好了没有（三样都填了）。界面上没配就把入口置灰。 */
    suspend fun translationConfigured(): Boolean = translation?.isConfigured() == true

    /**
     * 把所有还没有中文标题的作品翻一遍。已翻好的不动（[store] 只返回待译的），
     * 中途可以停，停之前翻好的都已经落库。
     */
    fun translateTitles() {
        if (titleTranslating) return
        val gateway = translation
        if (gateway == null) {
            _messages.tryEmit("先在设置 → AI 翻译里填好接口、Key 与模型")
            return
        }
        titleJob = scope.launch {
            titleTranslating = true
            titleDone = 0
            titleTranslated = 0
            try {
                val translator = gateway.titleTranslator()
                if (translator == null) {
                    _messages.tryEmit("先在设置 → AI 翻译里填好接口、Key 与模型")
                    return@launch
                }
                val entries = store.titlesNeedingTranslation()
                titleTotal = entries.size
                if (entries.isEmpty()) {
                    _messages.tryEmit("所有作品都已有中文标题")
                    return@launch
                }
                val ok = translator.translateAll(
                    entries = entries,
                    onProgress = { progress ->
                        titleDone = progress.done
                        titleTranslated = progress.translated
                    },
                    // 每翻好一批就落库（一个事务）：断网或被杀进程时已翻的不白花钱，
                    // 又不会因为每条一次 fsync 把整体拖慢
                    onResults = { items -> store.setTitleZhBatch(items) },
                )
                refresh()
                _messages.tryEmit(
                    if (ok == 0) "一条都没翻成，检查翻译接口设置"
                    else "片名翻译完成：$ok/${entries.size} 部",
                )
            } catch (e: CancellationException) {
                refresh()
                throw e
            } catch (e: Throwable) {
                PikoLog.w(TAG, "批量翻译片名失败", e)
                _messages.tryEmit("片名翻译中断：${e.message ?: "未知错误"}")
            } finally {
                titleTranslating = false
                titleJob = null
            }
        }
    }

    /** 停掉批量翻译。已经翻好的都留在库里。 */
    fun cancelTitleTranslation() {
        titleJob?.cancel()
        titleJob = null
        titleTranslating = false
        _messages.tryEmit("已停止翻译，已翻好的已保存")
    }

    /** 只翻一部（详情页标题旁的翻译按钮）。成功返回 true。 */
    suspend fun translateOneTitle(code: String): Boolean {
        val translator = translation?.titleTranslator() ?: return false
        val detail = store.workDetail(code) ?: return false
        val source = detail.work.title?.trim().orEmpty()
        if (source.isEmpty()) return false
        val zh = translator.translateOne(source) ?: return false
        store.setTitleZh(code, zh)
        refresh()
        return true
    }

    /** 手动改标题。[text] 为空表示清掉译名、恢复显示原文标题。 */
    fun setTitleZh(code: String, text: String?) {
        scope.launch {
            store.setTitleZh(code, text)
            refresh()
            _messages.tryEmit(if (text.isNullOrBlank()) "已恢复原标题" else "标题已更新")
        }
    }

    // ---------------------------------------------------------------- 收藏

    /** 作品收藏开关（海报墙卡片、详情页与播放页共用）：切完立即刷新列表。 */
    fun toggleWorkFavorite(code: String) {
        scope.launch {
            val favorite = store.toggleWorkFavorite(code)
            _messages.tryEmit(if (favorite) "已收藏 $code" else "已取消收藏 $code")
            refresh()
        }
    }

    /** 演员收藏开关：列表刷新后收藏的演员置顶。 */
    fun toggleActorFavorite(name: String) {
        scope.launch {
            val favorite = store.toggleActorFavorite(name)
            _messages.tryEmit(if (favorite) "已收藏演员「$name」" else "已取消收藏演员「$name」")
            refresh()
        }
    }

    /** 标签收藏开关：同上。 */
    fun toggleTagFavorite(name: String) {
        scope.launch {
            val favorite = store.toggleTagFavorite(name)
            _messages.tryEmit(if (favorite) "已收藏标签「$name」" else "已取消收藏标签「$name」")
            refresh()
        }
    }

    private companion object {
        const val TAG = "PosterWall"
    }
}

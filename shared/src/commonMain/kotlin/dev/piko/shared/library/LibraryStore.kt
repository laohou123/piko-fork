package dev.piko.shared.library

import app.cash.sqldelight.db.SqlDriver
import dev.piko.library.LibraryQueries
import dev.piko.shared.data.VaultEntry
import dev.piko.shared.naming.av.matchAvFile
import io.github.nihildigit.pikpak.videoThumbnailUrlOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 每个账号一个数据库文件，由各平台实现：Android 用 AndroidSqliteDriver，桌面用 JdbcSqliteDriver。 */
interface LibraryDriverFactory {
    fun create(account: String): SqlDriver
}

/** 同步记录里的类别：译名、三种收藏，以及详情页手加的标签与女优。 */
object SyncKind {
    const val TITLE = "title"
    const val WORK = "work"
    const val ACTOR = "actor"
    const val TAG = "tag"

    /** 详情页手动加的标签。key 是「作品编号|标签名」，因为同一部作品可以有好几个。 */
    const val CUSTOM_TAG = "custom_tag"

    /** 详情页手动加的女优。key 同样是「作品编号|女优名」。 */
    const val CUSTOM_ACTOR = "custom_actor"
}

/**
 * 一条变更记录：谁（[key]）、什么时候（[at]，毫秒）、改成什么（译名在 [value]，收藏看 [on]）。
 * 同步到网盘时按 (kind, key) 比 [at]，谁后改谁赢。
 */
data class SyncMark(
    val kind: String,
    val key: String,
    val at: Long,
    val value: String?,
    val on: Boolean,
)

/** 海报墙索引进库时的一部作品：番号加它名下的视频文件（元数据还没刮）。 */
data class ScannedWork(
    val code: String,
    val files: List<ScannedWorkFile>,
)

data class ScannedWorkFile(
    val fileId: String,
    val name: String,
    val size: Long,
    val folderId: String,
    val part: String?,
    /** PikPak 的 gcid，用来在没刮到封面时拼一张缩略图。老库升级后为空，重扫一轮才填上。 */
    val gcid: String? = null,
)

/** 列表里的一行。 */
data class WorkRow(
    val code: String,
    /** 刮削来的原始标题（多为日文）。翻译与手改都不动它。 */
    val title: String?,
    /** 中文标题：AI 翻译或手动修改的结果。空表示还没译过。 */
    val titleZh: String? = null,
    val coverUrl: String?,
    val releaseDate: String?,
    /** 时长（分钟），刮到了才有。 */
    val durationMinutes: Int?,
    val scraped: Boolean,
    val fileCount: Int,
    val totalSize: Long,
    /** 海报卡左下角显示的女优名（有多个时取排序第一个），没有演员时为 null。 */
    val firstActor: String? = null,
) {
    /** 界面统一用这个：有译名显示译名，没有就退回原文。 */
    val displayTitle: String? get() = titleZh?.takeIf { it.isNotBlank() } ?: title
}

data class WorkDetail(
    val work: WorkRow,
    val files: List<ScannedWorkFile>,
    val actors: List<NamedFavorite>,
    val tags: List<NamedFavorite>,
    val studio: String?,
    val series: String?,
    val summary: String?,
    /** 详情页截图墙，第一张是封面；没有时为空表，界面不显示这一段。 */
    val images: List<String> = emptyList(),
    /** 预览片地址（几十秒的样片），详情页顶部自动播放；没有时顶部显示封面。 */
    val previewVideoUrl: String? = null,
)

/** 详情页里的一个演员或标签，带收藏标志（长按切换）。 */
data class NamedFavorite(
    val name: String,
    val favorite: Boolean,
    /** 用户在详情页手动加的标签：重新刮削不会冲掉，界面上可以删。 */
    val custom: Boolean = false,
)

data class NamedCount(
    val name: String,
    val count: Long,
    /** 收藏置顶：筛选列表里排在前面并带星标。 */
    val favorite: Boolean = false,
)

data class ScanStateRow(
    val rootFolderId: String?,
    val rootFolderName: String?,
    val lastScanAt: Long?,
    val workCount: Long,
    val scanning: Boolean,
)

/**
 * 海报墙的本地索引。按账号各一个 SQLite 文件（[LibraryDriverFactory]），换号后读写的是新账号的库；
 * 驱动开着不关：一个账号一份，切回去照常用。
 *
 * 写入口只两个：[saveScan]（整轮扫描后整库替换）与 [markScraped]（刮削到一部补一部）。
 * 读入口给状态 holder 投影列表与筛选用。
 */
class LibraryStore(
    private val driverFactory: LibraryDriverFactory,
    private val accountProvider: () -> String?,
) {
    private val lock = Mutex()
    private val drivers = mutableMapOf<String, SqlDriver>()
    private val queries = mutableMapOf<String, LibraryQueries>()

    /**
     * 本机的译名或收藏变了：同步类据此把改动推上去。
     * 合并缓冲为 1，连续收藏几个只算一次——同步那头本来也会等几秒再动手。
     */
    private val _changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val changes: SharedFlow<Unit> = _changes.asSharedFlow()

    private fun queriesOf(account: String): LibraryQueries = queries.getOrPut(account) {
        val driver = drivers.getOrPut(account) { driverFactory.create(account) }
        LibraryQueries(driver)
    }

    /** 没登录时没有库，所有操作整体跳过。 */
    private suspend fun <T> withQueries(block: (LibraryQueries) -> T): T? {
        val account = accountProvider() ?: return null
        val q = lock.withLock { queriesOf(account) }
        return withContext(Dispatchers.IO) { block(q) }
    }

    suspend fun scanState(): ScanStateRow? = withQueries { q ->
        q.selectScanState().executeAsOneOrNull()?.let {
            ScanStateRow(
                rootFolderId = it.root_folder_id,
                rootFolderName = it.root_folder_name,
                lastScanAt = it.last_scan_at,
                workCount = it.work_count,
                scanning = it.scanning == 1L,
            )
        }
    }

    /**
     * 整轮扫描的结果整库替换：先清空旧作品与文件，再写入这一轮的。刮削到的元数据随清空丢失，
     * 下一轮 enrichment 重新刮（作品没变就还在库里，[codesNeedingScrape] 只补没刮过的）。
     * 收藏不在 clears 之列：换一轮扫描不该丢用户标过的收藏。
     */
    /**
     * 一轮扫描的结果入库。
     *
     * [complete] 为 true 才删「这一轮没扫到的作品」——网盘里删了视频、重扫后海报墙会跟着少一部，
     * 靠的就是这一步。中途停止或提前结束（限流、出错）时传 false：只补新的、更新扫到的，
     * 一份都不删，否则半份扫描结果会把没扫到的作品全判成"已删除"。
     */
    suspend fun saveScan(
        rootFolderId: String?,
        rootFolderName: String?,
        works: List<ScannedWork>,
        complete: Boolean = true,
    ) = withQueries { q ->
        q.transactionWithResult {
            val codes = works.map { it.code }
            if (complete) {
                // 只有文件是这一轮的真实结果，整表重建；
                // 演员、标签、截图、标题、封面、译名都是刮削来的，重扫时一律不动。
                // 引用保存的条目不在网盘文件流里，它的记录与编号都不参与这一步，见 saveVaultWorks
                q.clearScanWorkFiles()
                // 差集分批删：一次 NOT IN 上千个番号会超过 Android SQLite 的 999 变量上限，
                // 抛异常后整个事务回滚，用户看到的就是"扫完了还是旧数量"
                val keep = codes.toHashSet()
                q.selectScanWorkCodes().executeAsList()
                    .filterNot { it in keep }
                    .chunked(DELETE_CHUNK)
                    .forEach { chunk -> q.deleteWorksIn(chunk) }
            }
            works.forEach { work ->
                q.insertWorkIfAbsent(work.code)
                // 没扫全时只重建这一部（它被这一轮看到了），其余作品的旧文件记录留着
                if (!complete) q.deleteWorkFiles(work.code)
                work.files.forEach { f ->
                    q.insertWorkFile(f.fileId, work.code, f.name, f.size, f.folderId, f.part, f.gcid)
                }
            }
            // 作品没了，它的演员/标签/截图/收藏记录才是孤儿；还在的作品的必须留着
            q.deleteOrphanActors()
            q.deleteOrphanTags()
            q.deleteOrphanImages()
            q.deleteOrphanFavoriteWorks()
            // 新设备先同步到了译名、后来才扫描：作品刚插进来，这里把记录里的译名补上
            q.backfillTitleZhFromMarks()
            val now = System.currentTimeMillis()
            // 用库里的真实条数：没扫全时它比 works.size 大
            q.setScanState(rootFolderId, rootFolderName, now, q.selectWorkCount().executeAsOne(), 0L)
        }
        Unit
    }

    suspend fun workCount(): Long = withQueries { q -> q.selectWorkCount().executeAsOne() } ?: 0L

    /** 已刮到元数据的作品数；与 [workCount] 的差就是还没刮到的（含认不出番号的）。 */
    suspend fun scrapedWorkCount(): Long = withQueries { q -> q.selectScrapedCount().executeAsOne() } ?: 0L

    /** 引用保存的作品数（网盘里没有原文件的那批）。 */
    suspend fun vaultWorkCount(): Long = withQueries { q -> q.selectVaultWorkCount().executeAsOne() } ?: 0L

    /** 因体积超过 [maxBytes] 被 [works] 藏起来的引用作品数。口径与列表一致：只看纯引用作品。 */
    suspend fun hiddenVaultWorkCount(maxBytes: Long): Long =
        withQueries { q -> q.countVaultWorksOverSize(maxBytes).executeAsOne() } ?: 0L

    /** 上一批里已刮到元数据的数量：统计行要减掉它，否则「已刮削」比列表里能看到的还多。 */
    suspend fun hiddenScrapedVaultWorkCount(maxBytes: Long): Long =
        withQueries { q -> q.countScrapedVaultWorksOverSize(maxBytes).executeAsOne() } ?: 0L

    /**
     * 引用保存的条目入库。
     *
     * 这些条目没有网盘文件，「这轮没扫到就删」那套判断对它们不成立：每解析完一遍清单整批对齐一次。
     * 已经在这儿的番号只重建文件清单，刮削结果、译名、标签、收藏都留着——否则每次扫描后引用库都要重刮一遍。
     *
     * 同番号已经被真实文件占着时**不跳过**：那多半是同一部片的另一个版本（正片与破解版、不同压制），
     * 引用条目作为第二个版本挂到同一部作品下面，详情页再让人选播哪个。列表上仍是一部，
     * 因为作品行只有一条，多出来的只是 work_files 里的引用条目。
     *
     * [complete] 为 false（扫描超时、被停止、目录列不全）时只增不删：那半份清单说明不了什么，
     * 拿它对齐会把没走到的归档目录里的作品当成"已移除"。
     */
    suspend fun saveVaultWorks(works: List<ScannedWork>, complete: Boolean = true) = withQueries { q ->
        q.transactionWithResult {
            val next = works.map { it.code }.toHashSet()
            if (complete) {
                // 这一轮清单里没有的引用作品：文件与作品一起删（收藏等孤儿记录最后统一清）
                q.selectVaultWorkCodes().executeAsList()
                    .filterNot { it in next }
                    .chunked(DELETE_CHUNK)
                    .forEach { chunk ->
                        q.deleteWorkFilesIn(chunk)
                        q.deleteWorksIn(chunk)
                    }
                // 引用文件整批重建：挂在扫描作品下的那部分也要跟上清单的增删，
                // 只删引用来源的记录，扫描到的真实文件不动
                q.clearVaultWorkFiles()
            }
            works.forEach { work ->
                q.insertVaultWorkIfAbsent(work.code)
                // 引用条目的文件清单每次重建：同一部可能有多个版本，以这份清单为准。
                // 只删引用来源的记录——同番号的扫描作品下面还挂着真实文件
                if (!complete) q.deleteVaultFilesForWork(work.code)
                work.files.forEach { f ->
                    q.insertWorkFile(f.fileId, work.code, f.name, f.size, f.folderId, f.part, f.gcid)
                }
            }
            q.deleteOrphanActors()
            q.deleteOrphanTags()
            q.deleteOrphanImages()
            q.deleteOrphanFavoriteWorks()
            q.backfillTitleZhFromMarks()
        }
        Unit
    }

    /** 扫描进行中/结束落库，进程被杀后下次进来也知道上一轮有没有扫完。 */
    suspend fun setScanning(scanning: Boolean) = withQueries { q ->
        val state = q.selectScanState().executeAsOneOrNull()
        q.setScanState(
            state?.root_folder_id,
            state?.root_folder_name,
            state?.last_scan_at,
            state?.work_count ?: 0L,
            if (scanning) 1L else 0L,
        )
        Unit
    }

    /**
     * 还没刮到元数据的番号（刮削失败的也在这里，下次补）。
     * 包含「刮到了页面但封面为空」的作品：源当时没解析出封面，或换源后要重试，
     * 下一轮 enrich 会把它们再刮一遍，封面不会永远空着。
     */
    suspend fun codesNeedingScrape(): List<String> = withQueries { q ->
        q.codesNeedingScrape().executeAsList()
    }.orEmpty().filter { matchAvFile(it) != null }

    suspend fun markScraped(
        code: String,
        title: String?,
        coverUrl: String?,
        releaseDate: String?,
        durationMinutes: Int?,
        summary: String?,
        studio: String?,
        series: String?,
        provider: String,
        mtProvider: String?,
        mtId: String?,
        previewVideoUrl: String?,
        previewImages: List<String>,
        actors: List<String>,
        tags: List<String>,
    ) = withQueries { q ->
        q.transactionWithResult {
            q.markWorkScraped(
                title, coverUrl, releaseDate, durationMinutes?.toLong(), summary, studio, series,
                provider, mtProvider, mtId, previewVideoUrl, System.currentTimeMillis(), code,
            )
            q.deleteScrapedActorsFor(code)
            q.deleteScrapedTagsFor(code)
            q.deleteWorkImagesFor(code)
            actors.forEach { q.insertWorkActor(code, it) }
            tags.forEach { q.insertWorkTag(code, it) }
            // position 就是展示顺序：0 是封面，其后是片段截图
            previewImages.forEachIndexed { index, url -> q.insertWorkImage(code, url, index.toLong()) }
        }
        Unit
    }

    /** 手动换封面：只改 cover_url，不动 scraped_at 与其它元数据。 */
    suspend fun setWorkCover(code: String, coverUrl: String) = withQueries { q ->
        q.updateWorkCover(coverUrl, code)
    }

    suspend fun works(
        actor: String?,
        tag: String?,
        favoriteOnly: Boolean = false,
        /** 搜索词：番号、标题、演员、标签任一处包含就留下；空白表示不过滤。 */
        query: String? = null,
        /** true 只留已刮到元数据的，false 只留没刮到的，null 不按刮削状态过滤。 */
        scraped: Boolean? = null,
        /**
         * true 只看引用保存的条目，false 只看扫描到的真实文件，null（默认）两者都看。
         * 「全部」与按演员/标签/收藏/刮削状态的筛选都包含引用条目，只有顶部的引用库入口
         * 单独筛它们；两类作品同在一张表里，靠 origin 区分。
         */
        vault: Boolean? = null,
        /**
         * 引用条目最大体积上限（字节），null 表示不过滤。按作品里最大的那一个引用文件算，
         * 超过就不列出来——播放它要在云端临时放下整个文件，账号装不下只会白点一次。
         * 同番号另有真实文件的作品不受影响：真实版本照样能播。
         */
        maxVaultFileBytes: Long? = null,
    ): List<WorkRow> = withQueries { q ->
        val counts = q.selectFileCounts().executeAsList().associate { it.work_code to (it.count to it.total) }
        // 卡片左下角的女优名：一次批量取出，不逐行查
        val actors = q.selectFirstActors().executeAsList().associate { it.work_code to it.actor }
        // 来源过滤在内存里做：四条列表查询结构不同，为它各写一份带 origin 的版本不划算
        val vaultCodes = q.selectVaultWorkCodes().executeAsList().toSet()
        // 体积过滤同样在内存里做，只在这项功能打开时多查两张小表
        val scanCodes = if (maxVaultFileBytes != null) q.selectScanWorkCodes().executeAsList().toSet() else emptySet()
        val vaultMaxSizes = if (maxVaultFileBytes != null) {
            q.selectVaultMaxSizes().executeAsList().associate { it.work_code to (it.max_size ?: 0L) }
        } else {
            emptyMap()
        }
        // 引用条目还没刮到封面时，用清单里的 gcid 拼一张缩略图顶上：整墙空白卡片等于没有入口。
        // 「全部」里也混着引用条目，只要不是「只看扫描到的」，这张表就得备好
        val vaultCovers = if (vault != false) {
            q.selectVaultFiles().executeAsList()
                .groupBy({ it.work_code }, { it.file_id })
                .mapNotNull { (code, ids) ->
                    val gcid = ids.asSequence()
                        .mapNotNull { VaultEntry.resolvedFileOf(it)?.gcid?.takeIf(String::isNotBlank) }
                        .firstOrNull() ?: return@mapNotNull null
                    code to videoThumbnailUrlOf(gcid)
                }.toMap()
        } else {
            emptyMap()
        }
        // 网盘里的真实文件同理：刮不到封面（源站没这个番号、或图片地址失效）时，
        // 用扫描时存下的 gcid 拼一张 PikPak 缩略图，别整张白卡。
        // 老库升级后 gcid 为空，需要重扫一轮才填上；填上之前照旧显示占位。
        val gcidCovers = q.selectGcidCovers().executeAsList()
            .groupBy({ it.work_code }, { it.gcid.orEmpty() })
            .mapNotNull { (code, gcids) ->
                gcids.firstOrNull { it.isNotBlank() }?.let { code to videoThumbnailUrlOf(it) }
            }.toMap()
        // 搜索先用一条 UNION 查出候选番号，再在内存里过滤（数据量是几百条，比逐个 LIKE 简单）
        val matched = query?.trim()?.takeIf { it.isNotEmpty() }?.let { text ->
            q.searchCodes("%$text%").executeAsList().toSet()
        }
        fun List<WorkRow>.applyQuery(): List<WorkRow> =
            if (matched == null) this else filter { it.code in matched }
        fun List<WorkRow>.applyOrigin(): List<WorkRow> =
            if (vault == null) this else filter { (it.code in vaultCodes) == vault }
        fun List<WorkRow>.applySizeLimit(): List<WorkRow> =
            if (maxVaultFileBytes == null) {
                this
            } else {
                filter { row ->
                    row.code in scanCodes || (vaultMaxSizes[row.code] ?: 0L) <= maxVaultFileBytes
                }
            }
        // 四个查询各生成一个同构不同名的数据类，公共类型是 Any；逐个映射，不靠 when 推断
        when {
            favoriteOnly -> q.selectFavoriteWorks().executeAsList()
                .map { it.toRow(counts, actors) }
            actor != null -> q.selectWorksByActor(actor).executeAsList()
                .map { it.toRow(counts, actors) }
            tag != null -> q.selectWorksByTag(tag).executeAsList()
                .map { it.toRow(counts, actors) }
            else -> q.selectAllWorks().executeAsList()
                .map { it.toRow(counts, actors) }
        }.applyOrigin().applySizeLimit().applyQuery().let { rows ->
            val covered = rows.map { row ->
                if (!row.coverUrl.isNullOrBlank()) {
                    row
                } else {
                    // 引用条目的清单 gcid 更准，优先用它
                    row.copy(coverUrl = vaultCovers[row.code] ?: gcidCovers[row.code])
                }
            }
            // 刮削状态在内存里过滤：它本来就是从 scraped_at 推出来的一个布尔，
            // 为它再写两条同构 SQL 不值当，几百条的量也不差这一步
            if (scraped == null) covered else covered.filter { it.scraped == scraped }
        }
    }.orEmpty()

    /** 列表查询的同构投影：五个字段一张表里取，文件数与总体积走 selectFileCounts，女优名走 selectFirstActors。 */
    private fun dev.piko.library.SelectAllWorks.toRow(
        counts: Map<String, Pair<Long, Long?>>,
        actors: Map<String, String?>,
    ): WorkRow = WorkRow(
        code = code, title = title, titleZh = title_zh, coverUrl = cover_url,
        releaseDate = release_date,
        durationMinutes = duration?.toInt(), scraped = scraped_at > 0L,
        fileCount = fileCountOf(counts, code), totalSize = totalSizeOf(counts, code),
        firstActor = actors[code],
    )

    private fun dev.piko.library.SelectFavoriteWorks.toRow(
        counts: Map<String, Pair<Long, Long?>>,
        actors: Map<String, String?>,
    ): WorkRow = WorkRow(
        code = code, title = title, titleZh = title_zh, coverUrl = cover_url,
        releaseDate = release_date,
        durationMinutes = duration?.toInt(), scraped = scraped_at > 0L,
        fileCount = fileCountOf(counts, code), totalSize = totalSizeOf(counts, code),
        firstActor = actors[code],
    )

    private fun dev.piko.library.SelectWorksByActor.toRow(
        counts: Map<String, Pair<Long, Long?>>,
        actors: Map<String, String?>,
    ): WorkRow = WorkRow(
        code = code, title = title, titleZh = title_zh, coverUrl = cover_url,
        releaseDate = release_date,
        durationMinutes = duration?.toInt(), scraped = scraped_at > 0L,
        fileCount = fileCountOf(counts, code), totalSize = totalSizeOf(counts, code),
        firstActor = actors[code],
    )

    private fun dev.piko.library.SelectWorksByTag.toRow(
        counts: Map<String, Pair<Long, Long?>>,
        actors: Map<String, String?>,
    ): WorkRow = WorkRow(
        code = code, title = title, titleZh = title_zh, coverUrl = cover_url,
        releaseDate = release_date,
        durationMinutes = duration?.toInt(), scraped = scraped_at > 0L,
        fileCount = fileCountOf(counts, code), totalSize = totalSizeOf(counts, code),
        firstActor = actors[code],
    )

    /** 分批删除时每批的番号个数：远低于 SQLite 的 999 变量上限，留足余量。 */
    private companion object {
        const val DELETE_CHUNK = 400
    }

    private fun fileCountOf(counts: Map<String, Pair<Long, Long?>>, code: String): Int =
        counts[code]?.first?.toInt() ?: 0

    private fun totalSizeOf(counts: Map<String, Pair<Long, Long?>>, code: String): Long =
        counts[code]?.second ?: 0L

    suspend fun workDetail(code: String): WorkDetail? = withQueries { q ->
        val w = q.selectWork(code).executeAsOneOrNull() ?: return@withQueries null
        val files = q.selectFilesForWork(code).executeAsList().map {
            ScannedWorkFile(it.file_id, it.name, it.size, it.folder_id, it.part, it.gcid)
        }
        val counts = q.selectFileCounts().executeAsList().firstOrNull { it.work_code == code }
        WorkDetail(
            work = WorkRow(
                code = w.code,
                title = w.title,
                titleZh = w.title_zh,
                // 没刮到封面时退回 gcid 缩略图：真实文件用扫描时存下的，引用条目用清单里的
                coverUrl = w.cover_url?.takeIf { it.isNotBlank() } ?: files.asSequence()
                    .mapNotNull { f ->
                        f.gcid?.takeIf(String::isNotBlank)
                            ?: VaultEntry.resolvedFileOf(f.fileId)?.gcid?.takeIf(String::isNotBlank)
                    }
                    .firstOrNull()?.let(::videoThumbnailUrlOf),
                releaseDate = w.release_date,
                durationMinutes = w.duration?.toInt(),
                scraped = w.scraped_at > 0L,
                fileCount = counts?.count?.toInt() ?: files.size,
                totalSize = counts?.total ?: files.sumOf { it.size },
            ),
            files = files,
            actors = q.selectActorsForWork(code).executeAsList().map {
                NamedFavorite(it.name, it.favorite == 1L, it.custom == 1L)
            },
            tags = q.selectTagsForWork(code).executeAsList().map { NamedFavorite(it.name, it.favorite == 1L, it.custom == 1L) },
            studio = w.studio,
            series = w.series,
            summary = w.summary,
            images = q.selectImagesForWork(code).executeAsList(),
            previewVideoUrl = w.preview_video_url,
        )
    }

    /**
     * 随机关键帧用：库里的全部文件。
     *
     * 一次全表查询再在内存里过滤，比按作品逐个查快得多，也不用先拿作品清单；
     * 几千条记录读一遍是毫秒级，随机点一次的开销比发一次网络请求还小。
     */
    suspend fun allFiles(): List<ScannedWorkFile> = withQueries { q ->
        q.selectAllFiles().executeAsList()
            .map { ScannedWorkFile(it.file_id, it.name, it.size, it.folder_id, it.part, it.gcid) }
    }.orEmpty()

    /**
     * 网盘里删掉了整部作品：索引连同文件清单、演员、标签、截图、收藏一起清掉。
     * 不清的话海报墙上会留一张点进去没有文件的空壳，点播放只会报错。
     *
     * 只动本机索引，不碰网盘——删除请求由调用方（详情页）先发出去，成功了才来这里收尾。
     */
    suspend fun removeWork(code: String) = withQueries { q ->
        q.transaction {
            q.deleteWorkFiles(code)
            q.deleteWorkActorsFor(code)
            q.deleteWorkTagsFor(code)
            q.deleteWorkImagesFor(code)
            q.deleteWork(code)
            q.deleteFavoriteWork(code)
        }
        // 作品数跟着减：扫描页那一行显示的是库里的真实条数，不跟着改就多算一部
        q.selectScanState().executeAsOneOrNull()?.let { state ->
            q.setScanState(
                state.root_folder_id,
                state.root_folder_name,
                state.last_scan_at,
                q.selectWorkCount().executeAsOne(),
                state.scanning,
            )
        }
        Unit
    }.also { _changes.tryEmit(Unit) }

    // ---------------------------------------------------------------- 标题翻译

    /** 写入中文标题；[titleZh] 传空串表示清掉译名、恢复显示原文。 */
    suspend fun setTitleZh(code: String, titleZh: String?) = withQueries { q ->
        val trimmed = titleZh?.trim()?.takeIf { it.isNotEmpty() }
        val now = System.currentTimeMillis()
        q.setWorkTitleZh(trimmed, code)
        // 清空也记一条：别的设备拉到之后会把那边的译名一起清掉，而不是又被补回来
        q.upsertSyncMark(SyncKind.TITLE, code, now, trimmed, if (trimmed != null) 1 else 0)
        Unit
    }.also { _changes.tryEmit(Unit) }

    /**
     * 一次事务写入多条译名。批量翻片名时每条开一次事务太慢——
     * 800 部就是 800 次 fsync，比网络请求还费时间。
     */
    suspend fun setTitleZhBatch(items: List<Pair<String, String>>) = withQueries { q ->
        if (items.isNotEmpty()) {
            val now = System.currentTimeMillis()
            q.transaction {
                items.forEach { (code, titleZh) ->
                    val trimmed = titleZh.trim().takeIf { it.isNotEmpty() }
                    q.setWorkTitleZh(trimmed, code)
                    q.upsertSyncMark(SyncKind.TITLE, code, now, trimmed, if (trimmed != null) 1 else 0)
                }
            }
        }
        Unit
    }.also { _changes.tryEmit(Unit) }

    // ---------------------------------------------------------------- 同步记录

    /**
     * 导出全部变更记录，供同步到网盘。
     *
     * 升级前就有的译名与收藏没有记录：先补一条时刻 0 的（最旧）。这样它们能被别的设备拉走，
     * 又不会盖掉别的设备上更新的改动——否则老库一同步就把另一台调好的名字全部顶掉。
     */
    suspend fun exportSyncMarks(): List<SyncMark> = withQueries { q ->
        q.transaction {
            q.selectTitleTranslations().executeAsList().forEach { row ->
                row.title_zh?.let { q.insertSyncMarkIfAbsent(SyncKind.TITLE, row.code, 0L, it, 1L) }
            }
            q.selectFavoriteWorkCodes().executeAsList().forEach {
                q.insertSyncMarkIfAbsent(SyncKind.WORK, it, 0L, null, 1L)
            }
            q.selectFavoriteActorNames().executeAsList().forEach {
                q.insertSyncMarkIfAbsent(SyncKind.ACTOR, it, 0L, null, 1L)
            }
            q.selectFavoriteTagNames().executeAsList().forEach {
                q.insertSyncMarkIfAbsent(SyncKind.TAG, it, 0L, null, 1L)
            }
            q.selectCustomTags().executeAsList().forEach {
                q.insertSyncMarkIfAbsent(SyncKind.CUSTOM_TAG, customKey(it.work_code, it.tag_name), 0L, it.tag_name, 1L)
            }
            q.selectCustomActors().executeAsList().forEach {
                q.insertSyncMarkIfAbsent(SyncKind.CUSTOM_ACTOR, customKey(it.work_code, it.actor_name), 0L, it.actor_name, 1L)
            }
        }
        q.selectSyncMarks().executeAsList().map {
            SyncMark(it.kind, it.key, it.at, it.title_value, it.on_flag != 0L)
        }
    }.orEmpty()

    /**
     * 把别的设备的变更记录并进来：同一条记录远端时刻更大才动本机，谁后改谁赢。
     * 返回实际应用了几条，界面据此决定要不要重读列表。
     */
    suspend fun applySyncMarks(remote: List<SyncMark>): Int = withQueries { q ->
        if (remote.isEmpty()) return@withQueries 0
        val local = q.selectSyncMarks().executeAsList().associateBy { it.kind to it.key }
        // 收藏时间：没有时刻的（升级前的老数据）按现在算，免得排到 1970 年去
        fun stampOf(at: Long): Long = if (at > 0) at else System.currentTimeMillis()
        var applied = 0
        q.transaction {
            for (mark in remote) {
                val current = local[mark.kind to mark.key]
                if (current != null && current.at > mark.at) continue
                when (mark.kind) {
                    SyncKind.TITLE -> q.applySyncTitleZh(mark.value?.trim()?.takeIf { it.isNotEmpty() }, mark.key)
                    SyncKind.WORK ->
                        if (mark.on) q.insertFavoriteWork(mark.key, stampOf(mark.at)) else q.deleteFavoriteWork(mark.key)
                    SyncKind.ACTOR ->
                        if (mark.on) q.insertFavoriteActor(mark.key, stampOf(mark.at)) else q.deleteFavoriteActor(mark.key)
                    SyncKind.TAG ->
                        if (mark.on) q.insertFavoriteTag(mark.key, stampOf(mark.at)) else q.deleteFavoriteTag(mark.key)
                    SyncKind.CUSTOM_TAG -> {
                        val (workCode, tagName) = splitCustomTagKey(mark.key) ?: continue
                        if (mark.on) q.insertCustomTag(workCode, mark.value?.takeIf { it.isNotBlank() } ?: tagName)
                        else q.deleteWorkTag(workCode, mark.value?.takeIf { it.isNotBlank() } ?: tagName)
                    }
                    SyncKind.CUSTOM_ACTOR -> {
                        val (workCode, actorName) = splitCustomTagKey(mark.key) ?: continue
                        if (mark.on) q.insertCustomActor(workCode, mark.value?.takeIf { it.isNotBlank() } ?: actorName)
                        else q.deleteWorkActor(workCode, mark.value?.takeIf { it.isNotBlank() } ?: actorName)
                    }
                    else -> continue
                }
                q.upsertSyncMark(mark.kind, mark.key, mark.at, mark.value, if (mark.on) 1 else 0)
                applied++
            }
        }
        applied
    } ?: 0

    suspend fun titleTranslations(): Map<String, String> = withQueries { q ->
        q.selectTitleTranslations().executeAsList().mapNotNull { row ->
            row.title_zh?.trim()?.takeIf { it.isNotEmpty() }?.let { row.code to it }
        }.toMap()
    }.orEmpty()

    /** 还缺译名的作品数（有原文、没译名）。 */
    suspend fun titleTranslationPendingCount(): Long = withQueries { q ->
        q.selectCodesNeedingTitleTranslation().executeAsList().size.toLong()
    } ?: 0L

    /** 待译清单：番号 → 原文标题。批量翻译时一次取走，省得逐条查库。 */
    suspend fun titlesNeedingTranslation(): List<Pair<String, String>> = withQueries { q ->
        q.selectTitlePairs().executeAsList().mapNotNull { row ->
            val title = row.title?.trim().orEmpty()
            if (title.isEmpty()) null else row.code to title
        }
    }.orEmpty()

    suspend fun actors(): List<NamedCount> = withQueries { q ->
        q.selectActors().executeAsList().map { NamedCount(it.name, it.count, it.favorite == 1L) }
    }.orEmpty()

    suspend fun tags(): List<NamedCount> = withQueries { q ->
        q.selectTags().executeAsList().map { NamedCount(it.name, it.count, it.favorite == 1L) }
    }.orEmpty()

    // ---------------------------------------------------------------- 自定义标签

    /**
     * 详情页手动给这部作品加一个标签。标成自定义：重新刮削重写标签时不会把它删掉。
     * 与刮削标签同名时就直接是那个标签（保留自定义标记）。
     */
    suspend fun addCustomTag(code: String, name: String) = withQueries { q ->
        name.trim().takeIf { it.isNotEmpty() }?.let { tag ->
            q.insertCustomTag(code, tag)
            q.upsertSyncMark(SyncKind.CUSTOM_TAG, customKey(code, tag), System.currentTimeMillis(), tag, 1)
        }
        Unit
    }?.also { _changes.tryEmit(Unit) }

    /** 加标签的候选：以前用过的自定义标签，点一下就能加，不用再敲一遍。 */
    suspend fun customTagCandidates(): List<String> = withQueries { q ->
        q.selectCustomTagNames().executeAsList()
    }.orEmpty()

    /** 删掉这部作品上的某个标签（刮削来的也能删，下次刮削才会回来）。 */
    suspend fun removeTag(code: String, name: String) = withQueries { q ->
        q.deleteWorkTag(code, name)
        // 删也算一次改动：别的设备拉到之后一起删掉，不会被补回来
        q.upsertSyncMark(SyncKind.CUSTOM_TAG, customKey(code, name), System.currentTimeMillis(), name, 0)
        Unit
    }?.also { _changes.tryEmit(Unit) }

    private fun customKey(code: String, name: String): String = "$code|$name"

    // ---------------------------------------------------------------- 自定义女优

    /**
     * 详情页手动给这部作品补一个女优。标成自定义：重新刮削重写演员时不会把它删掉。
     * 与刮削来的同名时就是同一个名字（保留自定义标记）。
     */
    suspend fun addCustomActor(code: String, name: String) = withQueries { q ->
        name.trim().takeIf { it.isNotEmpty() }?.let { actor ->
            q.insertCustomActor(code, actor)
            q.upsertSyncMark(SyncKind.CUSTOM_ACTOR, customKey(code, actor), System.currentTimeMillis(), actor, 1)
        }
        Unit
    }?.also { _changes.tryEmit(Unit) }

    /** 删掉这部作品上的某个女优（刮削来的也能删，下次刮削才会回来）。 */
    suspend fun removeActor(code: String, name: String) = withQueries { q ->
        q.deleteWorkActor(code, name)
        // 删也算一次改动：别的设备拉到之后一起删掉，不会被补回来
        q.upsertSyncMark(SyncKind.CUSTOM_ACTOR, customKey(code, name), System.currentTimeMillis(), name, 0)
        Unit
    }?.also { _changes.tryEmit(Unit) }

    /** 拆「作品编号|标签名（或女优名）」；名字里带竖线时按第一个竖线切，后面的都算名字。 */
    private fun splitCustomTagKey(key: String): Pair<String, String>? {
        val i = key.indexOf('|')
        if (i <= 0 || i == key.length - 1) return null
        return key.substring(0, i) to key.substring(i + 1)
    }

    // ---------------------------------------------------------------- 收藏

    /** 作品收藏：返回收藏后的新状态（true = 已收藏）。 */
    suspend fun toggleWorkFavorite(code: String): Boolean = withQueries { q ->
        val exists = q.selectFavoriteWorkCodes().executeAsList().any { it == code }
        val now = System.currentTimeMillis()
        if (exists) q.deleteFavoriteWork(code) else q.insertFavoriteWork(code, now)
        // 记下这次改动，同步时按时刻跟别的设备比
        q.upsertSyncMark(SyncKind.WORK, code, now, null, if (exists) 0 else 1)
        !exists
    }?.also { _changes.tryEmit(Unit) } ?: false

    suspend fun isWorkFavorite(code: String): Boolean = withQueries { q ->
        q.selectFavoriteWorkCodes().executeAsList().any { it == code }
    } ?: false

    /** 演员收藏：返回收藏后的新状态。 */
    suspend fun toggleActorFavorite(name: String): Boolean = withQueries { q ->
        val exists = q.selectFavoriteActorNames().executeAsList().any { it == name }
        val now = System.currentTimeMillis()
        if (exists) q.deleteFavoriteActor(name) else q.insertFavoriteActor(name, now)
        q.upsertSyncMark(SyncKind.ACTOR, name, now, null, if (exists) 0 else 1)
        !exists
    }?.also { _changes.tryEmit(Unit) } ?: false

    /** 标签收藏：返回收藏后的新状态。 */
    suspend fun toggleTagFavorite(name: String): Boolean = withQueries { q ->
        val exists = q.selectFavoriteTagNames().executeAsList().any { it == name }
        val now = System.currentTimeMillis()
        if (exists) q.deleteFavoriteTag(name) else q.insertFavoriteTag(name, now)
        q.upsertSyncMark(SyncKind.TAG, name, now, null, if (exists) 0 else 1)
        !exists
    }?.also { _changes.tryEmit(Unit) } ?: false

    // ---------------------------------------------------------------- 元数据备份

    /**
     * 导出一份完整快照，给「备份元数据」按钮用。
     *
     * 只带刮到过元数据的作品：`scraped_at = 0` 的是刚扫到、还没刮的空壳，备份它没有意义，
     * 恢复回来也照样要重刮。译名与自定义项不在这份里（见 [MetadataBackup] 的说明）。
     */
    suspend fun exportMetadataBackup(createdAt: Long, appVersion: String = ""): MetadataBackup? = withQueries { q ->
        val images = q.selectAllImageRows().executeAsList().groupBy({ it.work_code }, { it.url })
        val actors = q.selectScrapedActorRows().executeAsList().groupBy({ it.work_code }, { it.actor_name })
        val tags = q.selectScrapedTagRows().executeAsList().groupBy({ it.work_code }, { it.tag_name })
        MetadataBackup(
            createdAt = createdAt,
            appVersion = appVersion,
            works = q.selectAllWorkRows().executeAsList()
                .filter { it.scraped_at > 0 }
                .map { row ->
                    MetadataWork(
                        code = row.code,
                        title = row.title,
                        coverUrl = row.cover_url,
                        releaseDate = row.release_date,
                        duration = row.duration?.toInt(),
                        summary = row.summary,
                        studio = row.studio,
                        series = row.series,
                        provider = row.provider,
                        mtProvider = row.mt_provider,
                        mtId = row.mt_id,
                        previewVideoUrl = row.preview_video_url,
                        scrapedAt = row.scraped_at,
                        origin = row.origin,
                        images = images[row.code].orEmpty(),
                        actors = actors[row.code].orEmpty(),
                        tags = tags[row.code].orEmpty(),
                    )
                },
        )
    }

    /**
     * 把快照并进本机。逐部比 `scraped_at`：本机不早于备份的就跳过，不拿旧的把新刮的盖回去；
     * 本机没有的直接插入，只有空壳的（`scraped_at = 0`）也会被补全。
     *
     * 演员、标签、截图随元数据一起替换，但只清 `custom = 0` 的那些——详情页手加的留着。
     * 译名、收藏一行不动：它们归 `library-` 增量同步管，这里改会和那边打架。
     */
    suspend fun restoreMetadataBackup(backup: MetadataBackup): MetadataRestoreResult? = withQueries { q ->
        val local = q.selectAllWorkRows().executeAsList().associateBy { it.code }
        var restored = 0
        var skipped = 0
        q.transaction {
            backup.works.forEach { work ->
                val existing = local[work.code]
                if (existing != null && existing.scraped_at >= work.scrapedAt) {
                    skipped++
                    return@forEach
                }
                // 插入与更新都只管元数据列，两条语句都不碰 title_zh
                if (existing == null) {
                    q.insertRestoredWork(
                        work.code, work.title, work.coverUrl, work.releaseDate, work.duration?.toLong(),
                        work.summary, work.studio, work.series, work.provider, work.mtProvider,
                        work.mtId, work.previewVideoUrl, work.scrapedAt, work.origin,
                    )
                } else {
                    q.updateRestoredWork(
                        work.title, work.coverUrl, work.releaseDate, work.duration?.toLong(),
                        work.summary, work.studio, work.series, work.provider, work.mtProvider,
                        work.mtId, work.previewVideoUrl, work.scrapedAt, work.origin, work.code,
                    )
                }
                q.deleteScrapedActorsFor(work.code)
                q.deleteScrapedTagsFor(work.code)
                q.deleteWorkImagesFor(work.code)
                work.actors.forEach { q.insertWorkActor(work.code, it) }
                work.tags.forEach { q.insertWorkTag(work.code, it) }
                work.images.forEachIndexed { index, url -> q.insertWorkImage(work.code, url, index.toLong()) }
                restored++
            }
        }
        MetadataRestoreResult(restored = restored, skipped = skipped, total = backup.works.size)
    }

    // ---------------------------------------------------------------- 兼容修补

    /**
     * MetaTube 地址变了（换域名、换端口、http→https）：库里存的是拼好的图片与预览片
     * 完整地址，按旧 base 统一替换成新的，**不用重新刮削**。
     *
     * 旧 base 从库里任意一条封面地址反推（取 scheme://host:port），不额外存配置。
     */
    suspend fun rebuildMetaTubeBase(newBase: String) = withQueries { q ->
        val target = originOf(newBase)
        if (target.isEmpty()) return@withQueries Unit
        val sample = q.selectSampleCoverUrl().executeAsOneOrNull() ?: return@withQueries Unit
        val current = originOf(sample)
        if (current.isEmpty() || current == target) return@withQueries Unit
        q.transaction {
            q.rebuildCoverUrls(current, target)
            q.rebuildImageUrls(current, target)
            q.rebuildPreviewVideoUrls(current, target)
        }
        Unit
    }

    private fun originOf(url: String): String {
        val trimmed = url.trim()
        val scheme = when {
            trimmed.startsWith("https://", ignoreCase = true) -> "https"
            trimmed.startsWith("http://", ignoreCase = true) -> "http"
            else -> return ""
        }
        val host = trimmed.substringAfter("://").substringBefore('/')
        return if (host.isEmpty()) "" else "$scheme://$host"
    }
}

/**
 * 账号名净化成数据库文件名：账号是邮箱，@ 与点、以及各家账号名里的其他字符都不进文件名。
 * 两端（Android 的数据库目录、桌面的数据根目录）各自建库时调用，共用同一个规则，
 * 换账号时对得上。公开是给两端入口用的，业务代码不需要它。
 */
fun sanitizeAccount(account: String): String =
    account.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }
        .joinToString("")
        .take(64)
        .ifEmpty { "default" }

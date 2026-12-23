package dev.piko.shared.media.player

import dev.piko.data.auth.PikoUserPreferences
import dev.piko.shared.log.PikoLog
import kotlin.math.abs
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 播放器里手动打的一个「关键帧」：本质是书签 + 一张缩略图，不改动视频文件本身。
 *
 * 按文件标识存（主键 fileId，gcid 作别名），改名、移动目录、归档都不丢；
 * 同一部片子在播放页和详情页看到的是同一份。
 */
@Serializable
data class KeyframeMark(
    val id: String,
    val positionMillis: Long,
    val createdAtMillis: Long,
    /** 是否已经抓到画面截图。抓帧失败时先记时间点，面板里退回雪碧图或时间码占位。 */
    val hasImage: Boolean = false,
)

/**
 * 关键帧标记的存取：一个媒体标识一条 JSON，落在平台偏好里（Android 是 DataStore）。
 *
 * 选择偏好而不是文件，是为了三端共用一套实现；单条记录只有几十字节，一百条也不到 10 KB。
 * 图片不走这里，由各端自己落文件（见 ui-player 的 `KeyframeImageStore`）。
 *
 * 主键统一用 **fileId**：改名、移动、归档都不变，播放页和详情页都一定能拿到。
 * gcid 作为别名一起读写，一是兼容 1.7.6 / 1.7.7 里按 gcid 存下的点，二是同一内容
 * 换了个文件引用时还能接上。
 */
class KeyframeMarkStore(
    private val preferences: PikoUserPreferences,
    /** 网盘备份的入口；不给就只在本地存。取不到（未登录）时静默跳过。 */
    backupIo: (() -> KeyframeBackupIo?)? = null,
    /** 缩略图文件的本机读写；不给就只备份时间点。 */
    imageFiles: (() -> KeyframeImageFiles?)? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    /** 首次全量拉取单独串行：启动任务和点「随机关键帧」可能同时来。 */
    private val syncMutex = Mutex()
    private var lastCloudSyncAtMillis = 0L
    private val flows = mutableMapOf<String, MutableStateFlow<List<KeyframeMark>>>()
    private val loaded = mutableSetOf<String>()

    /** 主标识 → 同一部片子的其它标识（通常只有一个 gcid）。 */
    private val aliasesOf = mutableMapOf<String, List<String>>()

    /** 有标记的媒体标识清单（含别名），首次读盘后缓存在这里。 */
    private var indexKeys: Set<String>? = null

    /** 有图从云端补下来时加一，界面拿它当 key 重新读缩略图。 */
    private val _imageRevision = MutableStateFlow(0)
    val imageRevision: StateFlow<Int> = _imageRevision.asStateFlow()

    /** 打点后往网盘传一份，读的时候拉回来合并；本地优先，失败不影响使用。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val backup = backupIo?.let {
        KeyframeBackup(
            io = it,
            scope = scope,
            imageFiles = imageFiles ?: { null },
            onImagesChanged = { _imageRevision.value += 1 },
        )
    }


    /** 某部片子的标记列表（按时间正序）。首次 [ensureLoaded] 之后才有内容。 */
    fun marks(mediaKey: String): StateFlow<List<KeyframeMark>> =
        flows.getOrPut(mediaKey) { MutableStateFlow(emptyList()) }.asStateFlow()

    /**
     * 从偏好读一次；重复调用只读第一次，避免每次重组都去翻 DataStore。
     *
     * [aliases] 是同一内容的其它标识（如 gcid）。有别名时会把几处的记录合并，
     * 合并结果补写回主键，之后只按主键读写。
     *
     * 每次调用都会顺手看一眼云端（十分钟内不重复拉），把别的设备打的点并进来。
     */
    suspend fun ensureLoaded(mediaKey: String, aliases: List<String> = emptyList()) {
        if (mediaKey.isBlank()) return
        val extra = aliases.filter { it.isNotBlank() && it != mediaKey }.distinct()
        mutex.withLock {
            aliasesOf[mediaKey] = extra
            if (loaded.add(mediaKey)) {
                val merged = readSlotsLocked(listOf(mediaKey) + extra)
                flows.getOrPut(mediaKey) { MutableStateFlow(emptyList()) }.value = merged
                // 早期版本按 gcid 存的点：主键里没有（或不全）时把合并结果写回去，等于顺手做一次迁移。
                // 这一步不上传，避免只是翻一下详情页就往网盘写文件。
                if (extra.isNotEmpty() && decode(slotOf(mediaKey)) != merged) {
                    writeLocked(mediaKey, merged, push = false)
                }
            }
        }
        if (backup != null) scope.launch { syncRemote(mediaKey, extra.firstOrNull()) }
    }

    /**
     * 在当前时间打一个点。距离已有标记 [MERGE_WINDOW_MILLIS] 以内视为同一个点，直接返回原有的那条，
     * 免得手抖或连按打出一串重叠标记。超过 [MAX_MARKS] 时返回 null。
     */
    suspend fun add(mediaKey: String, positionMillis: Long): KeyframeMark? = mutex.withLock {
        val current = readLocked(mediaKey)
        if (current.size >= MAX_MARKS) return@withLock null
        val position = positionMillis.coerceAtLeast(0L)
        current.firstOrNull { abs(it.positionMillis - position) <= MERGE_WINDOW_MILLIS }?.let {
            return@withLock it
        }
        val now = Clock.System.now().toEpochMilliseconds()
        val mark = KeyframeMark(
            id = "$position-$now",
            positionMillis = position,
            createdAtMillis = now,
        )
        writeLocked(mediaKey, (current + mark).sortedBy { it.positionMillis })
        mark
    }

    suspend fun remove(mediaKey: String, markId: String) {
        mutex.withLock {
            val current = readLocked(mediaKey)
            if (current.none { it.id == markId }) return@withLock
            writeLocked(mediaKey, current.filterNot { it.id == markId })
        }
        // 云端那张图跟着一起删；本机的图由调用方（播放器/详情页）自己删
        backup?.scheduleImageDelete(mediaKey, listOf(markId))
    }

    /** 截图晚一步落盘：标记先上墙，图抓到了再把这个标志翻过来，面板随即换成真图。 */
    suspend fun setHasImage(mediaKey: String, markId: String, hasImage: Boolean) {
        mutex.withLock {
            val current = readLocked(mediaKey)
            if (current.none { it.id == markId && it.hasImage != hasImage }) return@withLock
            writeLocked(mediaKey, current.map { if (it.id == markId) it.copy(hasImage = hasImage) else it })
        }
    }

    /**
     * 本机暂时没有这张缩略图时先问云端要：云端有就补下来（界面会刷新），
     * 清单确认没有才返回 ABSENT；网络/未登录等失败返回 FAILED，调用方不能据此重截。
     */
    suspend fun fetchImageFromCloud(mediaKey: String, markId: String): CloudImageFetchResult {
        val gcid = aliasesOf[mediaKey]?.firstOrNull()
        return backup?.fetchImage(mediaKey, gcid, markId) ?: CloudImageFetchResult.FAILED
    }

    /**
     * 本机重新截到了这张图（旧标记丢了图，播放器跳到那一刻重抓）：
     * 补上 hasImage 标志或原样推一次云端，让云端也补传这张图，并让界面重读缩略图。
     */
    suspend fun notifyImageRestored(mediaKey: String, markId: String) {
        mutex.withLock {
            val current = readLocked(mediaKey)
            val target = current.firstOrNull { it.id == markId } ?: return@withLock
            val next = if (target.hasImage) current else current.map { if (it.id == markId) it.copy(hasImage = true) else it }
            if (target.hasImage) {
                // hasImage 早就是 true（云端的标记有时间点、没图），只推一次让备份把新图传上去
                backup?.schedulePush(mediaKey, aliasesOf[mediaKey]?.firstOrNull(), next)
            } else {
                writeLocked(mediaKey, next)
            }
            _imageRevision.value += 1
        }
    }

    private suspend fun readLocked(mediaKey: String): List<KeyframeMark> {
        if (mediaKey.isBlank()) return emptyList()
        if (mediaKey !in loaded) {
            loaded += mediaKey
            val merged = readSlotsLocked(listOf(mediaKey) + aliasesOf[mediaKey].orEmpty())
            flows.getOrPut(mediaKey) { MutableStateFlow(emptyList()) }.value = merged
            return merged
        }
        return flows[mediaKey]?.value.orEmpty()
    }

    private suspend fun readSlotsLocked(keys: List<String>): List<KeyframeMark> =
        mergeMarks(keys.map { decode(slotOf(it)) })

    private suspend fun slotOf(mediaKey: String): String? =
        runCatching { preferences.getRawSlot(storageKey(mediaKey)) }.getOrNull()

    private suspend fun writeLocked(mediaKey: String, marks: List<KeyframeMark>, push: Boolean = true) {
        flows.getOrPut(mediaKey) { MutableStateFlow(emptyList()) }.value = marks
        val encoded = json.encodeToString(marks)
        // 主键与别名各写一份：总数不到 10 KB，换来任何一侧单独读都能拿到
        (listOf(mediaKey) + aliasesOf[mediaKey].orEmpty()).distinct().forEach { key ->
            runCatching { preferences.setRawSlot(storageKey(key), encoded) }
                .onFailure { PikoLog.w(TAG, "关键帧标记写入失败", it) }
        }
        if (push) backup?.schedulePush(mediaKey, aliasesOf[mediaKey]?.firstOrNull(), marks)
        updateIndexLocked(mediaKey, marks.isNotEmpty())
    }

    /**
     * 维护「哪些片子有标记」这张小清单。
     *
     * 随机播放要在一屏之外找片子，不能靠逐个打开详情页去加载标记；写的时候顺手记一笔，
     * 读的时候一次拿到全集。清单只存标识，删空了就摘掉。
     *
     * 清单还没建过（升级上来的旧数据）时不动它：那种情况由 [rebuildMarkIndex] 一次性扫出来，
     * 先写入一份只有一条的清单反而会漏掉升级前打的点。
     */
    private suspend fun updateIndexLocked(mediaKey: String, hasMarks: Boolean) {
        val known = indexKeys ?: decodeKeysOrNull(slotOf(INDEX_KEY)) ?: return
        val keys = (listOf(mediaKey) + aliasesOf[mediaKey].orEmpty()).filter { it.isNotBlank() }.toSet()
        val next = if (hasMarks) known + keys else known - keys
        if (next == known) return
        indexKeys = next
        writeIndexLocked(next)
    }

    /**
     * 本机有标记的媒体标识（含 gcid 别名）；清单还没建过时返回 null。
     *
     * 只读本地；云端其它设备打的点要等这部片子被打开过一次、合并进本地之后才会出现在这里。
     */
    suspend fun mediaKeysWithMarks(): Set<String>? = mutex.withLock {
        indexKeys ?: decodeKeysOrNull(slotOf(INDEX_KEY))?.also { indexKeys = it }
    }

    /**
     * 重建「有标记的片子」清单：把候选文件挨个读一遍本地记录，有标记的收进来。
     *
     * 只在清单还不存在时调一次（升级上来的用户），之后靠打点/删点增量维护。
     * 除主键 fileId 外也看 gcid，1.7.6/1.7.7 那两版按内容哈希存下的点也能捞回来。
     */
    suspend fun rebuildMarkIndex(candidates: List<Pair<String, String?>>): Set<String> = mutex.withLock {
        val found = candidates.mapNotNullTo(mutableSetOf()) { (fileId, gcid) ->
            if (fileId.isBlank()) return@mapNotNullTo null
            val own = decode(slotOf(fileId))
            val alias = gcid?.takeIf { it.isNotBlank() }?.let { decode(slotOf(it)) }.orEmpty()
            fileId.takeIf { own.isNotEmpty() || alias.isNotEmpty() }
        }
        indexKeys = found
        writeIndexLocked(found)
        found
    }

    private suspend fun writeIndexLocked(keys: Set<String>) {
        runCatching { preferences.setRawSlot(INDEX_KEY, json.encodeToString(keys.toList())) }
            .onFailure { PikoLog.w(TAG, "关键帧索引写入失败", it) }
    }

    /**
     * 只从本机偏好读标记，不碰云端。
     *
     * 随机播放一次要扫几十上百个文件，用 [ensureLoaded] 会给每个都发一次拉取请求；
     * 这里只读本地，够快也不会把网络打满。
     */
    suspend fun ensureLoadedLocal(mediaKey: String, aliases: List<String> = emptyList()) {
        if (mediaKey.isBlank()) return
        val extra = aliases.filter { it.isNotBlank() && it != mediaKey }.distinct()
        mutex.withLock {
            aliasesOf[mediaKey] = extra
            if (!loaded.add(mediaKey)) return@withLock
            val merged = readSlotsLocked(listOf(mediaKey) + extra)
            flows.getOrPut(mediaKey) { MutableStateFlow(emptyList()) }.value = merged
            if (extra.isNotEmpty() && decode(slotOf(mediaKey)) != merged) {
                writeLocked(mediaKey, merged, push = false)
            }
        }
    }

    /**
     * 增量同步网盘 `.piko-marks/` 里其它设备打的标记时间点（不下载缩略图）。
     *
     * 每次只列一次目录，记下每个备份文件名对应的云端文件 id；只有文件 id 变了的那些
     * 才重新读 json（PikPak 不能覆盖上传，动过就会换新文件 id）。没变就零读取，
     * 所以启动、回到前台都能跑；换新手机/平板第一次跑会把全部备份读一遍。
     *
     * 合并结果落本机但不回推云端；缩略图仍等打开该片子的详情页/播放页时由备份的 pull 补。
     * 返回是否列目录成功（失败不记状态，下次会重试）。[minIntervalMillis] > 0 时，
     * 距上次成功同步不足该间隔就直接跳过（点「随机关键帧」时避免每次点都发请求）。
     */
    suspend fun syncAllMarksFromCloud(minIntervalMillis: Long = 0L): Boolean {
        val backing = backup ?: return false
        return syncMutex.withLock {
            val stamp = Clock.System.now().toEpochMilliseconds()
            if (minIntervalMillis > 0L && stamp - lastCloudSyncAtMillis in 0 until minIntervalMillis) {
                return@withLock true
            }
            val files = withContext(Dispatchers.Default) {
                runCatching { backing.listMarkFiles() }.getOrNull()
            } ?: return@withLock false
            val grouped = files.groupBy { it.name }
            val known = runCatching {
                preferences.getRawSlot(CLOUD_STATE_KEY)?.let {
                    json.decodeFromString<Map<String, String>>(it)
                }
            }.getOrNull().orEmpty()
            val next = known.toMutableMap()
            next.keys.retainAll(grouped.keys)
            var changed = 0
            for ((name, backups) in grouped) {
                val fingerprint = backups.map { it.fileId }.sorted().joinToString(",")
                if (known[name] == fingerprint) continue
                val parsed = withContext(Dispatchers.Default) {
                    backups.map { file -> runCatching { backing.readMarkFile(file.fileId) }.getOrNull() }
                }
                // 有一份没读成功就先不记指纹，整组留到下次重试
                if (parsed.any { it == null }) continue
                val byKey = LinkedHashMap<String, KeyframeBackupFile>()
                for (file in parsed.filterNotNull()) {
                    if (file.fileId.isBlank()) continue
                    val previous = byKey[file.fileId]
                    byKey[file.fileId] = if (previous == null) {
                        file
                    } else {
                        // 同名多份（上次传新还没删旧/多设备同时写）：按时间点合并
                        previous.copy(
                            marks = mergeKeyframeMarks(
                                listOf(previous.marks, file.marks),
                                MERGE_WINDOW_MILLIS,
                            ),
                        )
                    }
                }
                for ((mediaKey, file) in byKey) {
                    if (file.marks.isEmpty()) continue
                    mergeRemoteMarkFile(mediaKey, file)
                    backing.noteRemote(listOf(mediaKey))
                }
                next[name] = fingerprint
                changed++
                PikoLog.d(TAG, "关键帧同步 $name keys=${byKey.size} changed=$changed")
            }
            if (next != known) {
                val snapshot: Map<String, String> = next
                runCatching { preferences.setRawSlot(CLOUD_STATE_KEY, json.encodeToString(snapshot)) }
                    .onFailure { PikoLog.w(TAG, "关键帧同步状态写入失败", it) }
            }
            lastCloudSyncAtMillis = stamp
            if (changed > 0) PikoLog.i(TAG, "关键帧增量同步完成 changed=$changed")
            true
        }
    }

    /** 把云端一份备份并进本地（只改本地，不回推云端）。 */
    private suspend fun mergeRemoteMarkFile(mediaKey: String, file: KeyframeBackupFile) {
        val alias = file.gcid?.takeIf { it.isNotBlank() && it != mediaKey }
        mutex.withLock {
            val aliases = (aliasesOf[mediaKey].orEmpty() + listOfNotNull(alias)).distinct()
            aliasesOf[mediaKey] = aliases
            val local = readSlotsLocked(listOf(mediaKey) + aliases)
            val merged = mergeMarks(listOf(local, file.marks))
            loaded += mediaKey
            writeLocked(mediaKey, merged, push = false)
        }
    }

    /** 拉一次云端并把缺的并进本地；本地有云端没有的保持不动（下次打点会一起传上去）。 */
    private suspend fun syncRemote(mediaKey: String, gcid: String?) {
        val backing = backup ?: return
        val local = marks(mediaKey).value
        val remote = runCatching { backing.pull(mediaKey, gcid, local) }.getOrNull()
        if (remote == null) {
            // 云端还没有这部片子的备份（多半是升级前打的点）：把本地已有的补传一次，
            // 之后换机、开新设备才看得到。已经对齐过的不再重复传。
            if (local.isNotEmpty() && !backing.isBacked(mediaKey)) {
                backing.schedulePush(mediaKey, gcid, local)
            }
            return
        }
        if (remote == local) return
        mutex.withLock {
            val current = flows[mediaKey]?.value.orEmpty()
            val merged = mergeMarks(listOf(current, remote))
            if (merged == current) return@withLock
            // 合并结果落本地；不再推云端，免得两台设备来回对传
            writeLocked(mediaKey, merged, push = false)
        }
    }

    private fun mergeMarks(lists: List<List<KeyframeMark>>): List<KeyframeMark> =
        mergeKeyframeMarks(lists, MERGE_WINDOW_MILLIS)

    private fun decode(raw: String?): List<KeyframeMark> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<KeyframeMark>>(raw) }.getOrElse {
            // 旧版本或损坏的数据不该让整个播放器报错，按空处理
            PikoLog.w(TAG, "关键帧标记解析失败，按空处理", it)
            emptyList()
        }
    }

    private fun decodeKeysOrNull(raw: String?): Set<String>? {
        if (raw == null) return null
        return runCatching { json.decodeFromString<List<String>>(raw).toSet() }.getOrDefault(emptySet())
    }

    private fun storageKey(mediaKey: String) = "player.keyframes.v1.$mediaKey"

    companion object {
        private const val TAG = "Keyframes"
        const val MAX_MARKS = 100
        const val MERGE_WINDOW_MILLIS = 1500L
        /** 有标记的媒体标识清单。 */
        private const val INDEX_KEY = "player.keyframes.index.v1"
        /** 每个备份文件名上次见到的云端文件 id 集合（增量同步只看变了的）。 */
        private const val CLOUD_STATE_KEY = "player.keyframes.cloudState.v1"
    }
}

/**
 * 合并几处记录：同 id 的只留一条；位置相差 [windowMillis] 以内视作同一个点，
 * 优先保留抓到图的、创建更早的那条（图文件是按 id 存的，留错 id 会掉图）。
 *
 * 本地与云端备份共用这一套规则，两台设备各自的点并起来才不会是两排重叠的缩略图。
 */
internal fun mergeKeyframeMarks(
    lists: List<List<KeyframeMark>>,
    windowMillis: Long,
): List<KeyframeMark> {
    val all = lists.flatten()
    if (all.isEmpty()) return emptyList()
    val seen = mutableSetOf<String>()
    val sorted = all
        .filter { seen.add(it.id) }
        .sortedWith(compareBy({ it.positionMillis }, { it.createdAtMillis }))
    val out = mutableListOf<KeyframeMark>()
    for (mark in sorted) {
        val last = out.lastOrNull()
        if (last != null && mark.positionMillis - last.positionMillis <= windowMillis) {
            if (mark.hasImage && !last.hasImage) out[out.lastIndex] = mark
            continue
        }
        out.add(mark)
    }
    return out
}

package dev.piko.shared.media.player

import dev.piko.shared.log.PikoLog
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 网盘上的一个文件（只要备份用得上的两个字段）。 */
data class KeyframeCloudFile(val fileId: String, val name: String)

/** 按需向云端补一张标记缩略图的结果。 */
enum class CloudImageFetchResult {
    /** 云端有这张图，已经落到本机（或本机本来就有）。 */
    DOWNLOADED,

    /** 云端清单查询成功，确实没有这张图：可以放心重新截一帧。 */
    ABSENT,

    /** 未登录、断网、列目录/读取失败等，无法确定云端有没有：不要据此重截。 */
    FAILED,
}

/**
 * 关键帧备份对网盘的全部要求。实现放在 app/shared 的仓库适配里，测试塞内存版。
 */
interface KeyframeBackupIo {
    /** 确认某个目录存在（[parentId] 为 null 表示网盘根目录），返回目录 id；没登录、没网、权限不足返回 null。 */
    suspend fun ensureFolder(parentId: String?, name: String): String?

    /** 只找已经存在的目录，不新建；列目录失败时抛出，目录不存在返回 null。 */
    suspend fun findFolder(parentId: String?, name: String): String?

    /** 列目录；失败时抛出，让调用方能区分「空目录」和「没列成功」。 */
    suspend fun list(folderId: String): List<KeyframeCloudFile>

    suspend fun read(fileId: String): ByteArray

    suspend fun upload(folderId: String, name: String, bytes: ByteArray): String

    suspend fun delete(ids: List<String>)
}

/** 一部片子的备份文件内容。带 fileId / gcid 方便换机后人工排查。 */
@Serializable
internal data class KeyframeBackupFile(
    val version: Int = 3,
    val fileId: String,
    val gcid: String? = null,
    val updatedAtMillis: Long,
    val marks: List<KeyframeMark>,
)

/**
 * 把标记点备份到网盘根目录的 `.piko-marks/`：一部片子一个 json，缩略图放在同目录的 `thumbs/` 下，
 * 打点后自动上传，读的时候顺手合并、把本机缺的图补下来。
 *
 * 为什么不用固定文件名覆盖：PikPak 没有「覆盖上传」，同名上传会多出一个文件。所以每次先传新的、
 * 成功后再删旧的；任何时刻网盘上都至少有一份完整数据，中途断网也只是多出一份待清理的旧文件。
 * 读取时把同名文件全部并起来，多设备同时写也不会互相覆盖。
 *
 * 缩略图按「媒体标识 + 标记 id」命名而非各自建目录：一是省掉成百上千次建目录请求，
 * 二是删标记时能直接按名字找到那张图一起清掉。
 */
class KeyframeBackup(
    private val io: () -> KeyframeBackupIo?,
    private val scope: CoroutineScope,
    /** 缩略图的本机读写；不给就只备份时间点。 */
    private val imageFiles: () -> KeyframeImageFiles? = { null },
    /** 有图从云端补下来时回调，界面靠它刷新缩略图。 */
    private val onImagesChanged: () -> Unit = {},
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val mutex = Mutex()

    /** 目录 id 缓存；账号切换或目录被删时上传失败，会清掉重换。 */
    private var folderId: String? = null

    /** 缩略图子目录 id。 */
    private var thumbsId: String? = null

    /** 云端已有缩略图：文件名 → fileId。列一次就够，上传去重和下载查找都查它。 */
    private val thumbs = mutableMapOf<String, String>()
    private var thumbsLoaded = false

    /** 缩略图的网络动作串行做：一次打点可能同时传几张，并发写这个 map 会乱。 */
    private val imageMutex = Mutex()

    /** 每个媒体最近一次成功上传的内容指纹，内容没变就不再传（例如只做了远端合并）。 */
    private val uploaded = mutableMapOf<String, String>()

    /** 每个媒体最近一次成功拉取的时间，避免来回切页面反复请求。 */
    private val pulledAt = mutableMapOf<String, Long>()

    private val pullsInFlight = mutableSetOf<String>()
    private val pushJobs = mutableMapOf<String, Job>()

    /** 打点、删点后调用：合并短时间内的连续改动，延后一点再传；失败时隔一会儿自动重试几次。 */
    fun schedulePush(mediaKey: String, gcid: String?, marks: List<KeyframeMark>) {
        if (mediaKey.isBlank()) return
        pushJobs.remove(mediaKey)?.cancel()
        pushJobs[mediaKey] = scope.launch {
            delay(PUSH_DEBOUNCE_MILLIS)
            var attempt = 0
            while (true) {
                val ok = runCatching { pushNow(mediaKey, gcid, marks) }
                    .onFailure { PikoLog.w(TAG, "标记备份上传失败 key=$mediaKey", it) }
                    .getOrDefault(false)
                if (ok || attempt >= PUSH_RETRY_LIMIT) break
                attempt++
                delay(PUSH_RETRY_DELAY_MILLIS * attempt)
            }
        }
    }

    /**
     * 拉一次云端的标记并与 [local] 合并，返回合并结果；没有新东西或刚拉过返回 null。
     *
     * 同一媒体同时只允许一个拉取在飞，页面反复重组不会叠请求。
     */
    suspend fun pull(mediaKey: String, gcid: String?, local: List<KeyframeMark>): List<KeyframeMark>? {
        if (mediaKey.isBlank()) return null
        val stamp = now()
        mutex.withLock {
            if (mediaKey in pullsInFlight) return null
            val last = pulledAt[mediaKey]
            if (last != null && stamp - last < PULL_TTL_MILLIS) return null
            pullsInFlight += mediaKey
            pulledAt[mediaKey] = stamp
        }
        try {
            val api = io() ?: return null
            val dir = folder(api) ?: return null
            val name = fileName(mediaKey)
            val files = runCatching { api.list(dir) }.getOrElse {
                PikoLog.w(TAG, "标记备份列目录失败", it)
                return null
            }.filter { it.name == name }
            if (files.isEmpty()) return null
            val remote = files.flatMap { file ->
                runCatching {
                    json.decodeFromString<KeyframeBackupFile>(api.read(file.fileId).decodeToString()).marks
                }.getOrElse {
                    PikoLog.w(TAG, "标记备份解析失败 file=${file.fileId}", it)
                    emptyList()
                }
            }
            if (remote.isEmpty()) return null
            // 云端已有这份数据：记一笔，避免把「本地有、云端也有」误判成需要补传
            mutex.withLock { uploaded.putIfAbsent(mediaKey, REMOTE_MARK) }
            val merged = mergeKeyframeMarks(listOf(local, remote), KeyframeMarkStore.MERGE_WINDOW_MILLIS)
            // 换机后时间点回来了但图还在云上：这一步把本机缺的图补下来
            runCatching { downloadImages(api, mediaKey, gcid, merged) }
                .onFailure { PikoLog.w(TAG, "标记截图下载失败 key=$mediaKey", it) }
            // 反过来，本机有图而云端缺的（旧版本只传了时间点、旧目录里的图没传上去、上次上传失败）补传一次，
            // 否则别的设备/重装后永远只有占位
            runCatching { uploadImages(api, mediaKey, gcid, merged) }
                .onFailure { PikoLog.w(TAG, "标记截图补传失败 key=$mediaKey", it) }
            return merged
        } finally {
            mutex.withLock { pullsInFlight -= mediaKey }
        }
    }

    /**
     * 列出 `.piko-marks/` 里所有备份 json（`kf-*.json`），不下缩略图。
     *
     * 返回 null 表示这次没列成功（未登录、断网、列目录失败），调用方下次再试；
     * 空 list 表示云端确实还没有备份（不会为了读而新建目录）。
     */
    internal suspend fun listMarkFiles(): List<KeyframeCloudFile>? {
        val api = io() ?: return null
        val dir = runCatching { existingFolder(api) }.getOrElse {
            PikoLog.w(TAG, "标记备份查找目录失败", it)
            return null
        } ?: return emptyList()
        return runCatching { api.list(dir) }.getOrElse {
            PikoLog.w(TAG, "标记备份列目录失败", it)
            return null
        }.filter { it.name.startsWith("kf-") && it.name.endsWith(".json") }
    }

    /** 读一份备份 json；文件不在或解析失败返回 null。 */
    internal suspend fun readMarkFile(fileId: String): KeyframeBackupFile? {
        val api = io() ?: return null
        return runCatching {
            json.decodeFromString<KeyframeBackupFile>(api.read(fileId).decodeToString())
        }.getOrElse {
            PikoLog.w(TAG, "标记备份解析失败 file=$fileId", it)
            null
        }
    }

    /** 这些片子云端已有备份：记一笔，避免之后误判成本地有、云端没有而重新补传。 */
    internal suspend fun noteRemote(mediaKeys: Collection<String>) {
        if (mediaKeys.isEmpty()) return
        mutex.withLock { mediaKeys.forEach { uploaded.putIfAbsent(it, REMOTE_MARK) } }
    }

    /** 这部片子是否已经跟云端对齐过（传过或拉过）。用来决定要不要补传本地旧数据。 */
    suspend fun isBacked(mediaKey: String): Boolean = mutex.withLock { mediaKey in uploaded }

    /** 清缓存（换账号、退出登录时调用），下次会重新找目录。 */
    fun reset() {
        folderId = null
        thumbsId = null
        thumbs.clear()
        thumbsLoaded = false
        uploaded.clear()
        pulledAt.clear()
    }

    /** 返回 true 表示 json 与所有该传的缩略图都处理完了；false 时调用方会安排重试。 */
    private suspend fun pushNow(mediaKey: String, gcid: String?, marks: List<KeyframeMark>): Boolean {
        // 未登录/没网时拿不到 io，不算这一轮失败，也不必重试
        val api = io() ?: return true
        val payload = KeyframeBackupFile(
            fileId = mediaKey,
            gcid = gcid,
            updatedAtMillis = now(),
            marks = marks,
        )
        val bytes = json.encodeToString(payload).encodeToByteArray()
        val fingerprint = "${bytes.size}:${bytes.contentHashCode()}"
        val dir = folder(api) ?: return false
        if (uploaded[mediaKey] != fingerprint) {
            val name = fileName(mediaKey)
            val existing = runCatching { api.list(dir) }.getOrDefault(emptyList()).filter { it.name == name }
            val newId = runCatching { api.upload(dir, name, bytes) }.getOrElse {
                // 目录可能随账号切换失效了：清缓存，下次重新找
                folderId = null
                throw it
            }
            uploaded[mediaKey] = fingerprint
            val stale = existing.map { it.fileId }.filter { it != newId }
            if (stale.isNotEmpty()) {
                runCatching { api.delete(stale) }
                    .onFailure { PikoLog.w(TAG, "标记备份清理旧文件失败 count=${stale.size}", it) }
            }
        }
        // json 传完再传图：时间点是主数据，图丢了还能重抓，时间点丢了就真丢了
        return uploadImages(api, mediaKey, gcid, marks)
    }

    /**
     * 把本机有、云端没有的缩略图传上去。删标记时的清理走 [scheduleImageDelete]。
     *
     * 云端旧版本按 gcid 命名传过同一张时认它、不重复传；返回 false 表示有该传没传完的
     * （列目录/建目录/上传失败），调用方可以稍后重试。
     */
    private suspend fun uploadImages(api: KeyframeBackupIo, mediaKey: String, gcid: String?, marks: List<KeyframeMark>): Boolean {
        val store = imageFiles() ?: return true
        val wanted = marks.filter { it.hasImage }
        if (wanted.isEmpty()) return true
        var allOk = true
        imageMutex.withLock {
            val dir = thumbsFolder(api)
            if (dir == null) {
                allOk = false
                return@withLock
            }
            if (!ensureThumbIndex(api, dir)) {
                // 拿不到云端缩略图清单就不知道哪些已经有了，别乱传；留待下次重试
                allOk = false
                return@withLock
            }
            val alias = gcid?.takeIf { it.isNotBlank() && it != mediaKey }
            for (mark in wanted) {
                val name = thumbName(mediaKey, mark.id)
                if (name in thumbs) continue
                if (alias != null && thumbName(alias, mark.id) in thumbs) continue
                val bytes = runCatching { store.read(mediaKey, mark.id) }.getOrNull()
                    ?: alias?.let { runCatching { store.read(it, mark.id) }.getOrNull() }
                    ?: continue
                val newId = runCatching { api.upload(dir, name, bytes) }.getOrElse {
                    PikoLog.w(TAG, "标记截图上传失败 mark=${mark.id}", it)
                    allOk = false
                    continue
                }
                thumbs[name] = newId
                PikoLog.d(TAG, "标记截图已上传 mark=${mark.id} ${bytes.size}B")
            }
        }
        return allOk
    }

    /**
     * 删掉标记后顺手清掉云端那张图。
     *
     * 只删**明确删掉的那几条**，不按「当前列表里没有」批量扫：另一台设备刚打的点
     * 本机还没拉下来，批量扫会把它的图一起误删。
     */
    fun scheduleImageDelete(mediaKey: String, markIds: List<String>) {
        if (mediaKey.isBlank() || markIds.isEmpty()) return
        scope.launch {
            runCatching { deleteImages(mediaKey, markIds) }
                .onFailure { PikoLog.w(TAG, "标记截图清理失败", it) }
        }
    }

    private suspend fun deleteImages(mediaKey: String, markIds: List<String>) {
        val api = io() ?: return
        imageMutex.withLock {
            val dir = thumbsFolder(api) ?: return
            ensureThumbIndex(api, dir)
            val names = markIds.map { thumbName(mediaKey, it) }
            val ids = names.mapNotNull { thumbs[it] }
            if (ids.isEmpty()) return
            runCatching { api.delete(ids) }
                .onSuccess {
                    names.forEach { thumbs.remove(it) }
                    PikoLog.d(TAG, "标记截图已清理 count=${ids.size}")
                }
                .onFailure { PikoLog.w(TAG, "标记截图清理失败 count=${ids.size}", it) }
        }
    }

    /**
     * 本机缺这张缩略图时向云端要：
     * - 云端有就下回来写进本机（界面跟着刷新），返回 [CloudImageFetchResult.DOWNLOADED]；
     * - 清单查询成功但确实没有这张图，返回 [CloudImageFetchResult.ABSENT]；
     * - 未登录、断网、列目录或读取失败，返回 [CloudImageFetchResult.FAILED]。
     *
     * 只有 ABSENT 才能作为「重新截一帧」的依据，网络问题绝不能当成云端没图。
     */
    suspend fun fetchImage(mediaKey: String, gcid: String?, markId: String): CloudImageFetchResult {
        val store = imageFiles() ?: return CloudImageFetchResult.FAILED
        val local = runCatching { if (store.contains(mediaKey, markId)) store.read(mediaKey, markId) else null }.getOrNull()
        if (local != null) {
            if (store.isUsable(local)) return CloudImageFetchResult.DOWNLOADED
            // 本机存的是旧版本留下的黑屏图：丢掉，当作本机没图继续往下要
            runCatching { store.delete(mediaKey, markId) }
            PikoLog.d(TAG, "本机缩略图疑似黑屏，已丢弃 mark=$markId")
        }
        val api = io() ?: return CloudImageFetchResult.FAILED
        return imageMutex.withLock {
            val dir = thumbsFolder(api) ?: return@withLock CloudImageFetchResult.FAILED
            if (!ensureThumbIndex(api, dir)) return@withLock CloudImageFetchResult.FAILED
            val alias = gcid?.takeIf { it.isNotBlank() && it != mediaKey }
            fun findId(): String? =
                thumbs[thumbName(mediaKey, markId)] ?: alias?.let { thumbs[thumbName(it, markId)] }
            var id = findId()
            if (id == null) {
                // 内存里的清单可能是早先列的，别的设备之后才传上来：重新列一次再下结论
                if (!refreshThumbIndex(api, dir)) return@withLock CloudImageFetchResult.FAILED
                id = findId()
            }
            if (id == null) return@withLock CloudImageFetchResult.ABSENT
            val bytes = runCatching { api.read(id) }.getOrNull() ?: return@withLock CloudImageFetchResult.FAILED
            if (!store.isUsable(bytes)) {
                // 云端存的是黑屏废图：不下载，顺手删掉并移出清单，重截成功后才能传新的上去
                PikoLog.w(TAG, "云端缩略图疑似黑屏，删除后等待重截 mark=$markId")
                deleteBadThumb(api, id)
                return@withLock CloudImageFetchResult.ABSENT
            }
            val ok = runCatching { store.write(mediaKey, markId, bytes) }.isSuccess
            if (!ok) return@withLock CloudImageFetchResult.FAILED
            PikoLog.d(TAG, "标记截图按需补下 mark=$markId")
            onImagesChanged()
            CloudImageFetchResult.DOWNLOADED
        }
    }

    /**
     * 本机缺的图从云端补下来。
     *
     * 旧版本（1.7.6/1.7.7）按 gcid 命名上传过缩略图，主键换成 fileId 后文件名前缀也变了：
     * 当前前缀找不到时再按 [gcid] 的老名字找一次，下回来写进当前主键路径。
     */
    private suspend fun downloadImages(api: KeyframeBackupIo, mediaKey: String, gcid: String?, marks: List<KeyframeMark>) {
        val store = imageFiles() ?: return
        val wanted = marks.filter { it.hasImage }
        if (wanted.isEmpty()) return
        var written = 0
        imageMutex.withLock {
            val dir = thumbsFolder(api) ?: return
            if (!ensureThumbIndex(api, dir)) return
            val alias = gcid?.takeIf { it.isNotBlank() && it != mediaKey }
            fun findId(markId: String): String? =
                thumbs[thumbName(mediaKey, markId)] ?: alias?.let { thumbs[thumbName(it, markId)] }
            var refreshed = false
            for (mark in wanted) {
                if (runCatching { store.contains(mediaKey, mark.id) }.getOrDefault(false)) continue
                var id = findId(mark.id)
                if (id == null && !refreshed) {
                    // 清单缓存可能落后于云端（别的设备刚传了图），强制刷新一次再找
                    refreshed = true
                    if (refreshThumbIndex(api, dir)) id = findId(mark.id)
                }
                if (id == null) continue
                val bytes = runCatching { api.read(id) }.getOrNull() ?: continue
                if (!store.isUsable(bytes)) {
                    // 云端是黑屏废图，不往本机写，并删掉它让之后的补传能覆盖
                    PikoLog.w(TAG, "云端缩略图疑似黑屏，跳过下载 mark=${mark.id}")
                    deleteBadThumb(api, id)
                    continue
                }
                runCatching { store.write(mediaKey, mark.id, bytes) }
                    .onSuccess { written++ }
                    .onFailure { PikoLog.w(TAG, "标记截图写入失败 mark=${mark.id}", it) }
            }
        }
        if (written > 0) {
            PikoLog.d(TAG, "标记截图已补下 $written 张 key=$mediaKey")
            onImagesChanged()
        }
    }

    /** 云端缩略图清单只列一次；之后上传去重、下载查找都走内存里的表。列目录失败返回 false。 */
    private suspend fun ensureThumbIndex(api: KeyframeBackupIo, dir: String): Boolean {
        if (thumbsLoaded) return true
        return refreshThumbIndex(api, dir)
    }

    /** 重新列一次云端缩略图目录并整体替换内存里的清单。列目录失败返回 false，保留旧表。 */
    private suspend fun refreshThumbIndex(api: KeyframeBackupIo, dir: String): Boolean {
        val files = runCatching { api.list(dir) }.getOrElse {
            PikoLog.w(TAG, "标记截图列目录失败", it)
            return false
        }
        thumbs.clear()
        files.forEach { thumbs[it.name] = it.fileId }
        thumbsLoaded = true
        return true
    }

    /** 删掉云端一张黑屏废图；成功才从清单里去掉，失败则留待下次再试。 */
    private suspend fun deleteBadThumb(api: KeyframeBackupIo, fileId: String) {
        runCatching { api.delete(listOf(fileId)) }
            .onSuccess {
                thumbs.entries.removeAll { it.value == fileId }
                PikoLog.d(TAG, "已删除云端黑屏缩略图 fileId=$fileId")
            }
            .onFailure { PikoLog.w(TAG, "删除云端黑屏缩略图失败 fileId=$fileId", it) }
    }

    private suspend fun folder(api: KeyframeBackupIo): String? {
        folderId?.let { return it }
        return api.ensureFolder(null, FOLDER_NAME)?.also { folderId = it }
    }

    private suspend fun existingFolder(api: KeyframeBackupIo): String? {
        folderId?.let { return it }
        return api.findFolder(null, FOLDER_NAME)?.also { folderId = it }
    }

    private suspend fun thumbsFolder(api: KeyframeBackupIo): String? {
        thumbsId?.let { return it }
        val parent = folder(api) ?: return null
        return api.ensureFolder(parent, THUMBS_NAME)?.also { thumbsId = it }
    }

    private fun fileName(mediaKey: String): String = "kf-${safeName(mediaKey)}.json"

    private fun thumbName(mediaKey: String, markId: String): String =
        thumbPrefix(mediaKey) + safeName(markId) + ".jpg"

    private fun thumbPrefix(mediaKey: String): String = "t-${safeName(mediaKey)}-"

    /** fileId 里可能有冒号、斜杠，落到文件名前换掉；超长留哈希尾巴。 */
    private fun safeName(raw: String): String {
        val cleaned = raw.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }.joinToString("")
        return if (cleaned.length <= 64) cleaned else cleaned.take(48) + "_" + cleaned.hashCode().toUInt().toString(16)
    }

    companion object {
        private const val TAG = "Keyframes"
        /** 打点、抓图、删点是连着来的，攒一下只传一次。 */
        const val PUSH_DEBOUNCE_MILLIS = 1_500L
        /** 上传失败（断网、目录失效）后的重试次数与首次等待；逐次拉长，别对着坏网络猛打。 */
        const val PUSH_RETRY_LIMIT = 3
        const val PUSH_RETRY_DELAY_MILLIS = 20_000L
        /** 十分钟内不重复拉同一个媒体：切回详情页不会每次都发请求。 */
        const val PULL_TTL_MILLIS = 10 * 60_000L
        const val FOLDER_NAME = ".piko-marks"
        const val THUMBS_NAME = "thumbs"

        /** 拉过云端、还没传过本机改动时的占位指纹。 */
        private const val REMOTE_MARK = "remote"
    }
}

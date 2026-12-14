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

    /** 打点、删点后调用：合并短时间内的连续改动，延后一点再传。 */
    fun schedulePush(mediaKey: String, gcid: String?, marks: List<KeyframeMark>) {
        if (mediaKey.isBlank()) return
        pushJobs.remove(mediaKey)?.cancel()
        pushJobs[mediaKey] = scope.launch {
            delay(PUSH_DEBOUNCE_MILLIS)
            runCatching { pushNow(mediaKey, gcid, marks) }
                .onFailure { PikoLog.w(TAG, "标记备份上传失败 key=$mediaKey", it) }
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
            runCatching { downloadImages(api, mediaKey, merged) }
                .onFailure { PikoLog.w(TAG, "标记截图下载失败 key=$mediaKey", it) }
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

    private suspend fun pushNow(mediaKey: String, gcid: String?, marks: List<KeyframeMark>) {
        val api = io() ?: return
        val payload = KeyframeBackupFile(
            fileId = mediaKey,
            gcid = gcid,
            updatedAtMillis = now(),
            marks = marks,
        )
        val bytes = json.encodeToString(payload).encodeToByteArray()
        val fingerprint = "${bytes.size}:${bytes.contentHashCode()}"
        val dir = folder(api) ?: return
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
        uploadImages(api, mediaKey, marks)
    }

    /** 把本机有、云端没有的缩略图传上去。删标记时的清理走 [scheduleImageDelete]。 */
    private suspend fun uploadImages(api: KeyframeBackupIo, mediaKey: String, marks: List<KeyframeMark>) {
        val store = imageFiles() ?: return
        val wanted = marks.filter { it.hasImage }
        imageMutex.withLock {
            val dir = thumbsFolder(api) ?: return
            ensureThumbIndex(api, dir)
            for (mark in wanted) {
                val name = thumbName(mediaKey, mark.id)
                if (name in thumbs) continue
                val bytes = runCatching { store.read(mediaKey, mark.id) }.getOrNull() ?: continue
                val newId = runCatching { api.upload(dir, name, bytes) }.getOrElse {
                    PikoLog.w(TAG, "标记截图上传失败 mark=${mark.id}", it)
                    continue
                }
                thumbs[name] = newId
                PikoLog.d(TAG, "标记截图已上传 mark=${mark.id} ${bytes.size}B")
            }
        }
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

    /** 本机缺的图从云端补下来。 */
    private suspend fun downloadImages(api: KeyframeBackupIo, mediaKey: String, marks: List<KeyframeMark>) {
        val store = imageFiles() ?: return
        val wanted = marks.filter { it.hasImage }
        if (wanted.isEmpty()) return
        var written = 0
        imageMutex.withLock {
            val dir = thumbsFolder(api) ?: return
            ensureThumbIndex(api, dir)
            for (mark in wanted) {
                if (runCatching { store.contains(mediaKey, mark.id) }.getOrDefault(false)) continue
                val id = thumbs[thumbName(mediaKey, mark.id)] ?: continue
                val bytes = runCatching { api.read(id) }.getOrNull() ?: continue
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

    /** 云端缩略图清单只列一次；之后上传去重、下载查找都走内存里的表。 */
    private suspend fun ensureThumbIndex(api: KeyframeBackupIo, dir: String) {
        if (thumbsLoaded) return
        val files = runCatching { api.list(dir) }.getOrElse {
            PikoLog.w(TAG, "标记截图列目录失败", it)
            return
        }
        files.forEach { thumbs[it.name] = it.fileId }
        thumbsLoaded = true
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
        /** 十分钟内不重复拉同一个媒体：切回详情页不会每次都发请求。 */
        const val PULL_TTL_MILLIS = 10 * 60_000L
        const val FOLDER_NAME = ".piko-marks"
        const val THUMBS_NAME = "thumbs"

        /** 拉过云端、还没传过本机改动时的占位指纹。 */
        private const val REMOTE_MARK = "remote"
    }
}

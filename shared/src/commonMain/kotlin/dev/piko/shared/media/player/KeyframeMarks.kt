package dev.piko.shared.media.player

import dev.piko.data.auth.PikoUserPreferences
import dev.piko.shared.log.PikoLog
import kotlin.math.abs
import kotlin.time.Clock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 播放器里手动打的一个「关键帧」：本质是书签 + 一张缩略图，不改动视频文件本身。
 *
 * 按内容标识（优先 gcid）存，改名、移动目录、重新引用都不丢；同一部片子在不同设备上另存一份。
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
 */
class KeyframeMarkStore(private val preferences: PikoUserPreferences) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    private val flows = mutableMapOf<String, MutableStateFlow<List<KeyframeMark>>>()
    private val loaded = mutableSetOf<String>()

    /** 某部片子的标记列表（按时间正序）。首次 [ensureLoaded] 之后才有内容。 */
    fun marks(mediaKey: String): StateFlow<List<KeyframeMark>> =
        flows.getOrPut(mediaKey) { MutableStateFlow(emptyList()) }.asStateFlow()

    /** 从偏好读一次；重复调用只读第一次，避免每次重组都去翻 DataStore。 */
    suspend fun ensureLoaded(mediaKey: String) {
        if (mediaKey.isBlank()) return
        mutex.withLock {
            if (!loaded.add(mediaKey)) return@withLock
            val decoded = decode(runCatching { preferences.getRawSlot(storageKey(mediaKey)) }.getOrNull())
            flows.getOrPut(mediaKey) { MutableStateFlow(emptyList()) }.value = decoded
        }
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
    }

    /** 截图晚一步落盘：标记先上墙，图抓到了再把这个标志翻过来，面板随即换成真图。 */
    suspend fun setHasImage(mediaKey: String, markId: String, hasImage: Boolean) {
        mutex.withLock {
            val current = readLocked(mediaKey)
            if (current.none { it.id == markId && it.hasImage != hasImage }) return@withLock
            writeLocked(mediaKey, current.map { if (it.id == markId) it.copy(hasImage = hasImage) else it })
        }
    }

    private suspend fun readLocked(mediaKey: String): List<KeyframeMark> {
        if (mediaKey.isBlank()) return emptyList()
        if (mediaKey !in loaded) {
            loaded += mediaKey
            val decoded = decode(runCatching { preferences.getRawSlot(storageKey(mediaKey)) }.getOrNull())
            flows.getOrPut(mediaKey) { MutableStateFlow(emptyList()) }.value = decoded
            return decoded
        }
        return flows[mediaKey]?.value.orEmpty()
    }

    private suspend fun writeLocked(mediaKey: String, marks: List<KeyframeMark>) {
        flows.getOrPut(mediaKey) { MutableStateFlow(emptyList()) }.value = marks
        runCatching { preferences.setRawSlot(storageKey(mediaKey), json.encodeToString(marks)) }
            .onFailure { PikoLog.w(TAG, "关键帧标记写入失败", it) }
    }

    private fun decode(raw: String?): List<KeyframeMark> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<KeyframeMark>>(raw) }.getOrElse {
            // 旧版本或损坏的数据不该让整个播放器报错，按空处理
            PikoLog.w(TAG, "关键帧标记解析失败，按空处理", it)
            emptyList()
        }
    }

    private fun storageKey(mediaKey: String) = "player.keyframes.v1.$mediaKey"

    companion object {
        private const val TAG = "Keyframes"
        const val MAX_MARKS = 100
        const val MERGE_WINDOW_MILLIS = 1500L
    }
}

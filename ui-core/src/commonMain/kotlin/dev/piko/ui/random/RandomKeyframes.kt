package dev.piko.ui.random

import dev.piko.shared.library.ScannedWorkFile
import dev.piko.shared.media.player.KeyframeMarkStore
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 「随机关键帧」连播：海报墙顶栏那个按钮点下去，从库里随便挑一个关键帧开播，
 * 从那一点一直放到片尾，播完自动接下一段；想提前走就上下划，像刷信息流一样一段接一段。
 *
 * 随机范围是**每一个关键帧**，不是每一部片子：一部片打了 8 个点，它就有 8 次机会被抽中。
 * 每次尽力换一部片子，只有库里真只有一部时才允许连续同片。
 *
 * 挑片走两段：先用本地索引拿到「有标记的文件 id」，再一次查库把这些文件的文件名拿到。
 * 挑片本身只读本地——点一下、划一下就要出画面，不能等云端；云端增量检查放在后台
 * 顺手跑，只有本地一个关键帧都没有（多半是新设备还没同步过）时才等它一次。
 */
class RandomKeyframes(
    private val marks: KeyframeMarkStore,
    private val files: suspend () -> List<ScannedWorkFile>,
    /** 后台顺手检查云端备份用；不给就只在本地为空时同步等一次。 */
    private val syncScope: CoroutineScope? = null,
) {
    /** 一次抽中的结果：哪个文件、从哪一刻开始。 */
    data class Pick(
        val fileId: String,
        val fileName: String,
        val positionMillis: Long,
    )

    private val _picks = MutableSharedFlow<Pick>(extraBufferCapacity = 8)

    /** 需要换片时发出下一个目标，播放页据此就地换源。 */
    val picks: SharedFlow<Pick> = _picks.asSharedFlow()

    /**
     * 是否处在连播中。
     *
     * 播放页要据此决定纵划是「上下集」还是「下一段关键帧」，所以得是能观察的状态。
     * 换片本身要查一遍库，手快连划两下不能叠着跑，统一由 [switchLock] 串起来。
     */
    private val _active = MutableStateFlow(false)
    val activeFlow: StateFlow<Boolean> = _active.asStateFlow()

    /** 还能不能往回划；已经退到第一条时为 false。 */
    private val _canGoBack = MutableStateFlow(false)
    val canGoBack: StateFlow<Boolean> = _canGoBack.asStateFlow()

    var isActive: Boolean
        get() = _active.value
        private set(value) {
            _active.value = value
        }

    /** 当前正在播的那一抽。 */
    var current: Pick? = null
        private set

    /**
     * 这次连播里那句「上滑下一段」是否提过了。
     *
     * 每换一段播放页都会整页重建，提示若跟着重建走，连刷十几段就闪十几次。
     * 每次从按钮进入时重置，所以下一次点「随机关键帧」还会再提一遍。
     */
    var hintShown: Boolean = false

    /** 划回去用：按播放顺序记着来路，最多留 [HISTORY_LIMIT] 段。 */
    private val history = ArrayDeque<Pick>()
    private val switchLock = Mutex()

    /**
     * 开始连播：抽一个出来并返回；一个关键帧都没有时返回 null。
     *
     * 本地有得播就立刻开播，云端增量检查丢到后台跑——以前这里同步等云端，
     * 启动同步占着锁时要卡满 8 秒，点下去像没反应。只有本地一个关键帧都没有时，
     * 才等云端同步一次（最多 8 秒，新设备第一次用）。
     */
    suspend fun start(): Pick? {
        val local = switchLock.withLock { startLocked() }
        if (local != null) {
            syncScope?.launch {
                runCatching { marks.syncAllMarksFromCloud(minIntervalMillis = SYNC_MIN_INTERVAL_MILLIS) }
            }
            return local
        }
        withTimeoutOrNull(CLOUD_WAIT_MILLIS) {
            marks.syncAllMarksFromCloud(minIntervalMillis = SYNC_MIN_INTERVAL_MILLIS)
        }
        return switchLock.withLock {
            val pick = pickNext()
            current = pick
            isActive = pick != null
            pick
        }
    }

    private suspend fun startLocked(): Pick? {
        history.clear()
        _canGoBack.value = false
        hintShown = false
        current = null
        val pick = pickNext()
        current = pick
        isActive = pick != null
        return pick
    }

    /**
     * 换下一个：抽一个新的并让播放页换源。
     *
     * 不再有候选（标记被删光了）时结束连播并返回 null。
     */
    suspend fun advance(): Pick? = switchLock.withLock {
        if (!isActive) return@withLock null
        val pick = pickNext()
        if (pick == null) {
            stopLocked()
            return@withLock null
        }
        current?.let { pushHistory(it) }
        current = pick
        _picks.emit(pick)
        pick
    }

    /**
     * 划回上一段。没有来路（刚点进来、或已经退到第一条）时返回 null。
     *
     * 退回后播放页会重开这一部，从头那个标记点重新放到尾——这也是信息流里的手感：
     * 往回翻就是重新看这一段。
     */
    suspend fun goBack(): Pick? = switchLock.withLock {
        if (!isActive) return@withLock null
        val prev = history.removeLastOrNull() ?: return@withLock null
        _canGoBack.value = history.isNotEmpty()
        current = prev
        _picks.emit(prev)
        prev
    }

    fun stop() {
        history.clear()
        _canGoBack.value = false
        hintShown = false
        stopLocked()
    }

    private fun stopLocked() {
        isActive = false
        current = null
    }

    /** 正在播的这部是不是这次连播抽出来的。播放页靠它决定要不要计时换片。 */
    fun isPlaying(fileId: String): Boolean = isActive && current?.fileId == fileId

    private fun pushHistory(pick: Pick) {
        history.addLast(pick)
        while (history.size > HISTORY_LIMIT) history.removeFirst()
        _canGoBack.value = true
    }

    private suspend fun pickNext(): Pick? {
        val all = files()
        // 清单还没建过（从旧版本升上来）：这次顺手扫一遍，之后靠打点增量维护
        val keys = marks.mediaKeysWithMarks()
            ?: marks.rebuildMarkIndex(all.map { it.fileId to it.gcid })
        if (keys.isEmpty()) return null
        val candidates = all.filter { it.fileId in keys }
        if (candidates.isEmpty()) return null
        val entries = ArrayList<Pick>(candidates.size * 2)
        for (file in candidates) {
            // 只读本地：这里可能扫上百个文件，走 ensureLoaded 会每个都发一次拉取请求
            marks.ensureLoadedLocal(file.fileId, listOfNotNull(file.gcid?.takeIf(String::isNotBlank)))
            marks.marks(file.fileId).value.forEach { mark ->
                entries += Pick(file.fileId, file.name, mark.positionMillis)
            }
        }
        if (entries.isEmpty()) return null
        // 尽量换一部片子，别连着两次抽到同一个文件；只有一部有标记时退回全集。
        // 再剔掉「正在播的这一抽」：同一帧重播等于原地不动（页面 key 相同，不会重建）。
        // 剔完一个不剩（库里就这一个标记）就是到头了，返回 null 让连播停下
        val pool = entries.filter { it.fileId != current?.fileId }.ifEmpty { entries }
        val next = pool.filter { it != current }.ifEmpty { return null }
        return next[Random.nextInt(next.size)]
    }

    companion object {
        /** 往回划最多记这么多段，够翻几屏就行。 */
        private const val HISTORY_LIMIT = 20
        /** 点按钮时后台补查云端的最小间隔，免得连点几次连发请求。 */
        private const val SYNC_MIN_INTERVAL_MILLIS = 60_000L
        /** 本地没有标记时愿意等云端同步的上限。 */
        private const val CLOUD_WAIT_MILLIS = 8_000L
    }
}

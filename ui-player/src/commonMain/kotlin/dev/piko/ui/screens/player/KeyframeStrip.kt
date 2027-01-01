package dev.piko.ui.screens.player

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.piko.shared.i18n.tr
import dev.piko.shared.media.player.KeyframeMark
import dev.piko.ui.format.formatDurationMillis
import kotlin.math.abs

/**
 * 播放器左侧「标记」按钮展开的竖排面板：每条一个时间点 + 一张缩略图，点一下跳到那一刻。
 *
 * 图片有三个来源，按优先级退：打点时抓下的真图 → 雪碧图里覆盖该时刻的帧 → 胶片图标占位。
 * 所以即使这部片子没有可用的转码档（纯原画、本地文件），标记本身依然可用。
 */
@Composable
internal fun KeyframeStrip(
    marks: List<KeyframeMark>,
    currentPositionMillis: Long,
    mediaKey: String,
    imageStore: KeyframeImageStore?,
    frameAt: (Long) -> ImageBitmap?,
    frameRevision: Int,
    /** 云端补下图后加一，让已有标记重读一次文件。 */
    imageRevision: Int,
    onSeek: (Long) -> Unit,
    onRemove: (String) -> Unit,
    onAddCurrent: () -> Unit,
    modifier: Modifier = Modifier,
    maxHeight: Dp = 320.dp,
    /** 本机没有这张缩略图时点这条：播放器跳到该时间点并重新截一帧（为 null 时只做普通跳转）。 */
    onMissingImageTap: ((KeyframeMark) -> Unit)? = null,
    /** 列表滚动状态由调用方持有，收起再展开面板时能停在原来的位置。 */
    listState: LazyListState = rememberLazyListState(),
) {
    Surface(
        modifier = modifier.width(216.dp).heightIn(max = maxHeight),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        tonalElevation = 3.dp,
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = tr("标记", "Marks", "マーク", "마크", "標記"),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = marks.size.toString(),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                IconButton(onClick = onAddCurrent, modifier = Modifier.size(34.dp)) {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = tr("标记当前时间", "Mark current time", "現在の位置をマーク", "현재 위치 표시", "標記目前時間"),
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f))
            if (marks.isEmpty()) {
                Text(
                    text = tr(
                        "还没有标记。\n长按左侧按钮，或点上面的 +",
                        "No marks yet.\nLong-press the button, or tap +",
                        "マークはまだありません。\n左のボタンを長押し、または + をタップ",
                        "마크가 없습니다.\n왼쪽 버튼을 길게 누르거나 +를 탭하세요",
                        "還沒有標記。\n長按左側按鈕，或點上面的 +",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 16.dp),
                )
            } else {
                LazyColumn(state = listState, contentPadding = PaddingValues(vertical = 4.dp)) {
                    items(marks, key = { it.id }) { mark ->
                        KeyframeRow(
                            mark = mark,
                            mediaKey = mediaKey,
                            imageStore = imageStore,
                            frameAt = frameAt,
                            frameRevision = frameRevision,
                            imageRevision = imageRevision,
                            highlighted = abs(mark.positionMillis - currentPositionMillis) <= HIGHLIGHT_WINDOW_MILLIS,
                            onSeek = onSeek,
                            onRemove = onRemove,
                            onMissingImageTap = onMissingImageTap,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun KeyframeRow(
    mark: KeyframeMark,
    mediaKey: String,
    imageStore: KeyframeImageStore?,
    frameAt: (Long) -> ImageBitmap?,
    frameRevision: Int,
    imageRevision: Int,
    highlighted: Boolean,
    onSeek: (Long) -> Unit,
    onRemove: (String) -> Unit,
    onMissingImageTap: ((KeyframeMark) -> Unit)?,
) {
    // frameAt 每次重组都是新引用，放进 produceState 的键会把图反复重算，所以只留最新值
    val latestFrameAt by rememberUpdatedState(frameAt)
    // 本机存的图单独记一份：判断「这张图没了」要的是它，雪碧图兜底不能算数
    val stored by produceState<ImageBitmap?>(
        initialValue = null,
        mark.id,
        mark.hasImage,
        imageRevision,
        mediaKey,
        imageStore,
    ) {
        value = imageStore?.let { store -> runCatching { store.load(mediaKey, mark.id) }.getOrNull() }
    }
    // 本机有图就用本机的，没有才退回雪碧图；两个分开算，判断「有没有图」时不受雪碧图影响
    val fallback by produceState<ImageBitmap?>(
        initialValue = null,
        mark.id,
        mark.positionMillis,
        frameRevision,
        stored,
    ) {
        value = if (stored == null) runCatching { latestFrameAt(mark.positionMillis) }.getOrNull() else null
    }
    val image: ImageBitmap? = stored ?: fallback

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(
                if (highlighted) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f) else Color.Transparent,
            )
            .clickable {
                if (stored == null && onMissingImageTap != null) onMissingImageTap(mark) else onSeek(mark.positionMillis)
            }
            .padding(horizontal = 6.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .width(84.dp)
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(6.dp))
                .background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            val bitmap = image
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = Icons.Outlined.BookmarkBorder,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.45f),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = formatDurationMillis(mark.positionMillis, padHours = true),
                style = MaterialTheme.typography.labelLarge,
                fontSize = 13.sp,
            )
            Text(
                text = tr("点击跳转", "Tap to jump", "タップで移動", "탭하여 이동", "點擊跳轉"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = { onRemove(mark.id) }, modifier = Modifier.size(26.dp)) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = tr("删除标记", "Delete mark", "マークを削除", "마크 삭제", "刪除標記"),
                modifier = Modifier.size(15.dp),
            )
        }
    }
}

/** 当前播放位置落在标记附近（3 秒内）时高亮该条，方便边看边对。 */
private const val HIGHLIGHT_WINDOW_MILLIS = 3000L

package dev.piko.ui.screens.settings

import dev.piko.shared.i18n.tr

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.HighQuality
import androidx.compose.runtime.Composable
import dev.piko.data.auth.PlayerGestureDefaults

/** 播放画质档位名称：-1 是自动，0 是原画，其余是画面高度。 */
internal fun playbackQualityLabel(maxHeight: Int): String = when {
    maxHeight == PlayerGestureDefaults.PLAYBACK_AUTO_HEIGHT -> tr("自动", "Auto", "自動", "자동", "自動")
    maxHeight <= 0 -> tr("原画", "Original", "オリジナル", "원본", "原畫")
    else -> "${maxHeight}P"
}

/** 设置行的说明：自动说明随网速与倍速调节，原画照写，其余写成上限，读的人才知道片子没有这一档时会怎样。 */
internal fun playbackQualitySummary(maxHeight: Int): String = when {
    maxHeight == PlayerGestureDefaults.PLAYBACK_AUTO_HEIGHT -> tr(
        "自动（按网速与倍速调节）",
        "Auto (adapts to network & speed)",
        "自動（回線速度と倍速に応じて調整）",
        "자동 (네트워크 및 배속에 따라 조절)",
        "自動（依網速與倍速調節）",
    )
    maxHeight <= 0 -> tr("原画", "Original", "オリジナル", "원본", "原畫")
    else -> tr("不高于 ${maxHeight}P", "Up to ${maxHeight}P", "${maxHeight}P 以下", "최대 ${maxHeight}P", "不高於 ${maxHeight}P")
}

internal fun downloadQualitySummary(maxHeight: Int?): String =
    playbackQualitySummary((maxHeight ?: 0).coerceAtLeast(0))

/**
 * 画质上限的单选对话框，播放画质与默认下载画质共用固定档位（[PlayerGestureDefaults.MaxHeightChoices]）。
 * 仅在线播放画质通过 [showAutoOption] 额外提供首项「自动」（[PlayerGestureDefaults.PLAYBACK_AUTO_HEIGHT]）；
 * 给了 [unsetLabel] 时在各档之前多列一项「未设置」，选它回调 null。点选即生效并关闭。
 */
@Composable
internal fun PlaybackQualityDialog(
    maxHeight: Int?,
    onSelect: (Int?) -> Unit,
    onDismiss: () -> Unit,
    showAutoOption: Boolean = false,
    title: String = tr("播放画质", "Playback quality", "再生画質", "재생 화질", "播放畫質"),
    description: String = if (showAutoOption) {
        tr(
            "「自动」会按当前网速与倍速动态升降画质；选择原画或固定画质上限时不会自动切档。所选上限内没有对应档位时，会逐级选最接近的转码档（先找更低的，没有就找更高一档），完全没有转码时播放原画。可在播放时随时切换。",
            "Auto adapts quality to network throughput and playback speed. Original or a fixed cap never switches automatically; if no transcode matches the cap, the closest available transcode is used (lower first, then the next higher one), and Original only when there is no transcode at all. Switchable during playback.",
            "「自動」は回線速度と再生速度に応じて画質を自動調整します。オリジナルや上限を指定した場合は自動切替しません。上限に合う変換ストリームが無い場合は最も近い変換ストリームを選び（低い方を優先し、無ければ一段上の高い方）、変換ストリームが全く無い場合のみオリジナルを再生します。再生中も切り替え可能です。",
            "'자동'은 네트워크 속도와 재생 속도에 맞춰 화질을 조절합니다. 원본 또는 고정 한도를 선택하면 자동 전환되지 않습니다. 한도에 맞는 변환 화질이 없으면 가장 가까운 변환 화질을 선택하며(낮은 쪽 우선, 없으면 바로 위 화질), 변환 화질이 아예 없을 때만 원본을 재생합니다. 재생 중에도 변경할 수 있습니다.",
            "「自動」會依目前網速與倍速動態升降畫質；選擇原畫或固定上限時不會自動切換。所選上限內沒有對應檔位時，會逐級選最接近的轉碼檔（先找更低的，沒有就找更高一檔），完全沒有轉碼時播放原畫。可於播放時隨時切換。",
        )
    } else {
        tr("所选画质上限内没有对应档位时，先选更低的最高档，没有就选最接近的更高一档；完全没有转码时播放原画。可在播放时随时切换。", "If no transcode matches the selected cap, uses the highest lower one, or the closest higher one when none is lower; plays the original only when no transcode exists. Switchable during playback.", "選択した画質上限に合う変換ストリームが無い場合は、より低い最高のものを、無ければ最も近い一段上のものを使用し、変換ストリームが全く無い場合のみオリジナルを再生します。再生中も切り替え可能です。", "선택한 화질 한도에 맞는 변환 화질이 없으면 더 낮은 쪽 최고 화질을, 없으면 가장 가까운 한 단계 위 화질을 사용하며, 변환 화질이 전혀 없을 때만 원본을 재생합니다. 재생 중에도 변경할 수 있습니다.", "所選畫質上限內沒有對應檔位時，先選更低的最高檔，沒有就選最接近的更高一檔；完全沒有轉碼時播放原畫。可於播放時隨時切換。")
    },
    unsetLabel: String? = null,
) {
    val choices: List<Int?> = buildList {
        if (unsetLabel != null) add(null)
        if (showAutoOption) add(PlayerGestureDefaults.PLAYBACK_AUTO_HEIGHT)
        addAll(PlayerGestureDefaults.MaxHeightChoices)
    }
    SettingsChoiceDialog(
        icon = Icons.Outlined.HighQuality,
        title = title,
        description = description,
        onDismiss = onDismiss,
    ) {
        choices.forEach { choice ->
            SettingsChoiceOption(
                title = choice?.let(::playbackQualityLabel) ?: unsetLabel.orEmpty(),
                selected = choice == maxHeight,
                onClick = {
                    onSelect(choice)
                    onDismiss()
                },
            )
        }
    }
}

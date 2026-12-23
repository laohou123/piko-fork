package dev.piko.ui.screens.player

import androidx.compose.runtime.Immutable
import dev.piko.shared.media.player.AiSubtitleUiState
import dev.piko.shared.media.player.DriveSubtitleFile
import dev.piko.shared.media.player.KeyframeMark
import dev.piko.shared.media.player.OriginalSubtitleTrackInfo
import dev.piko.shared.media.player.SubToSubAlignmentUiState
import dev.piko.shared.media.player.SubtitleSaveActionKind
import dev.piko.shared.media.player.SubtitleStylePrefs
import dev.piko.shared.media.player.VadAlignmentUiState
import dev.piko.shared.media.subtitle.AlignmentCandidate
import dev.piko.shared.media.subtitle.ReferenceSubtitleOption
import dev.piko.shared.media.subtitle.SubtitleCalibrationSession
import dev.piko.shared.media.subtitle.SubtitleCueItem
import dev.piko.shared.media.subtitle.SubtitleRatePreset

/**
 * 控件层后半段的可选项按「功能块」打包传入。
 *
 * 原因：`MobilePlayerControls` 原先是一长串平铺参数（加上上游的字幕校准后超过 130 个），
 * 编译器生成的 `$changed` 位掩码和 R8 优化后的参数寄存器数会突破 ART 校验器上限，
 * 播放页一打开就抛 `VerifyError`。按功能收成几个不可变数据类，既保持调用处可读，
 * 也把参数数量压回安全范围。
 */

/** 字幕校准面板 / 自动对齐相关的状态与回调。 */
@Immutable
data class PlayerCalibrationUi(
    val calibrationSession: SubtitleCalibrationSession? = null,
    val saveActionKind: SubtitleSaveActionKind = SubtitleSaveActionKind.None,
    val isSavingSubtitle: Boolean = false,
    val onSaveOrExportSubtitle: (() -> Unit)? = null,
    val onResetCalibration: (() -> Unit)? = null,
    val calibrationCues: List<SubtitleCueItem> = emptyList(),
    val isLoadingCalibrationCues: Boolean = false,
    val availableReferenceSubtitles: List<ReferenceSubtitleOption> = emptyList(),
    val subToSubState: SubToSubAlignmentUiState = SubToSubAlignmentUiState(),
    val vadAlignmentState: VadAlignmentUiState = VadAlignmentUiState(),
    val onLoadCalibrationCues: () -> Unit = {},
    val onAlignSubtitleToCue: (SubtitleCueItem, Long?) -> Unit = { _, _ -> },
    val onAddSubtitleCalibrationAnchor: () -> Unit = {},
    val onRemoveSubtitleCalibrationAnchor: (Int) -> Unit = {},
    val onApplySubtitleRatePreset: (SubtitleRatePreset) -> Unit = {},
    val onRunSubToSubAlignment: (ReferenceSubtitleOption) -> Unit = {},
    val onRunVadAlignment: (Boolean) -> Unit = {},
    val onCancelVadAlignment: () -> Unit = {},
    val onApplyAlignmentCandidate: (AlignmentCandidate) -> Unit = {},
)

/** 关键帧标记：左侧悬浮按钮的长按打点与缩略图。 */
@Immutable
data class PlayerKeyframeUi(
    val keyframeMediaKey: String? = null,
    val keyframeMarks: List<KeyframeMark> = emptyList(),
    val keyframeImageRevision: Int = 0,
    val onAddKeyframe: (() -> Unit)? = null,
    val onRemoveKeyframe: ((String) -> Unit)? = null,
    /** 点了本机没有缩略图的标记：播放器跳到该时间点并重新截一帧补回去。为 null 时只做普通跳转。 */
    val onRestoreImage: ((KeyframeMark) -> Unit)? = null,
)

/** AI 字幕 / AI 翻译字幕 / 网盘字幕删除。 */
@Immutable
data class PlayerAiAndTranslateUi(
    val originalSubtitleHints: List<OriginalSubtitleTrackInfo> = emptyList(),
    val aiSubtitleState: AiSubtitleUiState = AiSubtitleUiState(),
    val onToggleAiSubtitles: ((Boolean) -> Unit)? = null,
    val onSelectAiSubtitleLanguage: ((String) -> Unit)? = null,
    val onToggleAiSubtitleOnDemand: ((Boolean) -> Unit)? = null,
    val onPausePlayback: (() -> Unit)? = null,
    val onResumePlayback: (() -> Unit)? = null,
    val subtitleTranslateCode: String? = null,
    val onTranslatedSubtitle: ((fileId: String, name: String) -> Unit)? = null,
    val driveSubtitleFiles: List<DriveSubtitleFile> = emptyList(),
    val onDeleteDriveSubtitle: ((fileId: String) -> Unit)? = null,
)

/** 在线字幕挂载、字幕延迟与字幕样式。 */
@Immutable
data class PlayerSubtitleOnlineUi(
    val subtitleDelayMillis: Long = 0L,
    val onSubtitleDelayChange: ((Long) -> Unit)? = null,
    val videoGcid: String? = null,
    val onMountOnlineSubtitle: ((forFileId: String, name: String, utf8Bytes: ByteArray, language: String?) -> Unit)? = null,
    val subtitleStyle: SubtitleStylePrefs = SubtitleStylePrefs.DEFAULT,
    val supportsVideoSubtitleStyle: Boolean = true,
    val onSubtitleStylePreview: ((SubtitleStylePrefs) -> Unit)? = null,
    val onSubtitleStyleChange: ((SubtitleStylePrefs) -> Unit)? = null,
)

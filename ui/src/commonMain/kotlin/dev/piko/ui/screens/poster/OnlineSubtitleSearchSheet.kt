package dev.piko.ui.screens.poster

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.piko.shared.i18n.tr
import dev.piko.shared.library.ScannedWorkFile
import dev.piko.shared.media.subtitle.DriveSubtitleSaveResult
import dev.piko.shared.media.subtitle.DriveSubtitleSaver
import dev.piko.shared.media.subtitle.SaveConflictStrategy
import dev.piko.shared.media.subtitle.SubtitleFormat
import dev.piko.shared.media.subtitle.SubtitleOrigin
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.components.PikoSheet
import dev.piko.ui.screens.player.OnlineSubtitlePanel
import kotlinx.coroutines.launch

/**
 * 作品详情页的「搜索字幕」：与播放器里共用上游 1.8.0 的 [OnlineSubtitlePanel]，
 * 搜迅雷 / SubtitleCat 并挑一份。详情页没有正在播放的轨道，所以这里不挂载，
 * 而是把选中的字幕按与播放器保存时相同的命名规则传回视频所在目录，之后从
 * 「网盘字幕」或再打开播放器就能用上。
 */
@Composable
fun OnlineSubtitleSearchSheet(
    file: ScannedWorkFile,
    onDismissRequest: () -> Unit,
) {
    val services = LocalPikoServices.current
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var resultMessage by remember { mutableStateOf<String?>(null) }
    var resultIsError by remember { mutableStateOf(false) }

    PikoSheet(
        onDismissRequest = onDismissRequest,
        sideSheetTitle = tr("在线搜索字幕", "Search subtitles online", "オンライン字幕検索", "온라인 자막 검색", "線上搜尋字幕"),
        maxHeightFraction = 0.85f,
    ) {
        Column(Modifier.weight(1f)) {
            val message = resultMessage
            when {
                saving -> StatusBanner(
                    text = tr("正在保存到网盘…", "Saving to Drive…", "ドライブに保存中…", "드라이브에 저장 중…", "正在儲存到雲端…"),
                    isError = false,
                )
                message != null -> StatusBanner(
                    text = message,
                    isError = resultIsError,
                    onDismiss = { resultMessage = null },
                )
            }
            OnlineSubtitlePanel(
                videoFileId = file.fileId,
                rawFileName = file.name,
                gcid = file.gcid,
                durationMillis = 0L,
                onMountSubtitle = { forFileId, name, utf8Bytes, language ->
                    if (saving) return@OnlineSubtitlePanel
                    saving = true
                    resultMessage = null
                    scope.launch {
                        val outcome = runCatching {
                            saveOnlineSubtitleToDrive(services, file, name, utf8Bytes, language)
                        }
                        saving = false
                        outcome.fold(
                            onSuccess = { result ->
                                when (result) {
                                    is DriveSubtitleSaveResult.Saved -> {
                                        resultIsError = false
                                        resultMessage = tr(
                                            "已保存到网盘：${result.fileName}",
                                            "Saved to Drive: ${result.fileName}",
                                            "ドライブに保存しました：${result.fileName}",
                                            "드라이브에 저장됨: ${result.fileName}",
                                            "已儲存到雲端：${result.fileName}",
                                        )
                                    }
                                    is DriveSubtitleSaveResult.SavedAsTempRenameFailed -> {
                                        resultIsError = false
                                        resultMessage = tr(
                                            "已上传，但未能改名为「${result.desiredName}」，当前文件名：${result.tempFileName}",
                                            "Uploaded, but could not rename to \"${result.desiredName}\"; current name: ${result.tempFileName}",
                                            "アップロードは完了しましたが「${result.desiredName}」に改名できませんでした。現在の名前：${result.tempFileName}",
                                            "업로드는 되었지만 \"${result.desiredName}\" 이름 변경에 실패했습니다. 현재 이름: ${result.tempFileName}",
                                            "已上傳，但無法改名為「${result.desiredName}」，目前檔名：${result.tempFileName}",
                                        )
                                    }
                                    is DriveSubtitleSaveResult.SavedAsTempTrashFailed -> {
                                        resultIsError = false
                                        resultMessage = tr(
                                            "已保存，但旧文件未能移入回收站",
                                            "Saved, but the old file could not be moved to trash",
                                            "保存しましたが、古いファイルをゴミ箱へ移動できませんでした",
                                            "저장되었지만 이전 파일을 휴지통으로 옮기지 못했습니다",
                                            "已儲存，但舊檔案未能移至資源回收筒",
                                        )
                                    }
                                    is DriveSubtitleSaveResult.Failed -> {
                                        resultIsError = true
                                        resultMessage = result.message
                                    }
                                }
                            },
                            onFailure = { error ->
                                resultIsError = true
                                resultMessage = error.message ?: tr(
                                    "保存字幕失败",
                                    "Failed to save subtitle",
                                    "字幕の保存に失敗しました",
                                    "자막 저장 실패",
                                    "儲存字幕失敗",
                                )
                            },
                        )
                    }
                },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

private suspend fun saveOnlineSubtitleToDrive(
    services: dev.piko.ui.PikoServices,
    file: ScannedWorkFile,
    subtitleName: String,
    utf8Bytes: ByteArray,
    language: String?,
): DriveSubtitleSaveResult {
    val client = services.clientManager.currentClient.value
        ?: return DriveSubtitleSaveResult.Failed(
            tr("账号未登录", "Not signed in", "ログインしていません", "로그인되어 있지 않습니다", "帳號未登入"),
        )
    val format = SubtitleFormat.fromFileName(subtitleName) ?: SubtitleFormat.SRT
    val desiredName = DriveSubtitleSaver.suggestedFileName(
        videoFileName = file.name,
        origin = SubtitleOrigin.Online,
        originalSubtitleName = subtitleName,
        detectedLanguage = language,
        format = format,
    )
    val locked = file.folderId in services.receivingActivity.exclusiveRoots(client.account)
    return services.driveSubtitleSaver.save(
        client = client,
        videoFileId = file.fileId,
        videoFileName = file.name,
        parentId = file.folderId,
        desiredFileName = desiredName,
        bakedBytes = utf8Bytes,
        conflictStrategy = SaveConflictStrategy.SaveAsNew,
        isTargetFolderLocked = locked,
    )
}

@Composable
private fun StatusBanner(
    text: String,
    isError: Boolean,
    onDismiss: (() -> Unit)? = null,
) {
    val container = if (isError) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val content = if (isError) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }
    Surface(
        color = container,
        contentColor = content,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                modifier = Modifier.weight(1f),
            )
            if (onDismiss != null) {
                IconButton(onClick = onDismiss, modifier = Modifier.size(24.dp)) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = tr("关闭提示", "Dismiss", "閉じる", "닫기", "關閉提示"),
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

package dev.piko.shared.data

import dev.piko.shared.media.player.KeyframeBackupIo
import dev.piko.shared.media.player.KeyframeCloudFile

/**
 * 把仓库的网盘能力裁成关键帧备份需要的几个动作。
 *
 * 目录固定放在根目录的 `.piko-marks/`（缩略图在它下面的 `thumbs/`），跟 Vault 清单一样是
 * 「看得见但不用管」的普通文件，官方客户端里就是一个装着 json 和截图的文件夹，删了也不影响视频本身。
 */
fun PikoDriveRepository.keyframeBackupIo(): KeyframeBackupIo {
    val repository = this
    return object : KeyframeBackupIo {
        override suspend fun ensureFolder(parentId: String?, name: String): String? =
            repository.createOrClaimFolder(parentId.orEmpty(), name).getOrNull()?.first

        override suspend fun findFolder(parentId: String?, name: String): String? =
            repository.listAllFiles(parentId.orEmpty()).getOrThrow()
                .firstOrNull { it.isFolder && it.name == name && !it.trashed }?.id

        override suspend fun list(folderId: String): List<KeyframeCloudFile> =
            repository.listAllFiles(folderId).getOrThrow()
                .filterNot { it.isFolder }
                .map { KeyframeCloudFile(fileId = it.id, name = it.name) }

        override suspend fun read(fileId: String): ByteArray = repository.readBytes(fileId).getOrThrow()

        override suspend fun upload(folderId: String, name: String, bytes: ByteArray): String =
            repository.uploadBytes(folderId, name, bytes).getOrThrow()

        override suspend fun delete(ids: List<String>) {
            repository.delete(ids).getOrThrow()
        }
    }
}

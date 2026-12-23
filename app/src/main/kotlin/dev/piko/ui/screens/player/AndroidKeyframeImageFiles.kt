package dev.piko.ui.screens.player

import dev.piko.shared.media.player.KeyframeImageFiles
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 关键帧缩略图文件在本机的位置，抓帧和云端备份共用一套命名，谁都不能各写一份。
 *
 * 存 filesDir/keyframes/<媒体>/<标记>.jpg：一张约 20–30 KB，跟播放缓存无关，清缓存不会带走。
 */
internal object KeyframeImagePaths {
    fun file(filesDir: File, mediaKey: String, markId: String): File =
        File(File(File(filesDir, "keyframes"), safeName(mediaKey)), "${safeName(markId)}.jpg")

    /**
     * 按标记 id 在所有媒体目录里兜底找图：旧版本（1.7.6/1.7.7）按 gcid 建目录存过缩略图，
     * 主键换成 fileId 后主路径下找不到，但文件还在 keyframes 根目录的某个子目录里。
     * 读图与上传备份都要认它，否则这些旧点的图永远传不上云端。
     */
    fun findByMarkId(filesDir: File, markId: String): File? {
        val name = "${safeName(markId)}.jpg"
        val root = File(filesDir, "keyframes")
        return root.listFiles()?.asSequence()
            ?.mapNotNull { dir -> File(dir, name).takeIf { it.isFile } }
            ?.firstOrNull()
    }

    /** 媒体标识和标记 id 都可能带斜杠、冒号，落到文件名前统一换掉；超长取哈希尾巴。 */
    fun safeName(raw: String): String {
        val cleaned = raw.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }.joinToString("")
        return if (cleaned.length <= 64) cleaned else cleaned.take(48) + "_" + cleaned.hashCode().toUInt().toString(16)
    }
}

/**
 * 给备份用的文件读写：只碰磁盘，不碰画面。抓帧仍由 [AndroidKeyframeImageStore] 负责。
 *
 * 换机后从网盘把图拉回来也写在这里，所以能和播放器打的点、详情页读的图无缝对上。
 */
internal class AndroidKeyframeImageFiles(private val filesDir: File) : KeyframeImageFiles {

    override suspend fun read(mediaKey: String, markId: String): ByteArray? = withContext(Dispatchers.IO) {
        val file = KeyframeImagePaths.file(filesDir, mediaKey, markId).takeIf { it.isFile }
            ?: KeyframeImagePaths.findByMarkId(filesDir, markId)
            ?: return@withContext null
        runCatching { file.readBytes() }.getOrNull()
    }

    override suspend fun write(mediaKey: String, markId: String, bytes: ByteArray) {
        withContext(Dispatchers.IO) {
            val file = KeyframeImagePaths.file(filesDir, mediaKey, markId)
            file.parentFile?.mkdirs()
            // 先写临时文件再改名：中途被打断不会留下半张坏图
            val temp = File(file.parentFile, file.name + ".part")
            temp.writeBytes(bytes)
            if (!temp.renameTo(file)) {
                file.writeBytes(bytes)
                temp.delete()
            }
        }
    }

    override suspend fun contains(mediaKey: String, markId: String): Boolean = withContext(Dispatchers.IO) {
        KeyframeImagePaths.file(filesDir, mediaKey, markId).isFile ||
            KeyframeImagePaths.findByMarkId(filesDir, markId) != null
    }

    override suspend fun isUsable(bytes: ByteArray): Boolean = withContext(Dispatchers.IO) {
        !KeyframeImageQuality.looksBlank(bytes)
    }

    override suspend fun delete(mediaKey: String, markId: String) {
        withContext(Dispatchers.IO) {
            runCatching { KeyframeImagePaths.file(filesDir, mediaKey, markId).delete() }
            runCatching { KeyframeImagePaths.findByMarkId(filesDir, markId)?.delete() }
        }
    }
}

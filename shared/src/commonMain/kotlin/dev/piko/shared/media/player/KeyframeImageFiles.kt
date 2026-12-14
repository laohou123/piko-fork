package dev.piko.shared.media.player

/**
 * 缩略图文件的本机读写，供云端备份把图传上去、换机后拉回来。
 *
 * 只碰文件，不管画面：抓帧仍由各端的播放器实现（见 ui-player 的 `KeyframeImageStore`）。
 * 目录与命名必须和抓帧那边保持一致，否则刚传上去的图在本机又找不到。
 */
interface KeyframeImageFiles {
    suspend fun read(mediaKey: String, markId: String): ByteArray?

    suspend fun write(mediaKey: String, markId: String, bytes: ByteArray)

    /** 本机是否已有这张图。命中就不必再下载，也不会重复上传。 */
    suspend fun contains(mediaKey: String, markId: String): Boolean
}

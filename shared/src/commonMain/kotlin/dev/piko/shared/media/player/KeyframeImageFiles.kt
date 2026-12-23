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

    /**
     * 这份图片内容是否可用。旧版本在画面没出来时误存/误传过全黑截图，
     * 各端按自己的图片解码能力检查；默认都算可用（测试与没有解码能力的端）。
     */
    suspend fun isUsable(bytes: ByteArray): Boolean = true

    /** 删掉本机这张图（发现是黑图时丢弃，等重新获取）。默认什么都不做。 */
    suspend fun delete(mediaKey: String, markId: String) {}
}

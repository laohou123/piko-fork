package dev.piko.ui.screens.player

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.piko.shared.log.PikoLog
import java.io.File
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * Android 端的关键帧缩略图：打点时对正在播放的 SurfaceView 做一次 PixelCopy，缩到 480 宽存 JPEG。
 *
 * 用抓当前帧而不是「seek 过去再抓」：后者会打断播放、远程流还要重新缓冲，画面也会闪。
 * 抓不到（听视频模式、Surface 未就绪、截屏受限）就返回 null，标记照记，面板退回雪碧图。
 *
 * 存 filesDir/keyframes/<媒体>/<标记>.jpg：一张约 20–30 KB，一百个标记最多 3 MB。
 * 这份文件跟播放缓存无关，清理缓存不会带走它。
 */
internal class AndroidKeyframeImageStore(
    private val filesDir: File,
    private val surfaceView: () -> SurfaceView?,
) : KeyframeImageStore {

    override suspend fun capture(mediaKey: String, markId: String, positionMillis: Long): ImageBitmap? {
        val view = surfaceView() ?: return null
        val frame = withContext(Dispatchers.Main.immediate) { copyFrame(view) } ?: return null
        val scaled = scaleDown(frame)
        return withContext(Dispatchers.IO) {
            runCatching {
                val file = fileFor(mediaKey, markId).apply { parentFile?.mkdirs() }
                file.outputStream().use { out -> scaled.compress(Bitmap.CompressFormat.JPEG, 82, out) }
                scaled.asImageBitmap()
            }.onFailure {
                PikoLog.w(TAG, "关键帧截图保存失败 mark=$markId", it)
            }.getOrNull()
        }
    }

    override suspend fun load(mediaKey: String, markId: String): ImageBitmap? = withContext(Dispatchers.IO) {
        // 标记的存储主键从 gcid 换成了 fileId，早期存下的图还在 gcid 目录里；
        // 文件名就是标记 id，所以主路径找不到时按 id 兜底扫一遍（最多百来个目录，只发生一次）。
        val file = fileFor(mediaKey, markId).takeIf { it.isFile } ?: findByMarkId(markId)
        if (file == null) return@withContext null
        runCatching { BitmapFactory.decodeFile(file.path)?.asImageBitmap() }
            .onFailure { PikoLog.w(TAG, "关键帧截图读取失败 mark=$markId", it) }
            .getOrNull()
    }

    override fun delete(mediaKey: String, markId: String) {
        runCatching { fileFor(mediaKey, markId).delete() }
        // 老 key 目录里的同一张也一起清掉，免得换回旧版本时又冒出来
        runCatching { findByMarkId(markId)?.delete() }
    }

    /** 在所有媒体目录里找这个标记的图。 */
    private fun findByMarkId(markId: String): File? {
        val name = "${KeyframeImagePaths.safeName(markId)}.jpg"
        val root = File(filesDir, "keyframes")
        return root.listFiles()?.asSequence()
            ?.mapNotNull { dir -> File(dir, name).takeIf { it.isFile } }
            ?.firstOrNull()
    }

    private suspend fun copyFrame(view: SurfaceView): Bitmap? = suspendCancellableCoroutine { cont ->
        val width = view.width
        val height = view.height
        if (width <= 0 || height <= 0 || !view.isAttachedToWindow) {
            cont.resume(null)
            return@suspendCancellableCoroutine
        }
        val bitmap = runCatching {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: run {
            cont.resume(null)
            return@suspendCancellableCoroutine
        }
        // 打点后立刻切走（换片、退出播放器）时协程会被取消，这张 ARGB 全屏图不回收就是几十 MB
        cont.invokeOnCancellation { bitmap.recycle() }
        // PixelCopy 要求在主线程发起，回调也回到主线程
        runCatching {
            PixelCopy.request(
                view,
                bitmap,
                { result ->
                    if (result == PixelCopy.SUCCESS) {
                        cont.resume(bitmap)
                    } else {
                        bitmap.recycle()
                        cont.resume(null)
                    }
                },
                Handler(Looper.getMainLooper()),
            )
        }.onFailure {
            PikoLog.w(TAG, "PixelCopy 失败", it)
            bitmap.recycle()
            if (cont.isActive) cont.resume(null)
        }
    }

    private fun scaleDown(source: Bitmap): Bitmap {
        val targetWidth = THUMBNAIL_WIDTH
        if (source.width <= targetWidth) return source
        val targetHeight = (source.height.toLong() * targetWidth / source.width).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(source, targetWidth, targetHeight, true)
        if (scaled !== source) source.recycle()
        return scaled
    }

    private fun fileFor(mediaKey: String, markId: String): File =
        KeyframeImagePaths.file(filesDir, mediaKey, markId)

    private companion object {
        const val TAG = "Keyframes"
        const val THUMBNAIL_WIDTH = 480
    }
}

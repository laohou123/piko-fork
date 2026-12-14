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
        val file = fileFor(mediaKey, markId)
        if (!file.isFile) return@withContext null
        runCatching { BitmapFactory.decodeFile(file.path)?.asImageBitmap() }
            .onFailure { PikoLog.w(TAG, "关键帧截图读取失败 mark=$markId", it) }
            .getOrNull()
    }

    override fun delete(mediaKey: String, markId: String) {
        runCatching { fileFor(mediaKey, markId).delete() }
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
        File(File(File(filesDir, "keyframes"), safeName(mediaKey)), "${safeName(markId)}.jpg")

    /** 媒体标识可能是 fileId（含斜杠、冒号），落到文件名前统一换掉；超长取哈希尾巴。 */
    private fun safeName(raw: String): String {
        val cleaned = raw.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }.joinToString("")
        return if (cleaned.length <= 64) cleaned else cleaned.take(48) + "_" + cleaned.hashCode().toUInt().toString(16)
    }

    private companion object {
        const val TAG = "Keyframes"
        const val THUMBNAIL_WIDTH = 480
    }
}

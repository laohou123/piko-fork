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
    /** 优先用 mpv 自己输出当前帧；没有 mpv 时退回对 SurfaceView 做 PixelCopy。 */
    private val mpvScreenshot: (suspend (File) -> Boolean)? = null,
) : KeyframeImageStore {

    override suspend fun capture(mediaKey: String, markId: String, positionMillis: Long): ImageBitmap? {
        // 优先向 mpv 要当前帧：SurfaceView 的 PixelCopy 在部分机型上会拿到全黑画面，
        // 而且画面还没合成上屏时也拿不到新帧。mpv 给不出可用帧时再退回 PixelCopy。
        val frame = captureFromMpv(markId) ?: captureFromSurface() ?: return null
        val scaled = scaleDown(frame)
        if (KeyframeImageQuality.looksBlank(scaled)) {
            // 刚 seek/刚起播时 SurfaceView 还没画出新帧，PixelCopy 会拿到纯黑画面：
            // 不能把黑图存下来当作截图，返回 null 让调用方等画面到位后重试
            scaled.recycle()
            PikoLog.d(TAG, "关键帧截图疑似黑屏，放弃保存 mark=$markId")
            return null
        }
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

    /** 让 mpv 把当前显示的帧写到临时文件再读回来；写不出、解不开或疑似黑屏都返回 null。 */
    private suspend fun captureFromMpv(markId: String): Bitmap? {
        val screenshot = mpvScreenshot ?: return null
        val dir = File(filesDir, "keyframes").apply { mkdirs() }
        val temp = File(dir, ".shot-${KeyframeImagePaths.safeName(markId)}-${System.nanoTime()}.jpg")
        return try {
            if (!screenshot(temp)) {
                PikoLog.d(TAG, "mpv 关键帧截图未产出文件，退回 SurfaceView 拷贝 mark=$markId")
                return null
            }
            val bitmap = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(temp.path) } ?: return null
            if (KeyframeImageQuality.looksBlank(bitmap)) {
                bitmap.recycle()
                PikoLog.d(TAG, "mpv 关键帧截图疑似黑屏 mark=$markId")
                return null
            }
            bitmap
        } finally {
            withContext(Dispatchers.IO) { temp.delete() }
        }
    }

    private suspend fun captureFromSurface(): Bitmap? {
        val view = surfaceView() ?: return null
        return withContext(Dispatchers.Main.immediate) { copyFrame(view) }
    }

    override suspend fun load(mediaKey: String, markId: String): ImageBitmap? = withContext(Dispatchers.IO) {
        // 标记的存储主键从 gcid 换成了 fileId，早期存下的图还在 gcid 目录里；
        // 文件名就是标记 id，所以主路径找不到时按 id 兜底扫一遍（最多百来个目录，只发生一次）。
        val file = fileFor(mediaKey, markId).takeIf { it.isFile } ?: KeyframeImagePaths.findByMarkId(filesDir, markId)
        if (file == null) return@withContext null
        val bitmap = runCatching { BitmapFactory.decodeFile(file.path) }
            .onFailure { PikoLog.w(TAG, "关键帧截图读取失败 mark=$markId", it) }
            .getOrNull() ?: return@withContext null
        // 旧版本（1.8.3/1.8.4）在画面没出来时抓过全黑图：当没图处理，界面走占位/雪碧图，
        // 点击后重新向云端核对或重截一张，不让黑图冒充有效缩略图
        if (KeyframeImageQuality.looksBlank(bitmap)) {
            bitmap.recycle()
            PikoLog.d(TAG, "忽略黑屏缩略图 mark=$markId")
            return@withContext null
        }
        bitmap.asImageBitmap()
    }

    override fun delete(mediaKey: String, markId: String) {
        runCatching { fileFor(mediaKey, markId).delete() }
        // 老 key 目录里的同一张也一起清掉，免得换回旧版本时又冒出来
        runCatching { KeyframeImagePaths.findByMarkId(filesDir, markId)?.delete() }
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

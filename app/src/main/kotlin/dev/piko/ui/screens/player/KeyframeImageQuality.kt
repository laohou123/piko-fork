package dev.piko.ui.screens.player

import android.graphics.Bitmap
import android.graphics.BitmapFactory

/**
 * 关键帧缩略图内容是否像一张「黑屏废图」。
 *
 * 旧版本在画面还没出来时抓过帧，存下/传上去的是全黑图；这种图看起来像有图，其实没用，
 * 读的时候当没图、下载的时候当云端没有，才能重新截一张补上。
 *
 * 判定很保守：几乎整张都接近纯黑（亮度 > 24 的采样点不到 1%）才算废图，
 * 正常夜景画面有小面积亮部或细节就会放行，不会误删真截图。
 */
internal object KeyframeImageQuality {
    private const val DARK_CHANNEL = 24

    fun looksBlank(bitmap: Bitmap): Boolean {
        val stepX = maxOf(1, bitmap.width / 32)
        val stepY = maxOf(1, bitmap.height / 18)
        var total = 0
        var lit = 0
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val color = bitmap.getPixel(x, y)
                val r = (color shr 16) and 0xFF
                val g = (color shr 8) and 0xFF
                val b = color and 0xFF
                total++
                if (maxOf(r, g, b) > DARK_CHANNEL) lit++
                x += stepX
            }
            y += stepY
        }
        return total == 0 || lit * 100 < total
    }

    /** 解码失败（坏文件）也算不可用，调用方会当作没图重新获取。 */
    fun looksBlank(bytes: ByteArray): Boolean {
        val bitmap = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull() ?: return true
        return try {
            looksBlank(bitmap)
        } finally {
            bitmap.recycle()
        }
    }
}

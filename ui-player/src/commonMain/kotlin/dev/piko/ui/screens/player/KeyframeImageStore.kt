package dev.piko.ui.screens.player

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap

/**
 * 关键帧缩略图的抓取与存取。
 *
 * 打点那一刻画面就在渲染层里，直接拷一帧存成 JPEG 比重开一次解码快得多，也不耗流量；
 * 不支持抓帧的平台（桌面、iOS 首版）不提供实现，面板会退回雪碧图与时间码占位。
 */
interface KeyframeImageStore {
    /** 抓当前画面并落盘，返回可显示的图；抓不到返回 null（调用方仍会记下时间点）。 */
    suspend fun capture(mediaKey: String, markId: String, positionMillis: Long): ImageBitmap?

    /** 读回已经存下的缩略图。 */
    suspend fun load(mediaKey: String, markId: String): ImageBitmap?

    fun delete(mediaKey: String, markId: String)
}

/** 当前平台的缩略图存取；为 null 时面板只用雪碧图。 */
val LocalKeyframeImageStore = compositionLocalOf<KeyframeImageStore?> { null }

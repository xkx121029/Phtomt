// 本文件里的数字多为设备指令码、位数与毫秒阈值，语义已在紧邻上下文标注，整文件豁免 MagicNumber
@file:Suppress("MagicNumber")
package com.phoneagent.core.ai

import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/**
 * 截图 → `data:image/jpeg;base64,...` 编码，带「最近一张」单槽缓存。
 *
 * 同一步里同一张图会被用到多次（自动描述、hint 定位、发主模型），
 * 而 scale + JPEG + Base64 是纯 CPU 开销；不做缓存就是同一张图编码三遍。
 */
internal class AiImageEncoder {

    /**
     * 同一张截图的 base64 单槽缓存。
     *
     * 同一步里同一张图会被用到多次（每步自动描述、hint 定位、发主模型），而 scale+JPEG+Base64
     * 是纯 CPU 开销：不做缓存就是同一张图编码三遍。这里只留"最近一张"，因为决策链路天然是
     * 一张图走完（用完即换下一个截图对象），多槽反而要处理淘汰。
     */
    private var cachedImageSrc: Bitmap? = null
    private var cachedImageB64: String? = null

    /**
     * 每步开头清一次：截图对象用完会被回收，避免跨步持有一份指向已回收位图的缓存。
     *
     * 只清「已回收」的缓存：观察段刚预取编码好的当前截图不能被决策段开头这一下清掉，
     * 否则预取白做、网络请求前还要再编码一遍。未回收的旧图会在下一张图编码时被单槽替换。
     */
    @Synchronized
    fun clearImageCache() {
        if (cachedImageSrc?.isRecycled != false) {
            cachedImageSrc = null
            cachedImageB64 = null
        }
    }

    /**
     * 预取编码：把 scale + JPEG + Base64 的纯 CPU 开销提前到后台线程，
     * 与提示词拼装/记忆检索/文档检索并行；网络请求发出时 [base64Image] 直接命中缓存。
     * 失败静默（真正发请求时还会再编码一次，不影响正确性）。
     */
    suspend fun prefetch(bitmap: Bitmap) {
        withContext(Dispatchers.Default) {
            runCatching { base64Image(bitmap) }
        }
    }

    /** 同步编码（带单槽缓存）；与 [prefetch] 互斥，避免同一张图被并发编码两遍 */
    @Synchronized
    internal fun base64Image(bitmap: Bitmap): String {
        // 引用相等而非 equals：只认"就是这张对象"，避免同尺寸不同内容的两张图互相串；
        // isRecycled 守卫：位图被回收后必须重新编码，不能把旧字符串再交出去
        if (cachedImageSrc === bitmap && !bitmap.isRecycled) {
            cachedImageB64?.let { return it }
        }
        val scaled = scaleBitmap(bitmap, 1024)
        val stream = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 80, stream)
        val bytes = stream.toByteArray()
        val result = "data:image/jpeg;base64,${Base64.encodeToString(bytes, Base64.NO_WRAP)}"
        // 若产生了缩放副本，用完即回收，避免原生内存泄漏
        if (scaled !== bitmap) scaled.recycle()
        cachedImageSrc = bitmap
        cachedImageB64 = result
        return result
    }

    /** 等比缩放截图，避免超出模型限制 */
    private fun scaleBitmap(src: Bitmap, maxDim: Int): Bitmap {
        val w = src.width
        val h = src.height
        val max = maxOf(w, h)
        if (max <= maxDim) return src
        val scale = maxDim.toFloat() / max
        return Bitmap.createScaledBitmap(src, (w * scale).toInt(), (h * scale).toInt(), true)
    }
}

package com.pagehop.reader.pdf

import android.graphics.Bitmap
import android.util.LruCache
import com.pagehop.reader.data.CropMath
import com.pagehop.reader.data.CropRect
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

/**
 * 一页的渲染结果。
 * @param crop 显示用的裁剪框（已含留白）
 * @param content 检测出来的正文框（未加留白），用于回写缓存
 */
data class RenderedPage(
    val bitmap: Bitmap,
    val crop: CropRect?,
    val content: CropRect?,
    val aspect: Float,
)

/**
 * PDF 渲染调度：pdfium 全局有锁，所有渲染串行放在一个后台线程里做，
 * 主线程只拿结果。位图用按字节计量的 LruCache 缓存。
 */
object RenderEngine {

    val dispatcher: CoroutineDispatcher =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "pdfium-render").apply { priority = Thread.NORM_PRIORITY - 1 }
        }.asCoroutineDispatcher()

    /**
     * 位图缓存按可用堆的 1/4 给，上限 192MB。
     * 固定 96MB 在 12GB 机器上只装得下 10 页，快速翻两屏就全被挤出去、又得重渲染。
     */
    private val cache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 4)
            .coerceIn(96L * 1024 * 1024, 192L * 1024 * 1024)
            .toInt(),
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val thumbCache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /**
     * 载入一页。
     *
     * @param cropHint 已知的显示裁剪框；null 表示未知
     * @param analyze 是否先单独渲染一张低分辨率图来检测正文框（能得到更清晰的正片，
     *                因为可以按检测出的框反推渲染宽度）；代价是多渲染一次
     * @param analyzeInline 直接从这次渲染的位图上检测正文框 —— 只渲染一次。
     *                给"滑动中的占位图"用：那时页面本来就要渲染一次，再单独测一遍
     *                等于让渲染线程的活翻倍，快速滑动就卡了
     * @param pad 留白比例（页面尺寸的百分比）
     */
    suspend fun loadPage(
        doc: PdfDoc,
        docId: String,
        page: Int,
        screenWidth: Int,
        cropHint: CropRect?,
        analyze: Boolean,
        pad: Float,
        analyzeInline: Boolean = false,
    ): RenderedPage? {
        // 先在调用线程同步查一次缓存：命中就直接返回，**不排队**。
        // 渲染线程只有一条，正在渲染一页要 40~130ms；之前连缓存命中都要排进那条队列，
        // 翻回看过的页也要等一百多毫秒，滑起来就是一顿一顿的。
        if (!analyze && cropHint != null) {
            val c = cropHint
            val contentW = c.w.coerceIn(0.3f, 1f)
            val wanted = (screenWidth / contentW).toInt()
                .coerceIn(screenWidth, (screenWidth * 1.55f).toInt())
            val bucket = (wanted / 16) * 16
            val key = cacheKey(docId, page, bucket, pad)
            cache.get(key)?.let { bmp ->
                val aspect = (bmp.height.toFloat() / bmp.width.toFloat()) * (c.h / c.w)
                return RenderedPage(bmp, c, null, aspect)
            }
        }
        return withContext(dispatcher) {
            try {
                var display = cropHint
                var content: CropRect? = null

                if (analyze) {
                    content = analyzeCrop(doc, page)
                    display = content?.let { CropMath.expand(it, pad) } ?: CropRect.FULL
                }

                val c = display ?: CropRect.FULL
                val contentW = c.w.coerceIn(0.3f, 1f)

                // 裁边之后正文要铺满屏宽，所以按比例反向放大渲染分辨率
                val wanted = (screenWidth / contentW).toInt()
                    .coerceIn(screenWidth, (screenWidth * 1.55f).toInt())
                val bucket = (wanted / 16) * 16

                // 留白比例会影响最终裁剪框，缓存键要带上，否则改留白不生效
                val key = cacheKey(docId, page, bucket, pad)
                val bmp = cache.get(key) ?: doc.render(page, bucket)?.also { cache.put(key, it) }
                    ?: return@withContext null

                var shown = c
                if (analyzeInline) {
                    val found = detectFromBitmap(bmp)
                    if (found != null) {
                        content = found
                        shown = CropMath.expand(found, pad)
                    }
                }

                val aspect = (bmp.height.toFloat() / bmp.width.toFloat()) * (shown.h / shown.w)
                RenderedPage(bmp, shown, content, aspect)
            } catch (e: Throwable) {
                null
            }
        }
    }

    private fun cacheKey(docId: String, page: Int, bucket: Int, pad: Float): String =
        "$docId#$page#$bucket#${(pad * 1000).toInt()}"

    /**
     * 只查缓存，不渲染：这一页有没有现成的全分辨率位图？
     * 快速滑动时先问一句，有就直接显示清晰图，别先摆一张 50% 的占位图让人等。
     */
    fun cachedPage(docId: String, page: Int, screenWidth: Int, cropHint: CropRect?, pad: Float): Bitmap? {
        val c = cropHint ?: CropRect.FULL
        val contentW = c.w.coerceIn(0.3f, 1f)
        val wanted = (screenWidth / contentW).toInt()
            .coerceIn(screenWidth, (screenWidth * 1.55f).toInt())
        val bucket = (wanted / 16) * 16
        return cache.get(cacheKey(docId, page, bucket, pad))
    }

    /**
     * 只做"正文框检测"（低分辨率渲染），不产出整页位图。
     * 横向翻页开书时用它先测一页，给整本书定一个统一的裁边框。
     */
    suspend fun detectContent(doc: PdfDoc, page: Int): CropRect? = withContext(dispatcher) {
        runCatching { analyzeCrop(doc, page) }.getOrNull()
    }

    suspend fun thumb(doc: PdfDoc, docId: String, page: Int, width: Int): Bitmap? =
        withContext(dispatcher) {
            val key = "$docId#$page#t$width"
            thumbCache.get(key) ?: doc.render(page, width)?.also { thumbCache.put(key, it) }
        }

    suspend fun pageAspects(doc: PdfDoc): FloatArray = withContext(dispatcher) {
        val n = doc.pageCount
        val out = FloatArray(n) { 1.4142f }
        for (i in 0 until n) {
            out[i] = try { doc.pageAspect(i) } catch (e: Exception) { 1.4142f }
        }
        out
    }

    /**
     * 就着已经渲染好的位图检测正文框。
     * 像素缓冲复用（渲染只有这一条线程）：滑动时每页都要检测，
     * 每页新开一个几百 KB~1.6MB 的 IntArray 会把 GC 压上来，表现就是滑动发涩。
     */
    private var scratchPixels = IntArray(0)

    private fun detectFromBitmap(bmp: Bitmap): CropRect? {
        val w = bmp.width
        val h = bmp.height
        if (w < 16 || h < 16) return null
        val need = w * h
        if (scratchPixels.size < need) scratchPixels = IntArray(need)
        return runCatching {
            bmp.getPixels(scratchPixels, 0, w, 0, 0, w, h)
            CropDetector.detect(scratchPixels, w, h)
        }.getOrNull()
    }

    /** 低分辨率检测正文框；失败返回 null（表示这本页不裁） */
    private fun analyzeCrop(doc: PdfDoc, page: Int): CropRect? {
        val small = doc.render(page, 360) ?: return null
        return try {
            val r = CropDetector.detect(small)
            r
        } finally {
            if (!small.isRecycled) small.recycle()
        }
    }
}

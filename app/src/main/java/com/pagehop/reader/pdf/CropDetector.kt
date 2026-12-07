package com.pagehop.reader.pdf

import android.graphics.Bitmap
import com.pagehop.reader.data.CropRect

/**
 * 从渲染好的图里找出**正文**的边界（扫描件没有文字层，只能靠像素）。
 *
 * 只返回正文框本身，不带留白 —— 留白由 [com.pagehop.reader.data.CropMath] 统一处理，
 * 这样"裁得紧不紧"可以单独调，不用动检测逻辑。
 */
object CropDetector {

    private const val DARK_THRESHOLD = 205

    fun detect(bmp: Bitmap): CropRect? {
        val w = bmp.width
        val h = bmp.height
        if (w < 16 || h < 16) return null
        val px = IntArray(w * h)
        return try {
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            detect(px, w, h)
        } catch (e: Exception) {
            null
        }
    }

    /** 纯计算版本（不碰 Bitmap），方便单元测试 */
    fun detect(px: IntArray, w: Int, h: Int): CropRect? {
        if (w < 16 || h < 16 || px.size < w * h) return null

        val rowCount = IntArray(h)
        val colCount = IntArray(w)

        var y = 0
        while (y < h) {
            val base = y * w
            var x = 0
            while (x < w) {
                val c = px[base + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val lum = (r * 77 + g * 150 + b * 29) shr 8
                if (lum < DARK_THRESHOLD) {
                    rowCount[y]++
                    colCount[x]++
                }
                x++
            }
            y++
        }

        // 一行/一列至少要这么多暗像素才算"有内容"，否则当成扫描噪点
        val rowMin = maxOf(3, w / 150)
        val colMin = maxOf(3, h / 150)

        // 扫描件常常在紧贴页边的地方有一条 1~3px 的边框线/阴影，它整列（整行）都是暗的，
        // 按"第一个有内容的列"来算，左边就永远裁不掉（用户看到的就是"这页左边留白没裁"）。
        // 判据：**贴边**（前 2%）且**几乎整条都是暗的**才算边框线，跳过继续找；
        // 正文贴着边的图（满幅插画）不会被误跳。
        val edgeX = maxOf(2, (w * 0.02f).toInt())
        val edgeY = maxOf(2, (h * 0.02f).toInt())

        fun firstContent(count: IntArray, size: Int, min: Int, full: Int, edge: Int, forward: Boolean): Int {
            var i = if (forward) 0 else size - 1
            while (i in 0 until size) {
                if (count[i] >= min) {
                    val nearEdge = if (forward) i < edge else i >= size - edge
                    // 贴边那一小段：要"够密"才算正文。
                    // 扫描件的边框线/阴影、装订孔、上一页透过来的一点墨，都是贴边的稀疏暗像素，
                    // 只按"这一列有几个暗点"算，它们就足够把左边顶到 0（留白永远裁不掉）。
                    if (nearEdge && count[i] < full * 0.15f) {
                        i += if (forward) 1 else -1
                        continue
                    }
                    return i
                }
                i += if (forward) 1 else -1
            }
            return -1
        }

        val top = firstContent(rowCount, h, rowMin, w, edgeY, forward = true)
        val bottom = firstContent(rowCount, h, rowMin, w, edgeY, forward = false)
        val left = firstContent(colCount, w, colMin, h, edgeX, forward = true)
        val right = firstContent(colCount, w, colMin, h, edgeX, forward = false)
        // 整页空白（封面、纯图页）或者异常
        if (top < 0 || bottom < 0 || left < 0 || right < 0) return null

        // 只留一点点安全边，防止把字脚/笔画切掉；真正的留白在 CropMath 里加
        val padX = maxOf(1, (w * 0.005f).toInt())
        val padY = maxOf(1, (h * 0.005f).toInt())

        val l = ((left - padX).coerceAtLeast(0)).toFloat() / w
        val t = ((top - padY).coerceAtLeast(0)).toFloat() / h
        val r = ((right + padX).coerceAtMost(w - 1)).toFloat() / w
        val b = ((bottom + padY).coerceAtMost(h - 1)).toFloat() / h

        // 检测到的正文太小，可能只是页面上一个图案/页码，不可信
        if (r - l < 0.3f || b - t < 0.3f) return null

        return CropRect(l, t, r, b)
    }
}

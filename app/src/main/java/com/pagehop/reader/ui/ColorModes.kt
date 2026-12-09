package com.pagehop.reader.ui

import android.graphics.ColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import com.pagehop.reader.data.ColorModeKey

/**
 * 颜色模式全部做成绘制时的 ColorFilter：位图只渲染一次，
 * 切换模式不重新解码、不占额外内存，扫描件也一样生效。
 *
 * [active] 是"当前主题"的唯一来源。页面在 onDraw 时读它，而不是在绑定时被写死，
 * 这样滚出屏幕、被 RecyclerView 缓存起来又复用的页面也不会残留旧主题
 * （之前切主题后"下一页的下一页"还是旧色，就是这个原因）。
 */
object ColorModes {

    @Volatile
    var active: ColorModeKey = ColorModeKey.NORMAL

    private val NIGHT = ColorMatrix(
        floatArrayOf(
            -1f, 0f, 0f, 0f, 255f,
            0f, -1f, 0f, 0f, 255f,
            0f, 0f, -1f, 0f, 255f,
            0f, 0f, 0f, 1f, 0f,
        )
    )

    /**
     * 夜间柔和：先反色，再把亮度压回中间灰。
     * 纸（255）→ 57（深灰底），墨（0）→ 198（浅灰字），对比度从 1:∞ 降到约 1:3.4。
     */
    private val NIGHT_SOFT = ColorMatrix(
        floatArrayOf(
            -0.55f, 0f, 0f, 0f, 197.85f,
            0f, -0.55f, 0f, 0f, 197.85f,
            0f, 0f, -0.55f, 0f, 197.85f,
            0f, 0f, 0f, 1f, 0f,
        )
    )

    /**
     * 护眼米黄：白色落到 #F4E8D0（米黄纸），黑色抬到 #2D2D2D（暖灰墨），
     * 对比度从原来的约 13:1 压到 5:1 左右。
     */
    private val SEPIA = ColorMatrix(
        floatArrayOf(
            0.7804f, 0f, 0f, 0f, 45f,
            0f, 0.7333f, 0f, 0f, 45f,
            0f, 0f, 0.6392f, 0f, 45f,
            0f, 0f, 0f, 1f, 0f,
        )
    )

    /**
     * 棕褐对比：按参考图取色 —— 纸面 #FFE9CF，字色 #0E0300。
     */
    private val BROWN = ColorMatrix(
        floatArrayOf(
            0.9488f, 0f, 0f, 0f, 14f,
            0f, 0.9055f, 0f, 0f, 3f,
            0f, 0f, 0.8150f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        )
    )

    private val GRAY = ColorMatrix().apply { setSaturation(0f) }

    private val CONTRAST = ColorMatrix(
        floatArrayOf(
            1.32f, 0f, 0f, 0f, -41f,
            0f, 1.32f, 0f, 0f, -41f,
            0f, 0f, 1.32f, 0f, -41f,
            0f, 0f, 0f, 1f, 0f,
        )
    )

    /** 每种模式的"基础"矩阵（null = 不处理）。墨水屏模式在它之上再叠加灰度/对比度。 */
    private val matrices: Map<ColorModeKey, ColorMatrix?> = mapOf(
        ColorModeKey.NORMAL to null,
        ColorModeKey.NIGHT to NIGHT,
        ColorModeKey.NIGHT_SOFT to NIGHT_SOFT,
        ColorModeKey.GRAY to GRAY,
        ColorModeKey.SEPIA to SEPIA,
        ColorModeKey.BROWN to BROWN,
        ColorModeKey.CONTRAST to CONTRAST,
    )

    // 预先建好，绘制时直接取，避免每帧 new 一个 ColorFilter。
    // PageView 用引用比较判断要不要更新 Paint，所以这里必须是稳定实例。
    private var normalCache: Map<ColorModeKey, ColorFilter?> = buildCache(null)
    private var einkCache: Map<ColorModeKey, ColorFilter?> = normalCache

    // ---------------- 水墨屏 ----------------

    @Volatile
    var eink: Boolean = false
        private set

    /** 0 = 柔和，1 = 标准，2 = 高对比 */
    @Volatile
    var einkContrast: Int = 1
        private set

    /**
     * 开关水墨屏 / 改对比度后重建滤镜。
     * 墨水屏只有 16 级灰：浅灰纸面和淡墨容易糊成一片，所以给三档对比度，
     * 缩放中心固定在 128（纸和字两端不会被压死）。
     */
    fun updateEink(on: Boolean, contrast: Int) {
        eink = on
        einkContrast = contrast.coerceIn(0, 2)
        if (on) {
            val gain = when (einkContrast) {
                0 -> 1.00f
                2 -> 1.38f
                else -> 1.16f
            }
            einkCache = buildCache(gain)
        }
    }

    private fun buildCache(einkGain: Float?): Map<ColorModeKey, ColorFilter?> =
        ColorModeKey.values().associateWith { key ->
            val base = matrices[key]
            val m = when {
                einkGain == null -> base
                base == null -> einkMatrix(einkGain)
                else -> ColorMatrix(base).apply { postConcat(einkMatrix(einkGain)) }
            }
            m?.let { ColorMatrixColorFilter(it) }
        }

    private fun einkMatrix(gain: Float): ColorMatrix {
        val offset = 128f * (1f - gain)
        return ColorMatrix(
            floatArrayOf(
                gain, 0f, 0f, 0f, offset,
                0f, gain, 0f, 0f, offset,
                0f, 0f, gain, 0f, offset,
                0f, 0f, 0f, 1f, 0f,
            )
        ).apply { setSaturation(0f) }
    }

    fun filter(mode: ColorModeKey): ColorFilter? = if (eink) einkCache[mode] else normalCache[mode]

    /** 页面之外的背景色，跟模式匹配，避免露出突兀的边 */
    fun background(mode: ColorModeKey): Int = when {
        // 墨水屏用白底：深色底在墨水屏上是一整块"黑"，残影更明显
        eink -> 0xFFFFFFFF.toInt()
        mode == ColorModeKey.NORMAL -> 0xFF1B1B1B.toInt()
        mode == ColorModeKey.NIGHT -> 0xFF000000.toInt()
        mode == ColorModeKey.NIGHT_SOFT -> 0xFF393939.toInt()
        mode == ColorModeKey.GRAY -> 0xFF000000.toInt()
        mode == ColorModeKey.SEPIA -> 0xFF26201A.toInt()
        mode == ColorModeKey.BROWN -> 0xFF3A2817.toInt()
        else -> 0xFF000000.toInt()
    }
}

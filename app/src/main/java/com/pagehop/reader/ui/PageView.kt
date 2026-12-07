package com.pagehop.reader.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.pagehop.reader.data.CropRect
import com.pagehop.reader.data.Highlight
import com.pagehop.reader.data.InkStroke
import com.pagehop.reader.data.TextNote
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 显示一页 PDF。
 *
 * - 位图是"整页渲染"，绘制时按 [src] 裁出正文区域填满控件
 * - 颜色模式通过 ColorFilter 在绘制阶段完成
 * - 普通模式：只有单击（切换工具栏）；长按、拖动都不产生任何东西
 * - 手写模式（[penMode]）：手指按下即画，松手成一条笔迹
 */
class PageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var pageIndex: Int = -1

    /** 高/宽 */
    var aspect: Float = 1.4142f
        set(value) {
            val v = value.coerceIn(0.2f, 6f)
            if (abs(field - v) > 0.0005f) {
                field = v
                if (fitToViewport) updatePageRect()
                if (isLaidOut) requestLayout() else invalidate()
            }
        }

    /**
     * true = 横向翻页模式：这个 View 占满整个视口，页面按比例居中绘制（上下留边），
     * false = 纵向连续滚动：View 高度就按页面比例撑开。
     */
    var fitToViewport: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            updatePageRect()
            requestLayout()
        }

    // 页面实际绘制区域（相对本 View）。纵向模式下 = 整个 View
    private var pageL = 0f
    private var pageT = 0f
    private var pageW = 0f
    private var pageH = 0f

    private fun updatePageRect() {
        if (!fitToViewport) {
            pageL = 0f
            pageT = 0f
            pageW = width.toFloat()
            pageH = height.toFloat()
            return
        }
        val w = width.toFloat().coerceAtLeast(1f)
        val h = height.toFloat().coerceAtLeast(1f)
        var pw = w
        var ph = pw * aspect
        if (ph > h) {
            ph = h
            pw = (ph / aspect).coerceAtLeast(1f)
        }
        pageW = pw
        pageH = ph
        pageL = (w - pw) / 2f
        pageT = (h - ph) / 2f
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updatePageRect()
    }

    var bitmap: Bitmap? = null
        set(value) {
            field = value
            invalidate()
        }

    var src: CropRect = CropRect.FULL
        set(value) {
            field = value
            invalidate()
        }

    var highlights: List<Highlight> = emptyList()
        set(value) {
            field = value
            invalidate()
        }

    var strokes: List<InkStroke> = emptyList()

    /**
     * 这一页有书签：右上角画一条书签带。
     * 画在页面上而不是浮层上，所以它跟着页面一起滚动——
     * 上下翻的时候一眼就能看出哪一页被收藏了。
     */
    var bookmarked: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /** 这一页上的文字批注 */
    var textNotes: List<TextNote> = emptyList()

    /**
     * 单击：给 Activity 落点（页面比例坐标）+ 屏幕坐标。
     * 屏幕坐标用来判断"点在哪块区域"——中间开关工具栏，边缘翻页。
     */
    var onTapAt: ((Int, Float, Float, Float, Float) -> Unit)? = null

    /** 文字批注模式下点到已有批注：交给 Activity 编辑/删除 */
    var onTextNoteClicked: ((TextNote) -> Unit)? = null
        set(value) {
            field = value
            invalidate()
        }

    /** true = 手指即笔；false = 长按框选 */
    var penMode: Boolean = false

    /** 正在画的笔迹颜色 */
    var penColor: Int = 0xFF2196F3.toInt()

    /** 渲染失败时显示的提示 */
    var errorText: String? = null
        set(value) {
            field = value
            invalidate()
        }

    var onTap: ((Int) -> Unit)? = null
    /** 完成一条笔迹：点序列（页面比例） + 笔宽（页面宽度的比例） */
    var onStrokeDrawn: ((List<Float>, Float) -> Unit)? = null
    var onHighlightClicked: ((Highlight) -> Unit)? = null
    var onStrokeClicked: ((InkStroke) -> Unit)? = null
    /** 手写模式下的双击（用来呼出/收起工具栏） */
    var onDoubleTap: (() -> Unit)? = null

    // 手写模式里没有「长按」这种东西，用双击来切换工具栏
    private var lastTapTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f

    /** 页与页之间的分隔线 */
    private val dividerPaint = Paint().apply { color = 0x44808080 }

    /** 书签带：右上角那条书签色块（半透明，压在字上也看得清） */
    private val bookmarkFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x80FFC107.toInt()   // 金色，50% 不透明
    }
    private val bookmarkEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x40000000           // 25% 黑，只是描个形
    }

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)

    /**
     * 还没渲染好时铺底用的"纸"：白色过一遍和正文相同的色彩滤镜，
     * 白纸主题得到白、夜间得到黑。不这么做就会露出页面之间的深色背景，
     * 拖动进度条时就是一道黑闪（看起来是"白 → 黑 → 白"）。
     */
    private val paperPaint = Paint().apply { color = 0xFFFFFFFF.toInt() }

    private val notePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        isAntiAlias = true
    }
    private val noteBg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val noteBar = Paint(Paint.ANTI_ALIAS_FLAG)

    private val hlFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hlStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val errPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF8A8A8A.toInt()
        textAlign = Paint.Align.CENTER
    }

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    // onDraw 每帧都要用：全部复用，避免每帧 new 对象引起 GC 抖动（滑动时就是一次掉帧）
    private val srcRect = Rect()
    private val dstRect = RectF()
    private val hlRect = RectF()
    private val hlOuter = RectF()
    private val ribbonPath = Path()
    private var ribbonForWidth = -1f

    // 用显式 Handler 而不是 View.postDelayed：后者在视图未附着时会把任务压进静态队列，
    // 页面被回收时任务悬空，行为不可预期。
    private val handler = Handler(Looper.getMainLooper())

    private var downX = 0f
    private var downY = 0f

    /** 按下点在整个屏幕上的坐标（不受缩放变换影响，用来分区翻页） */
    private var downRawX = 0f
    private var downRawY = 0f

    // 手写中的原始点（控件坐标）
    private val rawPoints = ArrayList<Float>(256)
    private val inkPath = Path()
    private var lastRawX = 0f
    private var lastRawY = 0f

    /** 手写模式下第二根手指落下：这一笔作废，交还给父容器滚动 */
    private var multiTouch = false

    /** 从左右边缘起手：当滚动用，不画 */
    private var scrollFromEdge = false

    /** 当前这一笔的屏幕粗细（视图坐标），落笔时按缩放倍率算好，预览和成品一致 */
    private var penStrokePx = 0f

    /** 笔迹基准粗细（dp），由设置里的"笔迹粗细"决定 */
    var penWidthDp: Float = 1.6f

    /**
     * 放大后落笔要变细：笔宽存的是"页面宽度的比例"，
     * 若按 2x 屏幕像素换算，缩回 1x 后笔迹会比别处粗一倍。
     */
    private fun hostZoom(): Float {
        var p: android.view.ViewParent? = parent
        while (p != null) {
            if (p is ZoomFrame) return p.scale
            p = p.parent
        }
        return 1f
    }

    private fun penWidthForCurrentZoom(): Float {
        // 0.0038 是 1.6dp 时对应的"页面宽度比例"，按比例缩放才能让粗细设置真正生效
        val ratio = penWidthDp / 421f
        val base = max(dp(penWidthDp), ratio * pageW.coerceAtLeast(1f) / src.w.coerceAtLeast(0.05f))
        return max(dp(penWidthDp * 0.6f), base / hostZoom())
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(1)
        if (fitToViewport) {
            // 横向翻页：占满父容器给的尺寸，页面在内部居中
            val h = MeasureSpec.getSize(heightMeasureSpec).coerceAtLeast(1)
            setMeasuredDimension(w, h)
            return
        }
        val h = (w * aspect).roundToInt().coerceAtLeast(1)
        setMeasuredDimension(w, h)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
    }

    // ---------------- 绘制 ----------------

    override fun onDraw(canvas: Canvas) {
        val bmp = bitmap
        if (bmp == null || bmp.isRecycled) {
            whiteDraws++
            // 先用"纸色"铺满这一页，别让深色背景漏出来闪一下
            val paperFilter = ColorModes.filter(ColorModes.active)
            if (paperPaint.colorFilter !== paperFilter) paperPaint.colorFilter = paperFilter
            canvas.drawRect(pageL, pageT, pageL + pageW, pageT + pageH, paperPaint)
            val err = errorText
            if (err != null) {
                errPaint.textSize = dp(14f)
                val y = pageT + pageH / 2f - (errPaint.descent() + errPaint.ascent()) / 2f
                canvas.drawText(err, pageL + pageW / 2f, y, errPaint)
            }
            return
        }
        errorText = null

        // 主题在绘制时读取当前值，而不是绑定时写死：
        // RecyclerView 会把滚出屏幕的页缓存起来直接复用、不重新绑定，
        // 绑定时写死就会留下旧主题（切主题后"后面几页还是旧色"）。
        val themeFilter = ColorModes.filter(ColorModes.active)
        if (paint.colorFilter !== themeFilter) paint.colorFilter = themeFilter

        val s = src
        val left = (s.l * bmp.width).roundToInt().coerceIn(0, bmp.width - 1)
        val top = (s.t * bmp.height).roundToInt().coerceIn(0, bmp.height - 1)
        val right = ((s.l + s.w) * bmp.width).roundToInt().coerceIn(left + 1, bmp.width)
        val bottom = ((s.t + s.h) * bmp.height).roundToInt().coerceIn(top + 1, bmp.height)
        srcRect.set(left, top, right, bottom)
        dstRect.set(pageL, pageT, pageL + pageW, pageT + pageH)
        canvas.drawBitmap(bmp, srcRect, dstRect, paint)

        // 页与页之间不留空，用一条细线区分（横向翻页模式不画：页面本身是独立的一张）
        if (!fitToViewport) {
            val lineH = dp(1f)
            canvas.drawRect(0f, height - lineH, width.toFloat(), height.toFloat(), dividerPaint)
        }

        for (h in highlights) {
            fractionToView(hlRect, h.l, h.t, h.r, h.b)
            hlFill.color = (h.color and 0x00FFFFFF) or (0x5A shl 24)
            canvas.drawRect(hlRect, hlFill)
            hlStroke.color = (h.color and 0x00FFFFFF) or (0xCC shl 24)
            hlStroke.strokeWidth = dp(1.4f)
            hlOuter.set(hlRect)
            hlOuter.inset(-dp(0.7f), -dp(0.7f))
            canvas.drawRect(hlOuter, hlStroke)
        }

        for (stroke in strokes) {
            drawStroke(canvas, stroke)
        }

        drawTextNotes(canvas)

        if (bookmarked) drawBookmarkRibbon(canvas)

        if (rawPoints.size >= 2) {
            inkPaint.color = penColor
            inkPaint.strokeWidth = if (penStrokePx > 0f) penStrokePx else dp(1.9f)
            canvas.drawPath(inkPath, inkPaint)
        }
    }

    /** 书签带：贴在页面右上角，下面挖一个 V 口，像插了张书签 */
    private fun drawBookmarkRibbon(canvas: Canvas) {
        val w = (pageW * 0.045f).coerceIn(dp(12f), dp(32f))
        val h = w * 1.5f
        // 路径只跟页面宽度有关：宽不变就复用，别每帧重建
        if (ribbonForWidth != pageW) {
            ribbonForWidth = pageW
            val right = pageL + pageW - dp(1f)
            val left = right - w
            val top = pageT + dp(1f)
            val notch = h * 0.30f
            ribbonPath.reset()
            ribbonPath.moveTo(left, top)
            ribbonPath.lineTo(right, top)
            ribbonPath.lineTo(right, top + h)
            ribbonPath.lineTo(left + w / 2f, top + h - notch)
            ribbonPath.lineTo(left, top + h)
            ribbonPath.close()
        }
        canvas.drawPath(ribbonPath, bookmarkFill)
        bookmarkEdge.strokeWidth = dp(1f)
        canvas.drawPath(ribbonPath, bookmarkEdge)
    }

    private fun drawStroke(canvas: Canvas, stroke: InkStroke) {
        if (stroke.pointCount < 2) return
        val path = Path()
        val x0 = fxToView(stroke.points[0])
        val y0 = fyToView(stroke.points[1])
        path.moveTo(x0, y0)
        var i = 2
        while (i + 1 < stroke.points.size) {
            path.lineTo(fxToView(stroke.points[i]), fyToView(stroke.points[i + 1]))
            i += 2
        }
        // 笔宽按页面宽度换算，缩放/裁边变化时粗细保持一致
        inkPaint.strokeWidth = max(
            dp(0.5f),
            stroke.width * (pageW.coerceAtLeast(1f) / src.w.coerceAtLeast(0.05f)),
        )
        inkPaint.color = (stroke.color and 0x00FFFFFF) or (0xF0 shl 24)
        canvas.drawPath(path, inkPaint)
    }

    private fun rebuildInkPath() {
        inkPath.reset()
        if (rawPoints.size < 2) return
        inkPath.moveTo(rawPoints[0], rawPoints[1])
        var i = 2
        while (i + 1 < rawPoints.size) {
            inkPath.lineTo(rawPoints[i], rawPoints[i + 1])
            i += 2
        }
    }

    private fun fxToView(f: Float): Float = pageL + ((f - src.l) / src.w) * pageW
    private fun fyToView(f: Float): Float = pageT + ((f - src.t) / src.h) * pageH

    private fun fractionToView(l: Float, t: Float, r: Float, b: Float): RectF =
        RectF(fxToView(l), fyToView(t), fxToView(r), fyToView(b))

    /** 把比例矩形写进复用对象：onDraw 每帧都要用，别每次都 new RectF（GC 抖动会掉帧） */
    private fun fractionToView(out: RectF, l: Float, t: Float, r: Float, b: Float) {
        out.set(fxToView(l), fyToView(t), fxToView(r), fyToView(b))
    }

    private fun viewToFraction(x: Float, y: Float): PointF {
        val s = src
        val fx = s.l + ((x - pageL) / pageW.coerceAtLeast(1f)) * s.w
        val fy = s.t + ((y - pageT) / pageH.coerceAtLeast(1f)) * s.h
        return PointF(fx.coerceIn(0f, 1f), fy.coerceIn(0f, 1f))
    }

    // ---------------- 手势 ----------------

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (penMode) return handlePenTouch(e)
        return handleReadTouch(e)
    }

    /** 手写模式：按下即画，不做长按判定 */
    private fun handlePenTouch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                rawPoints.clear()
                inkPath.reset()
                downX = e.x
                downY = e.y

                // 屏幕左右边缘起手：当成"翻页/滚动"，不画批注
                if (isEdgeDown(e.x)) {
                    scrollFromEdge = true
                    parent?.requestDisallowInterceptTouchEvent(false)
                    return true
                }
                scrollFromEdge = false
                multiTouch = false
                penStrokePx = penWidthForCurrentZoom()
                addRawPoint(e.x, e.y)
                parent?.requestDisallowInterceptTouchEvent(true)
                invalidate()
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // 第二根手指落下：撤销这一笔，把手势交还给父容器（双指翻页 / 缩放）
                multiTouch = true
                if (rawPoints.isNotEmpty()) {
                    rawPoints.clear()
                    inkPath.reset()
                    invalidate()
                }
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (multiTouch || scrollFromEdge) return true
                val n = e.historySize
                if (n > 0) {
                    for (i in 0 until n) {
                        addRawPoint(e.getHistoricalX(i), e.getHistoricalY(i))
                    }
                }
                addRawPoint(e.x, e.y)
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (!multiTouch && !scrollFromEdge) {
                    if (rawPoints.size / 2 < 2) {
                        handlePenTap()
                    } else {
                        finishStroke()
                    }
                }
                multiTouch = false
                scrollFromEdge = false
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                rawPoints.clear()
                inkPath.reset()
                multiTouch = false
                scrollFromEdge = false
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
                return true
            }
        }
        return true
    }

    /** 是不是从左右边缘起的笔（留给翻页手势） */
    private fun isEdgeDown(x: Float): Boolean {
        val edge = dp(44f)
        return x < edge || x > width - edge
    }

    /**
     * 手写模式里的"点一下"：
     * 连续两次轻点 = 双击，用来呼出/收起上下工具栏；
     * 单次轻点仍然可以点中已有批注去编辑。
     */
    private fun handlePenTap() {
        val now = android.os.SystemClock.uptimeMillis()
        val isDouble = now - lastTapTime < 320L &&
            abs(downX - lastTapX) < dp(48f) && abs(downY - lastTapY) < dp(48f)

        rawPoints.clear()
        inkPath.reset()

        if (isDouble) {
            lastTapTime = 0L
            onDoubleTap?.invoke()
        } else {
            lastTapTime = now
            lastTapX = downX
            lastTapY = downY
            hitTestAndDispatch(downX, downY)
        }
    }

    private fun addRawPoint(x: Float, y: Float) {
        if (rawPoints.size >= 2) {
            if (abs(x - lastRawX) < 1.2f && abs(y - lastRawY) < 1.2f) return
        }
        rawPoints.add(x.coerceIn(0f, width.toFloat()))
        rawPoints.add(y.coerceIn(0f, height.toFloat()))
        lastRawX = x
        lastRawY = y
        rebuildInkPath()
    }

    private fun finishStroke() {
        val count = rawPoints.size / 2
        if (count < 2) {
            // 只是点了一下：看是不是点在已有批注上
            hitTestAndDispatch(downX, downY)
            rawPoints.clear()
            inkPath.reset()
            return
        }
        val frac = ArrayList<Float>(rawPoints.size)
        var i = 0
        while (i + 1 < rawPoints.size) {
            val p = viewToFraction(rawPoints[i], rawPoints[i + 1])
            frac.add(p.x)
            frac.add(p.y)
            i += 2
        }
        val simplified = InkStroke.simplify(frac, 0.0012f)
        if (simplified.size >= 4) {
            // 视图像素 → "页面宽度的比例"
            val fracWidth = penStrokePx * src.w / pageW.coerceAtLeast(1f)
            onStrokeDrawn?.invoke(simplified, fracWidth.coerceIn(0.0004f, 0.02f))
        }
        rawPoints.clear()
        inkPath.reset()
    }

    /** 普通阅读模式：只有"单击切换工具栏"这一种手势；长按不再有任何特效 */
    private fun handleReadTouch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downY = e.y
                downRawX = e.rawX
                downRawY = e.rawY
                return true
            }

            MotionEvent.ACTION_MOVE -> return true

            MotionEvent.ACTION_UP -> {
                if (abs(e.x - downX) <= touchSlop && abs(e.y - downY) <= touchSlop) {
                    if (!hitTestAndDispatch(e.x, e.y)) performClick()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> return true
        }
        return super.onTouchEvent(e)
    }

    /** 单击：交给 Activity 决定是切工具栏、落批注还是按区域翻页 */
    override fun performClick(): Boolean {
        super.performClick()
        val hit = textNoteAt(downX, downY)
        if (hit != null) {
            onTextNoteClicked?.invoke(hit)
            return true
        }
        val at = onTapAt
        if (at != null) {
            val p = viewToFraction(downX, downY)
            at(pageIndex, p.x, p.y, downRawX, downRawY)
        } else {
            onTap?.invoke(pageIndex)
        }
        return true
    }

    /** 文字批注：半透明底 + 自动换行，位置和字号都随缩放走 */
    /** 一条文字批注排好版后的样子：行 + 外框（视图坐标） */
    private class NoteBox(val lines: List<String>, val rect: RectF, val textSize: Float, val color: Int)

    private fun layoutNote(n: TextNote): NoteBox? {
        if (bitmap == null) return null
        val pad = dp(2f)
        val x = fxToView(n.x)
        val y = fyToView(n.y)
        val textSize = (n.size * pageW).coerceAtLeast(dp(9f))
        notePaint.textSize = textSize
        val maxWidth = (pageL + pageW - x - pad * 2).coerceAtLeast(textSize * 4)
        val lines = ArrayList<String>()
        for (para in n.text.split("\n")) {
            var rest = para
            while (rest.isNotEmpty()) {
                val count = notePaint.breakText(rest, true, maxWidth, null)
                if (count <= 0) break
                lines.add(rest.substring(0, count))
                rest = rest.substring(count)
            }
            if (lines.isEmpty() || para.isEmpty()) lines.add("")
        }
        val lineH = textSize * 1.25f
        val boxW = (lines.maxOfOrNull { notePaint.measureText(it) } ?: 0f) + pad * 2 + dp(4f)
        val boxH = lineH * lines.size + pad * 2
        return NoteBox(lines, RectF(x, y, x + boxW, y + boxH), textSize, n.color)
    }

    private fun drawTextNotes(canvas: Canvas) {
        if (textNotes.isEmpty() || bitmap == null) return
        val pad = dp(2f)
        for (n in textNotes) {
            val box = layoutNote(n) ?: continue
            notePaint.textSize = box.textSize
            notePaint.color = n.color
            noteBg.color = 0xCC1A1A1A.toInt()
            canvas.drawRoundRect(box.rect, dp(3f), dp(3f), noteBg)
            canvas.drawRect(
                box.rect.left, box.rect.top, box.rect.left + dp(2.5f), box.rect.bottom,
                noteBar.also { it.color = n.color },
            )
            var ty = box.rect.top + pad - notePaint.ascent()
            val lineH = box.textSize * 1.25f
            for (line in box.lines) {
                canvas.drawText(line, box.rect.left + pad + dp(4f), ty, notePaint)
                ty += lineH
            }
        }
    }

    /** 点到哪条文字批注（点空返回 null），加一点容差方便手指点中 */
    fun textNoteAt(x: Float, y: Float): TextNote? {
        val tol = dp(6f)
        for (n in textNotes.asReversed()) {
            val box = layoutNote(n) ?: continue
            val r = box.rect
            if (x >= r.left - tol && x <= r.right + tol && y >= r.top - tol && y <= r.bottom + tol) {
                return n
            }
        }
        return null
    }

    /** 点中笔迹或高亮就走编辑，返回是否命中 */
    private fun hitTestAndDispatch(x: Float, y: Float): Boolean {
        val p = viewToFraction(x, y)
        val tol = max(0.012f, dp(18f) / pageW.coerceAtLeast(1f) * src.w)
        var bestStroke: InkStroke? = null
        var bestDist = Float.MAX_VALUE
        for (s in strokes) {
            val d = s.distanceTo(p.x, p.y)
            if (d < tol && d < bestDist) {
                bestDist = d
                bestStroke = s
            }
        }
        val hl = highlights.lastOrNull { it.contains(p.x, p.y) }
        if (bestStroke != null && (hl == null || bestDist < tol)) {
            onStrokeClicked?.invoke(bestStroke)
            return true
        }
        if (hl != null) {
            onHighlightClicked?.invoke(hl)
            return true
        }
        return false
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    companion object {
        /** 调试计数：没有位图就绘制的次数（= 白屏帧） */
        @JvmStatic
        var whiteDraws = 0
    }
}

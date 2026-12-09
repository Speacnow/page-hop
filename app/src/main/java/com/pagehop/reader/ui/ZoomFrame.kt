package com.pagehop.reader.ui

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 给阅读区套一层缩放：双指捏合放大、放大后拖动平移。
 *
 * 关键取舍：
 * - **双指平行拖动不当作缩放**（缩放比例变化小于 10% 就不接管），
 *   这样 1x 时"双指上下滑 = 翻页"仍然有效，只有真的在捏才进入缩放。
 * - 已经放大时双指拖动改成平移：手写模式下单指必须留给笔画，
 *   不然放大之后就没法挪到想批注的位置。
 * - 子 View 的 requestDisallowInterceptTouchEvent(true) 在多指期间一律忽略，
 *   否则 PageView（手写）和 RecyclerView（滚动）会把缩放整个吞掉。
 */
class ZoomFrame @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    var minScale: Float = 1f
    var maxScale: Float = 3f

    /**
     * false = 完全不接管手势（横向翻页模式）：那里左右拖动要翻页，
     * 捏合也容易和翻页手势打架，所以干脆关掉缩放。
     */
    var zoomEnabled: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            if (!value) resetZoom()
        }

    /**
     * 手指按下 / 抬起。用来在交互期间停掉后台预渲染——
     * 渲染线程只有一条，后台每页 300ms 的渲染会把拖动抢得一顿一顿的。
     */
    var onGestureActive: ((Boolean) -> Unit)? = null

    /** 缩放比例变化（实时） */
    var onScaleChanged: ((Float) -> Unit)? = null
    /** 手势结束，可以按新比例重新渲染 */
    var onScaleSettled: ((Float) -> Unit)? = null

    /**
     * 放大后已经挪到这一页的边上、还在继续往外拖：翻页。
     * 参数 true = 下一页。
     * 放大状态下单指全给了平移，没有这个出口就再也翻不了页
     * （横向翻页模式尤其明显，那里本来就没有纵向滚动可以把页推走）。
     */
    var onPageTurn: ((Boolean) -> Unit)? = null

    /**
     * 本次单指拖动锁定的方向：0 = 还没定，1 = 只横向，2 = 只纵向。
     * 拖动只允许沿一个轴走（用户明确要求：放大前后都只有水平/垂直两个方向），
     * 斜着拖也不会同时产生横向和纵向位移。
     */
    private var lockedAxis = 0

    /** 拖到边缘后再拉这么多像素就算翻页 */
    private var edgeAccum = 0f
    private var turnedThisGesture = false

    var scale: Float = 1f
        private set

    /**
     * 居中放大模式：只能以屏幕中心为锚点缩放，且只允许上下滑动（不允许左右平移）。
     * 适合"放大字号顺着读"，不用担心左右滑丢位置。
     */
    var centerZoomOnly: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            applyTransform()
        }

    /**
     * 横向翻页模式（左右滑动 / 单页）：纵向平移也用 translationY。
     * 纵向连续滚动里纵向平移是靠滚动列表实现的（带惯性、能滚到整本书），
     * 但横向模式的列表只有一屏高，`scrollBy(0, dy)` 什么也不会发生——
     * 放大之后就只能上下看到放大前那一屏。
     */
    var panVerticalByTranslation: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            ty = 0f
            applyTransform()
        }

    /** 横向平移量；纵向连续模式下不用平移（改成滚动列表，见 panBy） */
    private var tx = 0f

    /** 纵向平移量：只有 [panVerticalByTranslation] 模式用 */
    private var ty = 0f

    private var handling = false
    private var zooming = false

    private var span0 = 0f
    private var baseScale = 1f
    private var lastX = 0f
    private var lastY = 0f
    private var lastFocusX = 0f
    private var lastFocusY = 0f

    /** 当前按下的手指数 */
    private var downPointers = 0

    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    /** 拖到页边后再往外拉这么多像素 = 翻页 */
    private val edgeTurnPx = 72f * resources.displayMetrics.density

    /** 已经在页边上、松手时还有这一点点余量也算翻页（手指一抬就走，不用死拉） */
    private val edgeFlingPx = 20f * resources.displayMetrics.density

    private val child: android.view.View? get() = if (childCount > 0) getChildAt(0) else null

    private fun span(e: MotionEvent): Float {
        if (e.pointerCount < 2) return 0f
        return hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
    }

    private fun focusX(e: MotionEvent): Float =
        if (e.pointerCount >= 2) (e.getX(0) + e.getX(1)) / 2f else e.x

    private fun focusY(e: MotionEvent): Float =
        if (e.pointerCount >= 2) (e.getY(0) + e.getY(1)) / 2f else e.y

    /**
     * 子 View 会在按下时"独占"手势：PageView 写字、RecyclerView 滚动。
     * 但手指加到两根时，这个独占会让本容器收不到 onInterceptTouchEvent，
     * 捏合就永远识别不到（span0 一直是 0）。所以多指期间不接受独占。
     */
    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        if (disallowIntercept && (downPointers >= 2 || zooming)) return
        super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }

    /**
     * 事件最先到这里：先数手指，再交给子 View。
     * 第二根手指落下时主动把上一轮的"独占"清掉，让后续 MOVE 重新回到
     * onInterceptTouchEvent 里判断是不是在捏。
     */
    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downPointers = 1
                handling = false
                zooming = false
                span0 = 0f
                edgeAccum = 0f
                turnedThisGesture = false
                lockedAxis = 0
                lastX = e.x
                lastY = e.y
                onGestureActive?.invoke(true)
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                downPointers = e.pointerCount
                if (e.pointerCount >= 2) {
                    if (span0 <= 1f) {
                        span0 = span(e)
                        baseScale = scale
                    }
                    lastFocusX = focusX(e)
                    lastFocusY = focusY(e)
                    super.requestDisallowInterceptTouchEvent(false)
                }
            }

            MotionEvent.ACTION_POINTER_UP ->
                downPointers = (e.pointerCount - 1).coerceAtLeast(1)

            MotionEvent.ACTION_MOVE -> downPointers = e.pointerCount

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                downPointers = 0
                // 手势可能整段被 RecyclerView 吃掉（列表滚动），onTouchEvent 收不到 UP，
                // 所以在这里也必须把"触摸中"关掉——否则后台预渲染会一直停着
                onGestureActive?.invoke(false)
            }
        }
        return super.dispatchTouchEvent(e)
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        if (!zoomEnabled) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                handling = false
                zooming = false
                span0 = 0f
                lastX = e.x
                lastY = e.y
                return false
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (e.pointerCount == 2) {
                    span0 = span(e)
                    baseScale = scale
                    lastFocusX = focusX(e)
                    lastFocusY = focusY(e)
                }
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount >= 2) {
                    handling = handleTwoFingerMove(e)
                } else if (!zooming && scale > PAN_MIN_SCALE && e.pointerCount == 1) {
                    // 放大之后：只有"横向为主"的拖动才由本容器接管（平移页面）。
                    // 纵向一律放给 RecyclerView 原生滚动——它带惯性、跟手，
                    // 自己 scrollBy 一帧一帧挪是没有惯性的，手感就是"堵"。
                    // 横向翻页模式例外：纵向不是滚动列表而是平移，所以两个方向都要接管。
                    val dx = abs(e.x - lastX)
                    val dy = abs(e.y - lastY)
                    if (dx > slop || dy > slop) {
                        handling = panVerticalByTranslation ||
                            (!centerZoomOnly && dx > dy * 1.2f)
                    }
                }
                return handling
            }
        }
        return false
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!zoomEnabled) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (e.pointerCount == 2) {
                    span0 = span(e)
                    baseScale = scale
                }
                lastFocusX = focusX(e)
                lastFocusY = focusY(e)
                lastX = e.getX(0)
                lastY = e.getY(0)
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                // 少了一根手指：用剩下那根重新起算，避免坐标跳变
                val idx = if (e.actionIndex == 0) 1 else 0
                if (idx < e.pointerCount) {
                    lastX = e.getX(idx)
                    lastY = e.getY(idx)
                }
                span0 = 0f
                baseScale = scale
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount >= 2) {
                    handleTwoFingerMove(e)
                } else if (e.pointerCount == 1) {
                    // 单指：横向平移；纵向连续模式交给列表原生滚动（见 onInterceptTouchEvent），
                    // 横向翻页模式没有列表可滚，纵向也在这里平移
                    val dx = e.x - lastX
                    val dy = e.y - lastY
                    if (panVerticalByTranslation) panSingleFinger(dx, dy) else panHorizontal(dx)
                    lastX = e.x
                    lastY = e.y
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                // 已经在页边上、松手时还有余量：也算翻页（不用把手指拉到很远）
                if (e.actionMasked == MotionEvent.ACTION_UP &&
                    !turnedThisGesture && abs(edgeAccum) > edgeFlingPx
                ) {
                    onPageTurn?.invoke(edgeAccum < 0f)
                }
                handling = false
                zooming = false
                span0 = 0f
                downPointers = 0
                edgeAccum = 0f
                turnedThisGesture = false
                lockedAxis = 0
                onGestureActive?.invoke(false)
                // 缩到"差不多 1x"就归位。残留 1.03~1.14 倍的两种下场都很糟：
                // ①单指拖动被当成"平移"（余量只有几十像素），页面看起来是 1x 却再也滚不动；
                // ②用户以为滚不动，按住再拖，反而触发了长按框选高亮。
                if (scale > 1.001f && scale < PAN_MIN_SCALE) {
                    scale = 1f
                    tx = 0f
                    applyTransform()
                    onScaleChanged?.invoke(scale)
                }
                onScaleSettled?.invoke(scale)
                return true
            }
        }
        return handling
    }

    /**
     * 双指 MOVE 的统一判定。拦截阶段和接管之后走的都是这里——
     * 否则一旦被"放大后双指拖动=平移"接管，捏合就再也识别不到了。
     *
     * @return true 表示这次手势归本容器处理
     */
    private fun handleTwoFingerMove(e: MotionEvent): Boolean {
        if (span0 <= 1f) {
            // POINTER_DOWN 万一被吞了，用第一次双指 MOVE 重新起算
            span0 = span(e)
            baseScale = scale
            lastFocusX = focusX(e)
            lastFocusY = focusY(e)
            return handling
        }
        val f = span(e) / span0
        // 1x 时门槛要高一些，好把"双指上下滑=翻页"留给 RecyclerView；
        // 已经放大了就没有翻页这回事了，门槛压低，捏合才跟手。
        val trigger = if (scale > 1.001f) ZOOMED_PINCH_TRIGGER else PINCH_TRIGGER
        if (!zooming && abs(f - 1f) > trigger) zooming = true

        if (zooming) {
            val target = baseScale * f
            val clamped = target.coerceIn(minScale, maxScale)
            if (abs(target - clamped) > 0.001f) {
                // 撞到 1x / 3x 边界：把基准挪到边界。
                // 不挪的话，手指张开过头之后那段比例仍然 > 1，
                // 往回收时目标值一直被夹回上限，看起来就是"到最大就缩不回去"。
                span0 = span(e)
                baseScale = clamped
            }
            applyScale(clamped, focusX(e), focusY(e))
            // 捏的同时两指整体在移动 → 一起平移，否则捏到一半挪不动位置
            panBy(focusX(e) - lastFocusX, focusY(e) - lastFocusY)
        } else if (scale > 1.001f) {
            // 已经放大：双指平行拖动 = 平移（批注模式单指要留给笔画）
            panBy(focusX(e) - lastFocusX, focusY(e) - lastFocusY)
        }
        lastFocusX = focusX(e)
        lastFocusY = focusY(e)
        return zooming || scale > 1.001f
    }

    private fun applyScale(target: Float, fx: Float, fy: Float) {
        val clamped = target.coerceIn(minScale, maxScale)
        if (abs(clamped - scale) < 0.001f) return

        val old = scale
        // 居中模式：锚点固定在视图中心，手指捏在哪儿都一样
        val ax = if (centerZoomOnly) width / 2f else fx
        val ay = if (centerZoomOnly) height / 2f else fy
        val ratio = if (old > 0.001f) clamped / old else 1f

        if (panVerticalByTranslation) {
            // 纵向平移：缩放前后让手指下的那个点不动
            ty = ay - (ay - ty) * ratio
        } else {
            // 纵向不是平移，而是靠滚动列表补偿：
            // 缩放前手指下的那个"文档点"位置 = scrollY + ay/scale，
            // 缩放后要保持不变，就得把 scrollY 加上 ay/old - ay/new。
            child?.let { c ->
                if (old > 0.001f && clamped > 0.001f) {
                    val delta = ay / old - ay / clamped
                    if (abs(delta) >= 1f) c.scrollBy(0, delta.roundToInt())
                }
            }
        }

        tx = ax - (ax - tx) * ratio
        scale = clamped
        if (scale <= 1.001f) {
            tx = 0f
            ty = 0f
        }
        applyTransform()
        onScaleChanged?.invoke(scale)
    }

    /** 单指横向平移（纵向不在这里处理：列表自己滚，带惯性） */
    private fun panHorizontal(dx: Float) {
        if (scale <= 1.001f || centerZoomOnly) return
        if (child == null) return
        tx += dx
        applyTransform()
    }

    /**
     * 横向翻页模式的单指拖动：两轴都平移，并且判断"已经到边还在往外拖"——
     * 那是翻页的手势（否则放大之后就再也翻不了页）。
     */
    private fun panSingleFinger(dx: Float, dy: Float) {
        if (scale <= 1.001f) return
        // 先定方向：一旦某次移动超过 touchSlop，就锁到主方向，整个手势只走这个轴
        if (lockedAxis == 0) {
            if (abs(dx) > slop || abs(dy) > slop) {
                lockedAxis = if (abs(dx) >= abs(dy)) 1 else 2
            } else {
                return
            }
        }
        val pdx = if (lockedAxis == 1) dx else 0f
        val pdy = if (lockedAxis == 2) dy else 0f
        val beforeTx = tx
        panBy(pdx, pdy)
        if (turnedThisGesture) return
        // 实际只挪了 applied，剩下的（leftover）说明已经顶到页边
        val applied = tx - beforeTx
        val leftover = pdx - applied
        val horizontal = lockedAxis == 1
        if (horizontal && abs(leftover) > 0.5f) {
            edgeAccum = if (edgeAccum * leftover > 0f) edgeAccum + leftover else leftover
            if (abs(edgeAccum) > edgeTurnPx) {
                val forward = edgeAccum < 0f
                turnedThisGesture = true
                edgeAccum = 0f
                onPageTurn?.invoke(forward)
            }
        } else {
            edgeAccum = 0f
        }
    }

    /**
     * 平移。横向仍然用 translationX（页宽 = 屏宽，必须能左右挪）；
     * **纵向改成滚动列表**——之前纵向也是 translation，能看到的永远只有放大前那一屏，
     * 滚不到整本书的其他地方。
     */
    private fun panBy(dx: Float, dy: Float) {
        if (scale <= 1.001f) return
        val c = child ?: return
        if (!centerZoomOnly) tx += dx
        if (panVerticalByTranslation) {
            ty += dy
            applyTransform()
            return
        }
        applyTransform()
        // 列表整体被放大了 scale 倍：挪 1px 的 view 坐标 = 屏幕上 scale px
        val s = (dy / scale).roundToInt()
        if (s != 0) c.scrollBy(0, -s)
    }

    private companion object {
        /** 1x 时两指间距变化超过 10% 才算捏合，否则当成平行拖动（留给双指翻页） */
        const val PINCH_TRIGGER = 0.10f
        /** 已经放大时没有翻页顾虑，门槛压低，捏合更跟手 */
        const val ZOOMED_PINCH_TRIGGER = 0.03f
        /**
         * 低于这个倍率就"当作没放大"：单指拖动仍然是滚动/翻页，
         * 松手时直接归位到 1x。否则会停在 1.05x 这种"看着像原尺寸、
         * 实际上单指拖动被拿去平移"的死角里，页面再也滚不动。
         */
        const val PAN_MIN_SCALE = 1.15f
    }

    private fun applyTransform() {
        val c = child ?: return
        c.pivotX = 0f
        c.pivotY = 0f
        c.scaleX = scale
        c.scaleY = scale

        val cw = c.width * scale
        tx = when {
            cw <= width -> 0f
            // 居中模式：左右居中不动，只留下上下滑动
            centerZoomOnly -> (width - cw) / 2f
            else -> tx.coerceIn(width - cw, 0f)
        }

        val ch = c.height * scale
        ty = if (!panVerticalByTranslation || ch <= height) {
            0f
        } else {
            ty.coerceIn(height - ch, 0f)
        }

        c.translationX = tx
        // 纵向连续模式靠滚动列表实现，child 永远不做纵向平移
        c.translationY = ty
    }

    /** 复位到 1x */
    fun resetZoom() {
        scale = 1f
        tx = 0f
        ty = 0f
        handling = false
        zooming = false
        span0 = 0f
        applyTransform()
        onScaleChanged?.invoke(scale)
        onScaleSettled?.invoke(scale)
    }

    /**
     * 只把平移归位、保留放大倍数。
     * 横向翻页时用：下一页从左上角开始看，但放大倍数留着，
     * 不用每翻一页重新捏一次。
     */
    fun resetPan() {
        tx = 0f
        ty = 0f
        applyTransform()
    }
}

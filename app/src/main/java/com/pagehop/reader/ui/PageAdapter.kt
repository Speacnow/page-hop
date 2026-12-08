package com.pagehop.reader.ui

import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.pagehop.reader.data.BookState
import com.pagehop.reader.data.CropMath
import com.pagehop.reader.data.CropRect
import com.pagehop.reader.data.Highlight
import com.pagehop.reader.data.InkStroke
import com.pagehop.reader.data.TextNote
import com.pagehop.reader.data.PageMetrics
import com.pagehop.reader.pdf.PdfDoc
import com.pagehop.reader.pdf.RenderEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * 连续滚动的一页一页。每页在后台渲染，界面不卡；
 * 首次显示的页会顺带做一次裁边检测并把正文框回传上报。
 */
class PageAdapter(
    private val doc: PdfDoc,
    private val docId: String,
    private val state: BookState,
    private val screenWidth: () -> Int,
    private val aspects: () -> FloatArray,
    private val onTapPage: () -> Unit,
    /** 单击回调：page、页面比例坐标（落批注用）、屏幕坐标（分区翻页用） */
    private val onTapAt: ((Int, Float, Float, Float, Float) -> Unit)? = null,
    /** 点到已有文字批注（编辑/删除） */
    private val onTextNoteClicked: ((TextNote) -> Unit)? = null,
    private val onDoubleTapPage: () -> Unit,
    private val onStrokeAdded: (InkStroke) -> Unit,
    private val onHighlightClicked: (Highlight) -> Unit,
    private val onStrokeClicked: (InkStroke) -> Unit,
    private val onCropFound: (Int, CropRect) -> Unit,
    /** 开书时就已知的"整本正文框"（从上次缓存的 pageCrops 里取一页当种子），用于横向翻页 */
    initialContent: CropRect? = null,
) : RecyclerView.Adapter<PageAdapter.VH>() {

    var annotationColor: Int = 0xFF2196F3.toInt()

    /** 笔迹粗细（dp），来自设置 */
    var annotationWidthDp: Float = 1.6f

    /**
     * 渲染倍率：放大时按更高分辨率重画，避免放大后糊成一片。
     * 1.0 = 按屏宽渲染。
     */
    var renderScale: Float = 1f

    /**
     * true = 正在拖进度条快速扫页：先用很低的宽度渲染一张占位图，
     * 让画面立刻有内容（几十毫秒），松手后再按屏宽重画成清晰的。
     */
    var quick: Boolean = false

    /**
     * 快速滑动时的渲染宽度：约屏宽的 55%，够看清版式，渲染量只有全分辨率的 1/3。
     * 停手后会把可见页重绑成清晰图。
     */
    var quickWidth: Int = 480

    /** true = 手写笔迹，false = 框选高亮。默认必须是 false，否则一打开就没法滚动 */
    var penMode: Boolean = false

    /**
     * true = 横向翻页（左右滑动 / 单页翻页）：每页占满整个视口，页面居中绘制。
     * false = 纵向连续滚动（默认）。
     */
    var fitPages: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    /** 整本书的正文框估计：先用它排版，避免每页高度在检测前后跳变 */
    private var bookContent: CropRect? = initialContent

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 预渲染任务：滑动一开始就取消，别跟当前屏抢渲染线程 */
    private var prefetchJob: Job? = null

    /** 提前测"接下来几页"正文框的任务（见 [lookaheadCrops]） */
    private var cropJob: Job? = null

    /** 已释放（文档已 close）：之后任何碰 doc 的调用都要直接返回 */
    @Volatile
    var isReleased: Boolean = false
        private set

    class VH(val page: PageView) : RecyclerView.ViewHolder(page) {
        var job: Job? = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val pv = PageView(parent.context)
        // 纵向：页面之间不留缝，整本书是连续的一片；横向：一页占满整个视口
        pv.layoutParams = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            if (fitPages) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        pv.fitToViewport = fitPages
        return VH(pv)
    }

    override fun getItemCount(): Int = doc.pageCount

    override fun onBindViewHolder(holder: VH, position: Int) {
        val pv = holder.page
        pv.fitToViewport = fitPages
        // 同一页重新绑定时保留旧位图：缩放/改裁边后会重绑，若这里清空就会闪一下白
        val samePage = pv.pageIndex == position
        pv.pageIndex = position

        pv.highlights = state.highlights.filter { it.page == position }
        pv.strokes = state.strokes.filter { it.page == position }
        pv.bookmarked = state.bookmarks.contains(position)
        if (!samePage) {
            clearedBinds++
            pv.bitmap = null
            pv.errorText = null
        }
        pv.penMode = penMode
        pv.penColor = annotationColor
        pv.penWidthDp = annotationWidthDp

        // 横向翻页（左右滑动 / 单页）**整本共用一个裁边框**：
        // 一页一个框的话，每翻到新页都要等"这一页的检测结果"才定尺寸，
        // 表现就是页面先按原尺寸铺出来、检测完再缩一下——也就是"闪一下"。
        val perPage = if (fitPages) null else state.pageCrops[position]
        // 只有还不知道整本正文框时才检测；已经知道了就不再逐页细化（逐页细化 = 逐页变尺寸）
        val analyze = state.cropEnabled && state.manualCrop == null && perPage == null &&
            (!fitPages || bookContent == null)
        val hint: CropRect? = when {
            !state.cropEnabled -> CropRect.FULL
            state.manualCrop != null -> state.manualCrop
            perPage != null -> CropMath.expand(perPage, state.cropPad)
            bookContent != null -> CropMath.expand(bookContent!!, state.cropPad)
            else -> null
        }
        pv.src = hint ?: CropRect.FULL

        // 页面高度要用"裁边之后"的比例算。
        // 如果拿 PDF 原始页比例（未裁边），每重绑一次页高就变约 10%，
        // 渲染回来又变回去 —— 缩放/换主题时那种"一闪"就是这么来的。
        val raw = aspects().getOrNull(position) ?: 0f
        pv.aspect = PageMetrics.displayAspect(raw, hint ?: CropRect.FULL)

        pv.textNotes = state.textNotes.filter { it.page == position }
        pv.onTapAt = onTapAt
        pv.onTextNoteClicked = onTextNoteClicked
        pv.onTap = { onTapPage() }
        pv.onDoubleTap = { onDoubleTapPage() }
        pv.onHighlightClicked = { onHighlightClicked(it) }
        pv.onStrokeClicked = { onStrokeClicked(it) }
        pv.onStrokeDrawn = { points, penWidth ->
            if (pv.pageIndex == position) {
                onStrokeAdded(
                    InkStroke(
                        id = UUID.randomUUID().toString(),
                        page = position,
                        points = points,
                        color = annotationColor,
                        width = penWidth,
                    )
                )
            }
        }

        holder.job?.cancel()
        holder.job = scope.launch {
            if (quick) {
                // 扫页/快速滑动中：只渲染一张低分辨率的占位图就收工。这里如果继续排全分辨率
                // 渲染，队列会被一帧一换的整页渲染堵死，反而什么都看不到（纯白）。
                val fast = RenderEngine.loadPage(
                    doc = doc,
                    docId = docId,
                    page = position,
                    screenWidth = quickWidth,
                    cropHint = hint,
                    analyze = false,
                    pad = state.cropPad,
                )
                if (fast != null && pv.pageIndex == position) {
                    // 这里**不写 pv.aspect**：低分辨率位图的高宽比有取整误差，
                    // 写回去会每来一张就 requestLayout 一次（整表重排 → 滑动时一卡一卡）。
                    // 排版用的比例在绑定时已经按 PDF 原始尺寸算好了。
                    pv.src = fast.crop ?: CropRect.FULL
                    pv.bitmap = fast.bitmap
                }
                return@launch
            }
            val rendered = RenderEngine.loadPage(
                doc = doc,
                docId = docId,
                page = position,
                screenWidth = (screenWidth() * renderScale).toInt(),
                cropHint = hint,
                analyze = analyze,
                pad = state.cropPad,
            )
            if (rendered != null && pv.pageIndex == position) {
                if (analyze && rendered.content != null) {
                    if (bookContent == null) bookContent = rendered.content
                    onCropFound(position, rendered.content)
                }
                pv.aspect = rendered.aspect
                pv.src = rendered.crop ?: CropRect.FULL
                pv.bitmap = rendered.bitmap
            } else if (rendered == null && pv.pageIndex == position) {
                pv.errorText = "第 ${position + 1} 页渲染失败"
            }
        }
    }

    override fun onViewRecycled(holder: VH) {
        holder.job?.cancel()
        holder.job = null
        holder.page.bitmap = null
        holder.page.pageIndex = -1
        super.onViewRecycled(holder)
    }

    fun resolveCrop(page: Int): CropRect? {
        if (!state.cropEnabled) return CropRect.FULL
        state.manualCrop?.let { return it }
        val content = state.pageCrops[page] ?: bookContent ?: return null
        return CropMath.expand(content, state.cropPad)
    }

    /** 开书/切模式时补一个"整本正文框"种子（不触发重绑，调用方自己 notify） */
    fun seedContent(c: CropRect) {
        if (bookContent == null) bookContent = c
    }

    fun refresh() {
        notifyDataSetChanged()
    }

    fun refreshPage(page: Int) {
        if (isReleased) return
        if (page in 0 until itemCount) notifyItemChanged(page)
    }

    /**
     * 预渲染从 [from] 开始的 [count] 页，只为把位图放进渲染缓存——往下滑到它时就不用等。
     * 每页之间可取消：一旦用户又开始滑，[cancelPrefetch] 立刻把剩下的丢掉，
     * 不跟"当前屏的占位渲染"抢那条唯一的 pdfium 线程。
     */
    fun prefetchRange(from: Int, count: Int) {
        if (isReleased) return
        cancelPrefetch()
        prefetchJob = scope.launch {
            for (i in 0 until count) {
                val page = from + i
                if (page !in 0 until doc.pageCount) continue
                val perPage = state.pageCrops[page]
                val hint: CropRect? = when {
                    !state.cropEnabled -> CropRect.FULL
                    state.manualCrop != null -> state.manualCrop
                    perPage != null -> CropMath.expand(perPage, state.cropPad)
                    bookContent != null -> CropMath.expand(bookContent!!, state.cropPad)
                    else -> null
                }
                RenderEngine.loadPage(
                    doc = doc,
                    docId = docId,
                    page = page,
                    screenWidth = (screenWidth() * renderScale).toInt(),
                    cropHint = hint,
                    analyze = false,
                    pad = state.cropPad,
                )
            }
        }
    }

    /**
     * 提前把 [from] 附近这几页的正文框测出来写进 `state.pageCrops`。
     *
     * 为什么需要：绑定一页时如果还不知道它的正文框，就只能按整页排版，
     * 于是画面先带着白边铺出来，等检测完再缩一下 —— 用户看到的就是
     * "划到哪儿才开始裁哪儿，还要等一两秒"。停手后（或读完当前页时）
     * 先把后面几页测好，滑过去时绑定那一刻就是裁好的比例和位置。
     */
    fun lookaheadCrops(from: Int, forward: Int = 6, backward: Int = 1) {
        if (isReleased) return
        // 横向翻页整本共用一个框，逐页检测没有意义，只会白占渲染线程
        if (fitPages) return
        if (!state.cropEnabled || state.manualCrop != null) return
        cropJob?.cancel()
        cropJob = scope.launch {
            for (i in 0 until forward + backward) {
                val page = if (i < forward) from + i else from - (i - forward + 1)
                if (page !in 0 until doc.pageCount) continue
                if (state.pageCrops[page] != null) continue
                val crop = RenderEngine.detectContent(doc, page) ?: continue
                if (isReleased || !isActive) return@launch
                onCropFound(page, crop)
            }
        }
    }

    fun cancelLookahead() {
        cropJob?.cancel()
        cropJob = null
    }

    fun cancelPrefetch() {
        prefetchJob?.cancel()
        prefetchJob = null
        // 提前测裁边也一起停：渲染线程只有一条，先保证当前屏
        cancelLookahead()
    }

    fun release() {
        isReleased = true
        prefetchJob?.cancel()
        prefetchJob = null
        cropJob?.cancel()
        cropJob = null
        scope.cancel()
    }

    companion object {
        /** 调试计数：因重绑而清空位图的次数 */
        @JvmStatic
        var clearedBinds = 0
    }
}

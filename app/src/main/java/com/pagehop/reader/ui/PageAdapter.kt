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
import kotlinx.coroutines.delay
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
    /** 当前读到第几页（用来决定"提前测哪几页"） */
    private val currentPos: () -> Int = { 0 },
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

    /** 已释放（文档已 close）：之后任何碰 doc 的调用都要直接返回 */
    @Volatile
    var isReleased: Boolean = false
        private set

    class VH(val page: PageView) : RecyclerView.ViewHolder(page) {
        var job: Job? = null
    }

    /**
     * 位图已经画在屏幕上、之后又换了裁边框的次数。
     * **正常应该是 0**：一旦不为 0，用户就会看到"页面闪一下才裁好"。
     * 调试时用 `adb logcat | grep cropFlip` 观察。
     */
    private fun countCropFlip(page: Int, old: CropRect, new: CropRect) {
        if (old == new) return
        cropFlips++
        android.util.Log.i("PageHop", "cropFlip p=$page ${old.l},${old.t},${old.w},${old.h} -> ${new.l},${new.t},${new.w},${new.h}")
    }

    /** 换这一页的裁剪框：位图已经显示着的时候换 = 用户看得见的一次"闪" */
    private fun setSrc(pv: PageView, page: Int, crop: CropRect) {
        if (pv.bitmap != null && pv.pageIndex == page) countCropFlip(page, pv.src, crop)
        pv.src = crop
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
        setSrc(pv, position, hint ?: CropRect.FULL)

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
        val bindAt = android.os.SystemClock.elapsedRealtime()
        holder.job = scope.launch {
            // 这一页的正文框还不知道：**先测出来再画**。
            // 之前的做法是先用"整本种子框"排版、画出来，等检测结果回来再缩一下——
            // 用户看到的就是"滑到这一页，它闪动一下才裁好"。
            val cropUnknown = !fitPages && state.cropEnabled && state.manualCrop == null &&
                perPage == null
            var hintNow = hint
            var analyzeNow = analyze
            if (cropUnknown && !quick) {
                // 非快速路径（开书 / 跳页 / 停手升级）：先单独测一次。
                // 检测出框之后能按"裁好的宽度"反推渲染分辨率，出图更清晰。
                val found = RenderEngine.detectContent(doc, position)
                if (found != null && isActive && pv.pageIndex == position) {
                    onCropFound(position, found)
                    hintNow = CropMath.expand(found, state.cropPad)
                    analyzeNow = false
                    // 位图还没画上去，这时候改页高用户看不到"缩一下"，只会看到页面按最终尺寸出现
                    pv.aspect = PageMetrics.displayAspect(aspects().getOrNull(position) ?: 0f, hintNow)
                    setSrc(pv, position, hintNow)
                }
            }
            if (quick) {
                // 先问一句：这一页有没有现成的全分辨率位图（预渲染过 / 刚升级过）？
                // 有就直接用——用户看到的是清晰页面，而不是先糊 0.5 秒再变清楚。
                val fullW = (screenWidth() * renderScale).toInt()
                val cached = RenderEngine.cachedPage(docId, position, fullW, hintNow, state.cropPad)
                if (cached != null && pv.pageIndex == position) {
                    setSrc(pv, position, hintNow ?: CropRect.FULL)
                    pv.bitmap = cached
                    android.util.Log.i(
                        "PageHop",
                        "shown p=$position quick=cache dt=${android.os.SystemClock.elapsedRealtime() - bindAt}",
                    )
                    return@launch
                }
                // 扫页/快速滑动中：只渲染一张低分辨率的占位图就收工。这里如果继续排全分辨率
                // 渲染，队列会被一帧一换的整页渲染堵死，反而什么都看不到（纯白）。
                // 还不知道框时**就着这张位图检测**（analyzeInline）：省掉一次单独的检测渲染，
                // 否则滑动时渲染线程的活直接翻倍，就是"快速滑动变卡"。
                val fast = RenderEngine.loadPage(
                    doc = doc,
                    docId = docId,
                    page = position,
                    screenWidth = quickWidth,
                    cropHint = hintNow,
                    analyze = false,
                    pad = state.cropPad,
                    analyzeInline = cropUnknown,
                )
                if (fast != null && pv.pageIndex == position) {
                    if (cropUnknown && fast.content != null) {
                        onCropFound(position, fast.content)
                        pv.aspect = PageMetrics.displayAspect(
                            aspects().getOrNull(position) ?: 0f,
                            fast.crop ?: CropRect.FULL,
                        )
                    }
                    // 这里**不按位图比例写 pv.aspect**：低分辨率位图的高宽比有取整误差，
                    // 每来一张就 requestLayout 一次（整表重排 → 滑动时一卡一卡）。
                    // 页高只按上面的"正文框比例"算。
                    setSrc(pv, position, fast.crop ?: CropRect.FULL)
                    pv.bitmap = fast.bitmap
                    android.util.Log.i(
                        "PageHop",
                        "shown p=$position quick=true dt=${android.os.SystemClock.elapsedRealtime() - bindAt}",
                    )
                }
                return@launch
            }
            val rendered = RenderEngine.loadPage(
                doc = doc,
                docId = docId,
                page = position,
                screenWidth = (screenWidth() * renderScale).toInt(),
                cropHint = hintNow,
                analyze = analyzeNow,
                pad = state.cropPad,
            )
            if (rendered != null && pv.pageIndex == position) {
                if (analyzeNow && rendered.content != null) {
                    if (bookContent == null) bookContent = rendered.content
                    onCropFound(position, rendered.content)
                }
                pv.aspect = rendered.aspect
                setSrc(pv, position, rendered.crop ?: CropRect.FULL)
                pv.bitmap = rendered.bitmap
                android.util.Log.i(
                    "PageHop",
                    "shown p=$position quick=false dt=${android.os.SystemClock.elapsedRealtime() - bindAt}",
                )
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
     * 后台把"后面几页"按全分辨率渲染好，一直跑（停手时才跑）。
     *
     * 目标：翻页/滑屏时缓存里已经有清晰图，**不出现"空白"或"先糊一下"**。
     * 所以不是"翻到才渲染"，而是当前页一稳定，就按窗口 [当前+1, 当前+6]
     * 一页一页往后补；窗口里全都有图了就歇着，等当前页变化再补。
     *
     * 和裁边扫描器一样，滑动中暂停（`scanningPaused`），不跟占位图抢渲染线程。
     */
    /** 预渲染窗口页数：手机 6，墨水屏 3（弱 CPU，翻页前能补完更重要） */
    fun setPrefetchAhead(n: Int) {
        prefetchAhead = n.coerceIn(1, 8)
    }

    fun startPagePrefetcher() {
        if (isReleased || prefetchJob != null) return
        prefetchJob = scope.launch {
            while (isActive) {
                if (scanningPaused || touchPaused || isReleased) {
                    delay(200)
                    continue
                }
                // 当前页还在等升级清晰图：先别抢渲染线程
                if (quick) {
                    delay(300)
                    continue
                }
                val from = currentPos()
                val fullW = (screenWidth() * renderScale).toInt()
                var target = -1
                for (d in 1..prefetchAhead) {
                    val p = from + d
                    if (p < 0 || p >= doc.pageCount) continue
                    val h = resolveCrop(p) ?: CropRect.FULL
                    if (RenderEngine.cachedPage(docId, p, fullW, h, state.cropPad) != null) continue
                    target = p
                    break
                }
                if (target < 0) {
                    delay(400)
                    continue
                }
                // 正文框还不知道就先测：拿种子框渲染出来的位图，等真框回来比例对不上，
                // 缓存键也不同，等于白渲染
                if (state.cropEnabled && state.manualCrop == null && state.pageCrops[target] == null) {
                    val c = RenderEngine.detectContent(doc, target)
                    if (c != null && isActive && !isReleased) onCropFound(target, c)
                }
                val hint = resolveCrop(target) ?: CropRect.FULL
                val started = android.os.SystemClock.elapsedRealtime()
                RenderEngine.loadPage(
                    doc = doc,
                    docId = docId,
                    page = target,
                    screenWidth = fullW,
                    cropHint = hint,
                    analyze = false,
                    pad = state.cropPad,
                )
                android.util.Log.i(
                    "PageHop",
                    "prefetch p=$target dt=${android.os.SystemClock.elapsedRealtime() - started}",
                )
                delay(50)
            }
        }
    }

    /** 停掉后台预渲染（滑动开始 / 销毁时） */
    fun cancelPrefetch() {
        prefetchJob?.cancel()
        prefetchJob = null
    }

    /**
     * 后台把"接下来几页"的正文框提前测好（一直跑，不等停手）。
     *
     * 为什么必须提前：裁边框决定页高，绑定那一刻不知道框，就只能先用种子框排一遍，
     * 等结果回来再改——页面在你眼前缩一下。想让每一页"出现即定格"，
     * 唯一的办法是它进入屏幕之前框就已经在 `state.pageCrops` 里。
     *
     * 每页约 20~40ms，比人翻页快得多；每测一页让出 100ms，不和占位图抢渲染线程。
     */
    private var scanJob: Job? = null

    /**
     * 正在滑动：暂停提前扫描。
     * 滑动中页面会在绑定后现场补测（一样看不到闪），所以这里让出渲染线程，
     * 保证占位图先出来；停手后再把仓库补满。
     */
    @Volatile
    var scanningPaused: Boolean = false

    /**
     * 手指正按在屏幕上（拖动/缩放）。触摸期间连裁边扫描也停掉：
     * 后台每页 20~40ms 的检测会插到拖动帧里，表现就是一卡一卡的。
     */
    @Volatile
    var touchPaused: Boolean = false

    fun startCropScanner() {
        if (isReleased || scanJob != null) return
        scanJob = scope.launch {
            while (isActive) {
                if (scanningPaused || touchPaused || fitPages || !state.cropEnabled || state.manualCrop != null) {
                    delay(250)
                    continue
                }
                val from = currentPos()
                var target = -1
                // 只测 +3 以后的页：近处这几页马上要绑定，由绑定时的检测负责，
                // 两边同时测同一页会得到略有差异的两个框（540px vs 360px），
                // 表现出来就是"页面定下来之后又动了一下"
                for (d in 3 until 9) {
                    val p = from + d
                    if (p in 0 until doc.pageCount && state.pageCrops[p] == null) {
                        target = p
                        break
                    }
                }
                if (target < 0) {
                    delay(300)
                    continue
                }
                val crop = RenderEngine.detectContent(doc, target) ?: continue
                if (isReleased || !isActive) return@launch
                onCropFound(target, crop)
                delay(100)
            }
        }
    }

    fun release() {
        isReleased = true
        prefetchJob?.cancel()
        prefetchJob = null
        scanJob?.cancel()
        scanJob = null
        scope.cancel()
    }

    companion object {
        /** 往后预渲染几页（墨水屏 CPU 弱，改小一点，见 [prefetchAhead]） */
        private var prefetchAhead = 6

        /** 调试计数：因重绑而清空位图的次数 */
        @JvmStatic
        var clearedBinds = 0

        /** 调试计数：位图已经显示在屏幕上、之后又换了裁边框的次数（应该恒为 0） */
        @JvmStatic
        var cropFlips = 0
    }
}

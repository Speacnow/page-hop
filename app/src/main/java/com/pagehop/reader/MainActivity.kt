package com.pagehop.reader

import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.pagehop.reader.data.RecentEntry
import com.pagehop.reader.data.Store
import com.pagehop.reader.databinding.ActivityMainBinding
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding

    private val recentAdapter = EntryAdapter(favorite = false)
    private val favAdapter = EntryAdapter(favorite = true)
    private val snap = PagerSnapHelper()

    private var favorites: List<RecentEntry> = emptyList()
    private var recents: List<RecentEntry> = emptyList()

    /** 当前面板：0 = 最近打开（默认），1 = 我的收藏 */
    private var page = PAGE_RECENT

    /** 「最近打开」的批量管理模式（只在左页出现） */
    private var selecting = false
    private val selected = linkedSetOf<String>()

    private val pickPdf = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> onPicked(uri) }
    private val pickAny = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> onPicked(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.pager.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        b.pager.adapter = PagerAdapter()
        snap.attachToRecyclerView(b.pager)
        b.pager.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState != RecyclerView.SCROLL_STATE_IDLE) return
                val v = snap.findSnapView(recyclerView.layoutManager) ?: return
                val pos = recyclerView.getChildAdapterPosition(v)
                if (pos == RecyclerView.NO_POSITION || pos == page) return
                page = pos
                // 滑到收藏页就退出批量选择，免得那边还挂着删除条
                if (selecting) {
                    selecting = false
                    selected.clear()
                }
                refreshHome()
                updateTabs()
            }
        })

        b.tabRecent.setOnClickListener { selectPage(PAGE_RECENT) }
        b.tabFav.setOnClickListener { selectPage(PAGE_FAVORITE) }

        b.btnOpen.setOnClickListener { pickPdf.launch(arrayOf("application/pdf")) }
        b.btnOpen.setOnLongClickListener {
            Toast.makeText(this, "显示所有文件类型", Toast.LENGTH_SHORT).show()
            pickAny.launch(arrayOf("*/*"))
            true
        }
        b.btnSelectAll.setOnClickListener { toggleSelectAll() }
        b.btnBatchFav.setOnClickListener { favoriteSelected() }
        b.btnBatchUnfav.setOnClickListener { confirmBatchRemoveFavorite() }
        b.btnBatchDelete.setOnClickListener { confirmBatchDelete() }

        updateTabs()
        checkCrashLog()

        // 冷启动直接续读上次那本书（页码由 ReaderActivity 从 Store 里恢复）。
        // savedInstanceState != null 说明是转屏/被系统重建，不该再弹一次阅读器；
        // ACTION_VIEW 说明是外部拿文件过来打开（文件管理器 / 其他应用的「打开方式」），
        // 直接打开它给的那份 PDF，不要停在书架，也不要换成上次读的那本。
        if (savedInstanceState == null && !openFromView(intent)) {
            openLastBook()
        }
    }

    /**
     * 外部应用通过 ACTION_VIEW 递过来一份文件：直接进阅读器。
     * 返回 true 表示这次启动就是来打开外部文件的（已处理，不再续读上次那本）。
     */
    private fun openFromView(intent: Intent?): Boolean {
        if (intent?.action != Intent.ACTION_VIEW) return false
        val uri = intent.data ?: return false
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        openReader(uri, displayName(uri))
        return true
    }

    /** 续读：上次看的那本书还能读就直接进阅读器，读不了就安静留在书库 */
    private fun openLastBook() {
        val last = Store.recent(this).firstOrNull() ?: return
        val uri = Uri.parse(last.uri)
        if (!canRead(uri)) return
        openReader(uri, last.name)
    }

    /**
     * 这个 URI 现在还能不能读。
     * 换包名（PageFlow → PageHop）之后，系统保存的 URI 授权是按包名记的，
     * 老授权不会继承过来，所以这里会返回 false —— 需要用户重新选一次文件。
     */
    private fun canRead(uri: Uri): Boolean = runCatching {
        contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
    }.getOrDefault(false)

    /** 授权失效时给一条明确出路，而不是点一下直接"打不开这个文件" */
    private fun askReauthorize(uri: Uri, name: String) {
        AlertDialog.Builder(this)
            .setTitle("需要重新授权")
            .setMessage(
                "「$name」的访问权限已经失效（应用换过包名，系统的文件授权不会跟着走）。\n\n" +
                    "点「重新选择」再选一次这个 PDF 就行——阅读进度、书签、批注都还在。",
            )
            .setPositiveButton("重新选择") { _, _ ->
                pickPdf.launch(arrayOf("application/pdf"))
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 上次崩溃了就把堆栈弹出来，方便一键复制反馈 */
    private fun checkCrashLog() {
        val f = File(filesDir, App.CRASH_FILE)
        if (!f.exists()) return
        val text = runCatching { f.readText() }.getOrNull().orEmpty()
        runCatching { f.delete() }
        if (text.isBlank()) return
        AlertDialog.Builder(this)
            .setTitle("上次运行时出错了")
            .setMessage(text.take(3000))
            .setPositiveButton("复制错误信息") { _, _ ->
                val cm = getSystemService(ClipboardManager::class.java)
                cm.setPrimaryClip(android.content.ClipData.newPlainText("crash", text))
                Toast.makeText(this, "已复制，粘贴到对话里发我", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("忽略", null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        refreshHome()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openFromView(intent)
    }

    /** 批量管理时按返回键先退出选择，而不是直接离开首页 */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (selecting) exitSelection()
        else @Suppress("DEPRECATION") super.onBackPressed()
    }

    private fun onPicked(uri: Uri?) {
        if (uri == null) return
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        openReader(uri, displayName(uri))
    }

    private fun displayName(uri: Uri): String {
        var name = uri.lastPathSegment ?: "PDF"
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst() && c.columnCount > 0) {
                        val v = c.getString(0)
                        if (!v.isNullOrBlank()) name = v
                    }
                }
        } catch (e: Exception) {
            // 用 fallback
        }
        return name
    }

    private fun openReader(uri: Uri, name: String) {
        startActivity(
            Intent(this, ReaderActivity::class.java).apply {
                data = uri
                putExtra(ReaderActivity.EXTRA_NAME, name)
            }
        )
    }

    // ---------------- 首页：最近打开（左） / 我的收藏（右），左右滑动切换 ----------------

    private fun refreshHome() {
        favorites = Store.favorites(this)
        recents = Store.recent(this)
        val favMode = page == PAGE_FAVORITE
        val list = if (favMode) favorites else recents
        if (selecting) {
            // 回来时列表可能变了：把不在这页列表里的选中项清掉
            val alive = list.map { it.uri }.toSet()
            selected.retainAll(alive)
            if (list.isEmpty()) selecting = false
        }
        recentAdapter.submit(
            items = recents,
            header = if (selecting && !favMode) "已选 ${selected.size} 项" else null,
            action = if (selecting && !favMode) "取消" else null,
            emptyText = "还没有打开过文件\n点上面的按钮选一个 PDF",
        )
        favAdapter.submit(
            items = favorites,
            header = when {
                selecting && favMode -> "已选 ${selected.size} 项"
                favorites.isNotEmpty() -> "长按某一项可移出收藏"
                else -> null
            },
            action = if (selecting && favMode) "取消" else null,
            emptyText = "还没有收藏\n在「最近打开」里长按一本书，再点「收藏」",
        )
        b.batchBar.isVisible = selecting
        val n = selected.size
        val allSelected = list.isNotEmpty() && selected.size == list.size
        b.btnSelectAll.text = if (allSelected) "取消全选" else "全选"
        // 最近打开页：收藏 / 删除；我的收藏页：移出收藏
        b.btnBatchFav.isVisible = !favMode
        b.btnBatchDelete.isVisible = !favMode
        b.btnBatchUnfav.isVisible = favMode
        b.btnBatchFav.isEnabled = n > 0
        b.btnBatchFav.text = if (n == 0) "收藏" else "收藏 ($n)"
        b.btnBatchDelete.isEnabled = n > 0
        b.btnBatchDelete.text = if (n == 0) "删除" else "删除 ($n)"
        b.btnBatchUnfav.isEnabled = n > 0
        b.btnBatchUnfav.text = if (n == 0) "移出收藏" else "移出收藏 ($n)"
    }

    private fun selectPage(target: Int) {
        if (target == page) return
        if (selecting) exitSelection()
        page = target
        refreshHome()
        b.pager.smoothScrollToPosition(target)
        updateTabs()
    }

    private fun updateTabs() {
        val rec = page == PAGE_RECENT
        b.tvTabRecent.isSelected = rec
        b.tvTabFav.isSelected = !rec
        b.indRecent.isVisible = rec
        b.indFav.isVisible = !rec
    }

    private fun openEntry(e: RecentEntry) {
        val uri = Uri.parse(e.uri)
        if (canRead(uri)) openReader(uri, e.name) else askReauthorize(uri, e.name)
    }

    // ---------------- 最近打开：长按 → 收藏 / 批量删除 ----------------

    /** 把最近打开里勾选的项加入收藏：新收藏排在前面（按最近打开的顺序），已有收藏保持在后 */
    private fun favoriteSelected() {
        if (selected.isEmpty()) return
        val cur = Store.favorites(this)
        val chosen = recents.filter { it.uri in selected }
        val newly = chosen.count { e -> cur.none { it.uri == e.uri } }
        val result = ArrayList<RecentEntry>()
        chosen.forEach { result.add(it) }
        cur.forEach { f -> if (result.none { it.uri == f.uri }) result.add(f) }
        Store.setFavorites(this, result)
        exitSelection()
        Toast.makeText(
            this,
            if (newly > 0) "已收藏 $newly 项" else "选中的都已在收藏里",
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun enterSelection(preselect: String?) {
        selecting = true
        selected.clear()
        if (preselect != null) selected.add(preselect)
        refreshHome()
    }

    private fun exitSelection() {
        selecting = false
        selected.clear()
        refreshHome()
    }

    private fun toggleSelection(uri: String) {
        if (!selected.remove(uri)) selected.add(uri)
        refreshHome()
    }

    private fun toggleSelectAll() {
        val list = if (page == PAGE_FAVORITE) favorites else recents
        if (list.isNotEmpty() && selected.size == list.size) {
            selected.clear()
        } else {
            selected.clear()
            list.forEach { selected.add(it.uri) }
        }
        refreshHome()
    }

    private fun confirmBatchDelete() {
        val n = selected.size
        if (n == 0) return
        AlertDialog.Builder(this)
            .setTitle("删除选中的 $n 项？")
            .setMessage(
                "只从「最近打开」里移除，不会删除 PDF 文件本身。\n\n" +
                    "已收藏的书仍保留在「我的收藏」里；未收藏的书会连同阅读进度、批注一起清掉。",
            )
            .setPositiveButton("删除") { _, _ ->
                Store.removeRecentBatch(this, selected.toList())
                exitSelection()
                refreshHome()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 我的收藏：长按进入多选后，把选中的书批量移出收藏（只动收藏列表，不删记录/文件） */
    private fun confirmBatchRemoveFavorite() {
        val n = selected.size
        if (n == 0) return
        AlertDialog.Builder(this)
            .setTitle("把选中的 $n 项移出收藏？")
            .setMessage("只移出「我的收藏」，不会从最近打开里删除，也不会删除文件。")
            .setPositiveButton("移出收藏") { _, _ ->
                Store.setFavorites(this, Store.favorites(this).filter { it.uri !in selected })
                exitSelection()
                refreshHome()
                Toast.makeText(this, "已移出 $n 项", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------- 分页容器（左右滑） ----------------

    private inner class PagerAdapter : RecyclerView.Adapter<PageVH>() {
        override fun getItemCount(): Int = 2

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageVH {
            val rv = RecyclerView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.MATCH_PARENT,
                )
                layoutManager = LinearLayoutManager(parent.context)
                clipToPadding = false
                overScrollMode = View.OVER_SCROLL_NEVER
                setPadding(0, 0, 0, dp(6))
            }
            return PageVH(rv)
        }

        override fun onBindViewHolder(holder: PageVH, position: Int) {
            holder.list.adapter = if (position == PAGE_RECENT) recentAdapter else favAdapter
        }
    }

    private class PageVH(val list: RecyclerView) : RecyclerView.ViewHolder(list)

    // ---------------- 每一页里的竖向列表 ----------------

    private inner class EntryAdapter(private val favorite: Boolean) :
        RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private var items: List<RecentEntry> = emptyList()
        private var header: String? = null
        private var action: String? = null
        private var emptyText: String = ""

        fun submit(items: List<RecentEntry>, header: String?, action: String?, emptyText: String) {
            this.items = items
            this.header = header
            this.action = action
            this.emptyText = emptyText
            @Suppress("NotifyDataSetChanged")
            notifyDataSetChanged()
        }

        private val headerCount: Int get() = if (header != null && items.isNotEmpty()) 1 else 0

        override fun getItemCount(): Int = if (items.isEmpty()) 1 else items.size + headerCount

        override fun getItemViewType(position: Int): Int = when {
            items.isEmpty() -> TYPE_HINT
            position < headerCount -> TYPE_HEADER
            else -> TYPE_ITEM
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return when (viewType) {
                TYPE_HEADER -> HeaderVH(inflater.inflate(R.layout.item_section_header, parent, false))
                TYPE_HINT -> HintVH(inflater.inflate(R.layout.item_home_hint, parent, false))
                else -> ItemVH(inflater.inflate(R.layout.item_recent, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (holder) {
                is HeaderVH -> holder.bind(header ?: "", action) {
                    if (selecting) exitSelection()
                }
                is HintVH -> holder.bind(emptyText)
                is ItemVH -> holder.bind(items[position - headerCount], favorite)
            }
        }
    }

    private inner class HeaderVH(root: View) : RecyclerView.ViewHolder(root) {
        private val tvSection: TextView = root.findViewById(R.id.tvSection)
        private val btnAction: TextView = root.findViewById(R.id.btnSectionAction)

        fun bind(title: String, action: String?, onAction: () -> Unit) {
            tvSection.text = title
            btnAction.isVisible = action != null
            if (action != null) {
                btnAction.text = action
                btnAction.setOnClickListener { onAction() }
            } else {
                btnAction.setOnClickListener(null)
            }
        }
    }

    private inner class HintVH(root: View) : RecyclerView.ViewHolder(root) {
        private val tvHint: TextView = root.findViewById(R.id.tvHint)

        fun bind(text: String) {
            tvHint.text = text
        }
    }

    private inner class ItemVH(root: View) : RecyclerView.ViewHolder(root) {
        private val name: TextView = root.findViewById(R.id.tvName)
        private val progress: TextView = root.findViewById(R.id.tvProgress)
        private val cb: CheckBox = root.findViewById(R.id.cbSelect)
        private val badge: TextView = root.findViewById(R.id.tvBadge)

        fun bind(e: RecentEntry, favorite: Boolean) {
            name.text = e.name
            val pct = if (e.total > 0) ((e.page + 1) * 100 / e.total) else 0
            progress.text = "第 ${e.page + 1} 页 / 共 ${e.total} 页 · $pct%"
            badge.isVisible = favorite
            // 当前页处于多选时：每行出复选框，整行点按切换选中；否则点按打开、长按进入多选
            val selectingHere = selecting && (favorite == (page == PAGE_FAVORITE))
            cb.isVisible = selectingHere
            cb.isChecked = e.uri in selected
            itemView.setOnClickListener {
                if (selectingHere) toggleSelection(e.uri) else openEntry(e)
            }
            itemView.setOnLongClickListener {
                if (selectingHere) toggleSelection(e.uri) else enterSelection(e.uri)
                true
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        private const val PAGE_RECENT = 0
        private const val PAGE_FAVORITE = 1
        private const val TYPE_HEADER = 0
        private const val TYPE_ITEM = 1
        private const val TYPE_HINT = 2
    }
}

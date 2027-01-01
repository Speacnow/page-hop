package com.pagehop.reader

import android.content.Intent
import android.net.Uri
import android.os.Bundle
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

/**
 * 书库页：左右两块面板 —— 「最近打开」（默认，左）和「我的收藏」（右）。
 *
 * 它不再是启动页：首页是阅读页（或没有 PDF 时的空首页），
 * 只能在首页左上角的房子图标进来。从书库打开一本书后会清空任务栈并退出本页，
 * 让任务栈里只剩新的阅读页（返回键直接退出）。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding

    private val recentAdapter = EntryAdapter(favorite = false)
    private val favAdapter = EntryAdapter(favorite = true)
    private val snap = PagerSnapHelper()

    private var favorites: List<RecentEntry> = emptyList()
    private var recents: List<RecentEntry> = emptyList()

    /** 当前面板：0 = 最近打开（默认），1 = 我的收藏 */
    private var page = PAGE_RECENT

    /** 多选模式（当前页签内生效；切页自动退出） */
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
                // 滑到另一页就退出多选，免得底部还挂着上一页的选择条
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
        b.btnCancelSelect.setOnClickListener { exitSelection() }
        b.btnBatchFav.setOnClickListener { favoriteSelected() }
        b.btnBatchUnfav.setOnClickListener { confirmBatchRemoveFavorite() }
        b.btnBatchDelete.setOnClickListener { confirmBatchDelete() }

        updateTabs()
    }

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

    override fun onResume() {
        super.onResume()
        refreshHome()
    }

    /** 多选时按返回键先退出选择，而不是直接离开书库 */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (selecting) exitSelection()
        else @Suppress("DEPRECATION") super.onBackPressed()
    }

    private fun onPicked(uri: Uri?) {
        if (uri == null) return
        PdfUris.takeReadPermission(this, uri)
        openReader(uri, PdfUris.displayName(this, uri))
    }

    /**
     * 从书库打开一本书：书库本身退出，任务栈清空后只留新的阅读页，
     * 所以在阅读页按返回键是直接退出应用，不会又回到书库。
     */
    private fun openReader(uri: Uri, name: String) {
        startActivity(
            Intent(this, ReaderActivity::class.java).apply {
                data = uri
                putExtra(ReaderActivity.EXTRA_NAME, name)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            },
        )
        finish()
    }

    // ---------------- 书库：最近打开（左） / 我的收藏（右），左右滑动切换 ----------------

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
            header = null,
            emptyText = "还没有打开过文件\n点上面的按钮选一个 PDF",
        )
        favAdapter.submit(
            items = favorites,
            // 收藏页的提示行恒定不动：多选时也不换成「已选 n 项」，否则整页列表会往下跳
            header = if (favorites.isNotEmpty()) "长按某一项可移出收藏" else null,
            emptyText = "还没有收藏\n在「最近打开」里长按一本书，再点「收藏」",
        )
        b.batchBar.isVisible = selecting
        val n = selected.size
        val allSelected = list.isNotEmpty() && n == list.size
        b.tvSelectedCount.text = "已选 $n 项"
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
        if (PdfUris.canRead(this, uri)) openReader(uri, e.name) else askReauthorize(uri, e.name)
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
        private var emptyText: String = ""

        fun submit(items: List<RecentEntry>, header: String?, emptyText: String) {
            this.items = items
            this.header = header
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
                is HeaderVH -> holder.bind(header ?: "")
                is HintVH -> holder.bind(emptyText)
                is ItemVH -> holder.bind(items[position - headerCount], favorite)
            }
        }
    }

    private inner class HeaderVH(root: View) : RecyclerView.ViewHolder(root) {
        private val tvSection: TextView = root.findViewById(R.id.tvSection)

        fun bind(title: String) {
            tvSection.text = title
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
            // 当前页处于多选时：每行末尾出复选框，整行点按切换选中；否则点按打开、长按进入多选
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

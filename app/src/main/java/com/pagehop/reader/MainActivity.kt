package com.pagehop.reader

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.pagehop.reader.data.RecentEntry
import com.pagehop.reader.data.Store
import com.pagehop.reader.databinding.ActivityMainBinding
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private val adapter = HomeAdapter()

    private var favorites: List<RecentEntry> = emptyList()
    private var recents: List<RecentEntry> = emptyList()

    /** 最近打开的批量管理模式；收藏区不受影响 */
    private var selecting = false
    private val selected = linkedSetOf<String>()

    private val pickPdf = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        onPicked(uri)
    }

    private val pickAny = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        onPicked(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.homeList.layoutManager = LinearLayoutManager(this)
        b.homeList.adapter = adapter

        b.btnOpen.setOnClickListener { pickPdf.launch(arrayOf("application/pdf")) }
        b.btnOpen.setOnLongClickListener {
            Toast.makeText(this, "显示所有文件类型", Toast.LENGTH_SHORT).show()
            pickAny.launch(arrayOf("*/*"))
            true
        }
        b.btnSelectAll.setOnClickListener { toggleSelectAll() }
        b.btnBatchDelete.setOnClickListener { confirmBatchDelete() }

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
        // 文件管理器给的通常是临时授权，能持久化就持久化（不能也不影响这次打开）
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
                cm.setPrimaryClip(ClipData.newPlainText("crash", text))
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
    override fun onBackPressed() {
        if (selecting) {
            exitSelection()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    private fun onPicked(uri: Uri?) {
        if (uri == null) return
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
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

    // ---------------- 首页（我的收藏 + 最近打开） ----------------

    private sealed interface Row {
        data object FavHeader : Row
        data object FavEmpty : Row
        data class Fav(val e: RecentEntry) : Row
        data object RecentHeader : Row
        data object RecentEmpty : Row
        data class Rec(val e: RecentEntry) : Row
    }

    private fun refreshHome() {
        favorites = Store.favorites(this)
        recents = Store.recent(this)
        if (selecting) {
            // 回来时列表可能变了：把已经不存在的选中项清掉
            val alive = recents.map { it.uri }.toSet()
            selected.retainAll(alive)
            if (recents.isEmpty()) selecting = false
        }
        render()
    }

    /** 把两份列表拍平成首页的行：我的收藏分区 → 最近打开分区 */
    private fun render() {
        val rows = ArrayList<Row>()
        rows += Row.FavHeader
        if (favorites.isEmpty()) rows += Row.FavEmpty else favorites.forEach { rows += Row.Fav(it) }
        rows += Row.RecentHeader
        if (recents.isEmpty()) rows += Row.RecentEmpty else recents.forEach { rows += Row.Rec(it) }
        adapter.submit(rows)

        b.batchBar.isVisible = selecting
        val allSelected = recents.isNotEmpty() && selected.size == recents.size
        b.btnSelectAll.text = if (allSelected) "取消全选" else "全选"
        b.btnBatchDelete.isEnabled = selected.isNotEmpty()
        b.btnBatchDelete.text = if (selected.isEmpty()) "删除" else "删除 (${selected.size})"
    }

    private fun openEntry(e: RecentEntry) {
        val uri = Uri.parse(e.uri)
        if (canRead(uri)) openReader(uri, e.name) else askReauthorize(uri, e.name)
    }

    // ---------------- 最近打开：批量选择 / 删除 ----------------

    private fun enterSelection(preselect: String?) {
        selecting = true
        selected.clear()
        if (preselect != null) selected.add(preselect)
        render()
    }

    private fun exitSelection() {
        selecting = false
        selected.clear()
        render()
    }

    private fun toggleSelection(uri: String) {
        if (!selected.remove(uri)) selected.add(uri)
        render()
    }

    private fun toggleSelectAll() {
        if (recents.isNotEmpty() && selected.size == recents.size) {
            selected.clear()
        } else {
            selected.clear()
            recents.forEach { selected.add(it.uri) }
        }
        render()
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

    // ---------------- 我的收藏：从最近打开里勾选 ----------------

    private fun showFavoritesDialog() {
        val favUris = favorites.map { it.uri }.toSet()
        // 能勾选的主要是「最近打开」；已经收藏、但不在最近里的也列出来，方便取消收藏
        val entries = ArrayList<RecentEntry>()
        entries += recents
        favorites.forEach { f -> if (entries.none { it.uri == f.uri }) entries += f }
        if (entries.isEmpty()) {
            Toast.makeText(this, "最近打开是空的，先打开一个 PDF 吧", Toast.LENGTH_SHORT).show()
            return
        }
        // 用自带的 CheckBox 列表（AlertDialog 的 setMultiChoiceItems 在 Material3 主题下
        // 和 setMessage 一起用时不显示列表项，所以自己搭视图）
        val box = layoutInflater.inflate(R.layout.dialog_favorites, null)
        val rowsBox = box.findViewById<LinearLayout>(R.id.favRows)
        val boxes = ArrayList<CheckBox>()
        entries.forEach { e ->
            val cb = CheckBox(this).apply {
                text = e.name
                isChecked = e.uri in favUris
                tag = e.uri
                val pad = (12 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad, pad, pad)
            }
            boxes += cb
            rowsBox.addView(cb)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("添加我的收藏")
            .setView(box)
            .setPositiveButton("确定", null)
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val checked = boxes.associate { it.tag as String to it.isChecked }
                // 原来就在收藏里的保持原顺序；新勾选的按最近打开的先后追加在末尾
                val result = ArrayList<RecentEntry>()
                favorites.forEach { f ->
                    if (checked[f.uri] == true) result.add(f)
                }
                entries.forEach { e ->
                    if (checked[e.uri] == true && result.none { it.uri == e.uri }) result.add(e)
                }
                Store.setFavorites(this, result)
                dlg.dismiss()
                refreshHome()
            }
        }
        dlg.show()
    }

    private fun confirmRemoveFavorite(e: RecentEntry) {
        AlertDialog.Builder(this)
            .setMessage("把「${e.name}」移出收藏？\n（不会从最近打开里删除，也不会删除文件）")
            .setPositiveButton("移出") { _, _ ->
                Store.setFavorites(this, Store.favorites(this).filter { it.uri != e.uri })
                refreshHome()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------- 列表适配器 ----------------

    private inner class HomeAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private var rows: List<Row> = emptyList()

        fun submit(list: List<Row>) {
            rows = list
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = rows.size

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            Row.FavHeader, Row.RecentHeader -> TYPE_HEADER
            Row.FavEmpty, Row.RecentEmpty -> TYPE_HINT
            is Row.Fav, is Row.Rec -> TYPE_ITEM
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
            when (val row = rows[position]) {
                Row.FavHeader -> (holder as HeaderVH).bind("我的收藏", "添加收藏") {
                    if (!selecting) showFavoritesDialog()
                }

                Row.RecentHeader -> (holder as HeaderVH).bind(
                    "最近打开",
                    when {
                        selecting -> "取消"
                        recents.isEmpty() -> null
                        else -> "批量管理"
                    },
                ) {
                    if (selecting) exitSelection() else enterSelection(null)
                }

                Row.FavEmpty -> (holder as HintVH).bind("还没有收藏。点右上角「添加收藏」，从最近打开里勾选。")
                Row.RecentEmpty -> (holder as HintVH).bind("还没有打开过文件\n点上面的按钮选一个 PDF")
                is Row.Fav -> (holder as ItemVH).bind(row.e, favorite = true)
                is Row.Rec -> (holder as ItemVH).bind(row.e, favorite = false)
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
        val name: TextView = root.findViewById(R.id.tvName)
        val progress: TextView = root.findViewById(R.id.tvProgress)
        val cb: CheckBox = root.findViewById(R.id.cbSelect)
        val badge: TextView = root.findViewById(R.id.tvBadge)

        fun bind(e: RecentEntry, favorite: Boolean) {
            name.text = e.name
            val pct = if (e.total > 0) ((e.page + 1) * 100 / e.total) else 0
            progress.text = "第 ${e.page + 1} 页 / 共 ${e.total} 页 · $pct%"
            badge.isVisible = favorite
            if (favorite) {
                // 批量管理模式只作用于「最近打开」，收藏项这时点了不动作
                cb.isVisible = false
                itemView.setOnClickListener { if (!selecting) openEntry(e) }
                itemView.setOnLongClickListener {
                    if (!selecting) confirmRemoveFavorite(e)
                    true
                }
            } else {
                cb.isVisible = selecting
                cb.isChecked = e.uri in selected
                itemView.setOnClickListener {
                    if (selecting) toggleSelection(e.uri) else openEntry(e)
                }
                itemView.setOnLongClickListener {
                    if (!selecting) enterSelection(e.uri)
                    true
                }
            }
        }
    }

    companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_ITEM = 1
        private const val TYPE_HINT = 2
    }
}

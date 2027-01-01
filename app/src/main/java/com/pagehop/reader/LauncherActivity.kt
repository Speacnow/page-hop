package com.pagehop.reader

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import com.pagehop.reader.data.Store

/**
 * 透明中转页：桌面图标、外部「打开方式」都从这里进，自己马上 finish。
 *
 * - 外部递来 PDF（ACTION_VIEW）→ 直接打开它，不要换成上次读的那本
 * - 否则 → 直接进阅读页续读最近那本还能读的书（软件首页就是读 PDF 的页面）
 * - 一条最近记录都没有 → 空首页（「还没有打开 PDF」）；有记录但都读不了 → 书库
 *
 * 真正的首页用 NEW_TASK | CLEAR_TASK 起，让任务栈的根就是阅读页（或空首页），
 * 从首页按返回键直接退出，不会退出一半又落到书库。
 */
class LauncherActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 被系统重建时不重新路由一遍，免得叠两个首页
        if (savedInstanceState != null) {
            finish()
            return
        }
        val view = intent?.takeIf { it.action == Intent.ACTION_VIEW }?.data
        if (view != null) {
            PdfUris.takeReadPermission(this, view)
            go(ReaderActivity::class.java, view, PdfUris.displayName(this, view))
            return
        }
        // 续读最近那本还能读的：排在最前的最近打开如果授权已经失效（比如从文件管理器
        // 临时授权打开的外部文件，重启后权限就没了），往后找下一本能读的，不让首页空着
        val recents = Store.recent(this)
        for (e in recents) {
            val uri = runCatching { Uri.parse(e.uri) }.getOrNull() ?: continue
            if (PdfUris.canRead(this, uri)) {
                go(ReaderActivity::class.java, uri, e.name)
                return
            }
        }
        // 一条记录都没有 → 空首页；有记录但都读不了 → 进书库，点那本书会提示重新授权
        val fallback = if (recents.isEmpty()) EmptyHomeActivity::class.java else MainActivity::class.java
        startActivity(
            Intent(this, fallback).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            },
        )
        finish()
    }

    private fun go(target: Class<*>, uri: Uri, name: String) {
        startActivity(
            Intent(this, target).apply {
                data = uri
                putExtra(ReaderActivity.EXTRA_NAME, name)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            },
        )
        finish()
    }
}

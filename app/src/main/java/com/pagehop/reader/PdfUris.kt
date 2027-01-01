package com.pagehop.reader

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns

/** 文件 URI 的小工具：能不能读、显示名叫什么、记住读权限 */
object PdfUris {

    /**
     * 这个 URI 现在还能不能读。
     * 换包名（PageFlow → PageHop）之后，系统保存的 URI 授权是按包名记的，
     * 老授权不会继承过来，所以这里会返回 false —— 需要用户重新选一次文件。
     */
    fun canRead(ctx: Context, uri: Uri): Boolean = runCatching {
        ctx.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
    }.getOrDefault(false)

    /** 记住读权限，下次冷启动续读时还能读 */
    fun takeReadPermission(ctx: Context, uri: Uri) {
        runCatching {
            ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun displayName(ctx: Context, uri: Uri): String {
        var name = uri.lastPathSegment ?: "PDF"
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst() && c.columnCount > 0) {
                        val v = c.getString(0)
                        if (!v.isNullOrBlank()) name = v
                    }
                }
        } catch (_: Exception) {
            // 用 fallback
        }
        return name
    }
}

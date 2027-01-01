package com.pagehop.reader

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.io.File

/** 上次崩溃了就把堆栈弹出来，方便一键复制反馈 */
object CrashReport {

    fun showIfAny(activity: AppCompatActivity) {
        val f = File(activity.filesDir, App.CRASH_FILE)
        if (!f.exists()) return
        val text = runCatching { f.readText() }.getOrNull().orEmpty()
        runCatching { f.delete() }
        if (text.isBlank()) return
        AlertDialog.Builder(activity)
            .setTitle("上次运行时出错了")
            .setMessage(text.take(3000))
            .setPositiveButton("复制错误信息") { _, _ ->
                val cm = activity.getSystemService(ClipboardManager::class.java)
                cm.setPrimaryClip(ClipData.newPlainText("crash", text))
                Toast.makeText(activity, "已复制，粘贴到对话里发我", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("忽略", null)
            .show()
    }
}

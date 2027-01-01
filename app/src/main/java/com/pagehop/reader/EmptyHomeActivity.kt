package com.pagehop.reader

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.pagehop.reader.databinding.ActivityEmptyHomeBinding

/**
 * 一个能读的 PDF 都没有时的首页：深色空白页。
 * 左上角小房子进书库，屏幕中央「打开 PDF」直接选文件。
 */
class EmptyHomeActivity : AppCompatActivity() {

    private lateinit var b: ActivityEmptyHomeBinding

    private val pickPdf = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        onPicked(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityEmptyHomeBinding.inflate(layoutInflater)
        setContentView(b.root)
        window.statusBarColor = getColor(R.color.reader_bg)
        window.navigationBarColor = getColor(R.color.reader_bg)

        b.btnLibrary.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java))
        }
        b.btnOpenPdf.setOnClickListener { pickPdf.launch(arrayOf("application/pdf")) }

        CrashReport.showIfAny(this)
    }

    private fun onPicked(uri: Uri?) {
        if (uri == null) return
        PdfUris.takeReadPermission(this, uri)
        startActivity(
            Intent(this, ReaderActivity::class.java).apply {
                data = uri
                putExtra(ReaderActivity.EXTRA_NAME, PdfUris.displayName(this@EmptyHomeActivity, uri))
            },
        )
        // 读完按返回直接退出，不要把空首页再露出来
        finish()
    }
}

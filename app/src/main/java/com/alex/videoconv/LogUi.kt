package com.alex.videoconv

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Environment
import android.provider.MediaStore
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File

object LogUi {
    private const val SHOW = 100_000   // giới hạn khi hiện / chép / chia sẻ (tránh lỗi Binder)

    private fun toast(a: Activity, s: String) = Toast.makeText(a, s, Toast.LENGTH_LONG).show()

    fun pick(a: Activity) {
        val files = VLog.list(a)
        if (files.isEmpty()) { toast(a, "Chưa có log nào"); return }
        AlertDialog.Builder(a).setTitle("Log gần đây")
            .setItems(files.map { it.name }.toTypedArray()) { _, i -> show(a, files[i]) }.show()
    }

    fun show(a: Activity, f: File?) {
        if (f == null || !f.exists()) { toast(a, "Video này chưa có log"); return }
        val all = try { f.readText() } catch (e: Exception) { "Không đọc được log: $e" }
        val text = if (all.length > SHOW) all.take(SHOW / 4) + "\n\n… (đã lược, bấm Lưu file để lấy đủ) …\n\n" + all.takeLast(SHOW * 3 / 4) else all
        val pad = (16 * a.resources.displayMetrics.density).toInt()
        val tv = TextView(a).apply {
            this.text = text; textSize = 11f; typeface = Typeface.MONOSPACE
            setTextIsSelectable(true); setPadding(pad, pad, pad, pad)
        }
        val d = AlertDialog.Builder(a).setTitle("Log video").setView(ScrollView(a).apply { addView(tv) })
            .setPositiveButton("Chép", null).setNeutralButton("Lưu file", null).setNegativeButton("Chia sẻ", null).show()
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            (a.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("log", text))
            toast(a, "Đã chép log")
        }
        d.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { save(a, f) }
        d.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            a.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Chia sẻ log"))
        }
    }

    private fun save(a: Activity, f: File) {
        try {
            val u = a.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, f.name + ".txt")
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            })!!
            a.contentResolver.openOutputStream(u)!!.use { o -> f.inputStream().use { it.copyTo(o) } }
            toast(a, "Đã lưu vào Download/${f.name}.txt")
        } catch (e: Exception) { toast(a, "Không lưu được: ${e.message}") }
    }
}

package com.alex.videoconv

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.Settings
import java.io.File
import java.io.IOException

// Quyền "Truy cập toàn bộ file" + ghi thẳng vào thư mục (không qua bộ nhớ đệm)
object Storage {
    fun hasAll(ctx: Context): Boolean =
        Build.VERSION.SDK_INT >= 30 && try { Environment.isExternalStorageManager() } catch (_: Throwable) { false }

    fun canAsk(): Boolean = Build.VERSION.SDK_INT >= 30

    fun requestAll(ctx: Context) {
        val pkg = Uri.parse("package:${ctx.packageName}")
        try { ctx.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return } catch (_: Exception) {}
        try { ctx.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return } catch (_: Exception) {}
        try { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
    }

    private fun volRoot(vol: String): File =
        if (vol.equals("primary", true)) Environment.getExternalStorageDirectory() else File("/storage/$vol")

    // "primary:DCIM/Camera/a.mp4" -> /storage/emulated/0/DCIM/Camera/a.mp4
    private fun docPath(docId: String): File? {
        val i = docId.indexOf(':')
        if (i <= 0) return null
        return File(volRoot(docId.substring(0, i)), docId.substring(i + 1))
    }

    fun treeDir(tree: Uri): File? = try { docPath(DocumentsContract.getTreeDocumentId(tree)) } catch (_: Exception) { null }

    private fun mediaPath(ctx: Context, u: Uri): File? {
        try {
            ctx.contentResolver.query(u, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use {
                if (it.moveToFirst()) {
                    val p = it.getString(0)
                    if (!p.isNullOrEmpty()) { val f = File(p); if (f.exists()) return f }
                }
            }
        } catch (_: Exception) {}
        return null
    }

    // Đường dẫn thật của video gốc (null nếu không suy ra được)
    fun srcFile(ctx: Context, uri: Uri): File? {
        try {
            if (uri.scheme == "file") return uri.path?.let { File(it) }?.takeIf { it.exists() }
            val auth = uri.authority
            if (DocumentsContract.isDocumentUri(ctx, uri)) {
                val id = DocumentsContract.getDocumentId(uri)
                when (auth) {
                    "com.android.externalstorage.documents" ->
                        docPath(id)?.takeIf { it.exists() }?.let { return it }
                    "com.android.providers.media.documents" -> {
                        val n = id.substringAfter(':').toLongOrNull()
                        if (n != null) mediaPath(ctx, ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, n))?.let { return it }
                    }
                    "com.android.providers.downloads.documents" ->
                        if (id.startsWith("raw:")) File(id.removePrefix("raw:")).takeIf { it.exists() }?.let { return it }
                }
            }
            if (auth == MediaStore.AUTHORITY) mediaPath(ctx, uri)?.let { return it }
        } catch (_: Exception) {}
        return null
    }

    // Thư mục ghi: cùng thư mục video gốc > thư mục đã chọn > Movies/Converted
    fun outDir(src: File?, sameDir: Boolean, tree: Uri?): File {
        val parent: File? = if (sameDir) src?.parentFile else null
        val chosen: File? = if (parent == null && tree != null) treeDir(tree) else null
        val d = parent ?: chosen ?: File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Converted")
        d.mkdirs()
        if (!d.isDirectory || !d.canWrite()) throw IOException("không ghi được vào ${d.absolutePath}")
        return d
    }

    // Tên chưa trùng: a.mp4, a (1).mp4, a (2).mp4 ...
    fun unique(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val base = name.substringBeforeLast('.'); val ext = name.substringAfterLast('.', "mp4")
        var i = 1
        while (true) {
            f = File(dir, "$base ($i).$ext")
            if (!f.exists()) return f
            i++
        }
    }

    // Cho thư viện ảnh/video cập nhật (file mới xuất hiện, file đã xoá biến mất)
    fun scan(ctx: Context, vararg files: File) {
        try {
            MediaScannerConnection.scanFile(ctx, files.map { it.absolutePath }.toTypedArray(), null, null)
        } catch (_: Exception) {}
    }
}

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

/** Quyền "truy cập toàn bộ file" và đường dẫn thật của file. */
object Storage {
    fun canAsk(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    fun hasAll(ctx: Context): Boolean =
        canAsk() && try { Environment.isExternalStorageManager() } catch (_: Throwable) { false }

    fun requestAll(ctx: Context) {
        if (!canAsk()) return
        try {
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
            try {
                ctx.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {}
        }
    }

    private fun volumeRoot(vol: String): File =
        if (vol.equals("primary", true)) Environment.getExternalStorageDirectory() else File("/storage/$vol")

    private fun docIdToFile(id: String): File? {
        val vol = id.substringBefore(':', "")
        val path = id.substringAfter(':', "")
        if (vol.isEmpty()) return null
        return File(volumeRoot(vol), path)
    }

    private fun dataColumn(ctx: Context, u: Uri): File? = try {
        ctx.contentResolver.query(u, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0)?.takeIf { p -> p.isNotEmpty() }?.let { p -> File(p) } else null
        }
    } catch (_: Exception) { null }

    /** Đường dẫn thật của video gốc, hoặc null nếu không xác định được. */
    fun srcFile(ctx: Context, uri: Uri): File? {
        val f: File? = try {
            when {
                uri.scheme == "file" -> uri.path?.let { File(it) }
                DocumentsContract.isDocumentUri(ctx, uri) -> {
                    val id = DocumentsContract.getDocumentId(uri)
                    when (uri.authority) {
                        "com.android.externalstorage.documents" -> docIdToFile(id)
                        "com.android.providers.media.documents" -> {
                            val num = id.substringAfter(':', "").toLongOrNull()
                            if (num != null) dataColumn(ctx, ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, num)) else null
                        }
                        else -> dataColumn(ctx, uri)
                    }
                }
                else -> dataColumn(ctx, uri)
            }
        } catch (_: Exception) { null }
        return f?.takeIf { it.exists() }
    }

    private fun treeToFile(tree: Uri): File? = try {
        docIdToFile(DocumentsContract.getTreeDocumentId(tree))
    } catch (_: Exception) { null }

    /** Thư mục đích: cùng thư mục video gốc, hoặc thư mục đã chọn, hoặc Movies/Converted. */
    fun outDir(src: File?, sameDir: Boolean, outDir: Uri?): File {
        var dir: File? = null
        if (sameDir) dir = src?.parentFile
        if (dir == null && outDir != null) dir = treeToFile(outDir)
        if (dir == null) dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Converted")
        if (!dir.exists()) dir.mkdirs()
        if (!dir.isDirectory || !dir.canWrite()) throw IOException("không ghi được vào thư mục ${dir.absolutePath}")
        return dir
    }

    /** Tên file chưa tồn tại: name, name_1, name_2... */
    fun unique(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val base = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        var i = 1
        while (true) {
            f = File(dir, "${base}_$i$ext")
            if (!f.exists()) return f
            i++
        }
    }

    /** Báo cho thư viện ảnh/video biết file mới (hoặc file đã bị xoá/đổi tên). */
    fun scan(ctx: Context, f: File) {
        try { MediaScannerConnection.scanFile(ctx, arrayOf(f.absolutePath), null, null) } catch (_: Exception) {}
    }
}

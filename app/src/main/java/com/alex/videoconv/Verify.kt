package com.alex.videoconv

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.io.File

/** Chỉ đọc thời lượng trong header (tức thì, không giải mã) để không xoá nhầm file gốc. */
object Verify {
    class Expect(val durMs: Long, val w: Int, val h: Int, val mime: String, val hasAudio: Boolean, val fps: Double, val src: Uri? = null)
    class Result(val err: String?, val warn: String?)

    fun check(ctx: Context, uri: Uri?, file: File?, exp: Expect): Result {
        val r = MediaMetadataRetriever()
        return try {
            if (file != null) r.setDataSource(file.absolutePath) else r.setDataSource(ctx, uri!!)
            val d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (d <= 0) Result("không đọc được thời lượng", null)
            else Result(null, if (d < exp.durMs * 0.95 - 500) "file ngắn hơn bản gốc (${d / 1000}s / ${exp.durMs / 1000}s)" else null)
        } catch (e: Exception) {
            Result("không đọc được file (${e.message})", null)
        } finally {
            try { r.release() } catch (_: Exception) {}
        }
    }
}

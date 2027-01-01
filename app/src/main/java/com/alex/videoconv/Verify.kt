package com.alex.videoconv

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.io.File

/** Chỉ đọc thời lượng trong header (tức thì, không giải mã) để không xoá nhầm file gốc. */
object Verify {
    class Expect(val durMs: Long, val w: Int, val h: Int, val mime: String, val hasAudio: Boolean, val fps: Double, val src: Uri? = null, val hw: Boolean = false, val log: File? = null)
    class Result(val err: String?, val warn: String?)

    // Một số encoder phần cứng xuất khung xanh lá đặc: lấy 24 khung rải đều để dò, so với video gốc (nếu có). Trả về các mốc (ms) bị xanh.
    private fun greenFrames(ctx: Context, out: MediaMetadataRetriever, durMs: Long, src: Uri?): List<Long> {
        val s = MediaMetadataRetriever()
        return try {
            if (src != null) s.setDataSource(ctx, src)
            (0 until 24).map { (durMs * (it + 0.5) / 24).toLong() }.filter { ms ->
                isGreen(out, ms * 1000) && (src == null || !isGreen(s, ms * 1000))
            }
        } catch (_: Exception) { emptyList() }
        finally { try { s.release() } catch (_: Exception) {} }
    }

    private fun isGreen(r: MediaMetadataRetriever, us: Long): Boolean {
        val b = r.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, 160, 160) ?: return false
        var green = 0
        for (x in 0 until 8) for (y in 0 until 8) {
            val c = b.getPixel((2 * x + 1) * b.width / 16, (2 * y + 1) * b.height / 16)
            val red = (c shr 16) and 255; val g = (c shr 8) and 255; val blue = c and 255
            if (g > 80 && red < 60 && blue < 60) green++
        }
        b.recycle()
        return green >= 60
    }

    fun check(ctx: Context, uri: Uri?, file: File?, exp: Expect): Result {
        val r = MediaMetadataRetriever()
        return try {
            if (file != null) r.setDataSource(file.absolutePath) else r.setDataSource(ctx, uri!!)
            val d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            VLog.probe(ctx, exp.log, "kết quả", uri, file)
            val green = if (d > 0 && (exp.hw || exp.log != null)) greenFrames(ctx, r, d, exp.src) else emptyList()
            VLog.add(exp.log, "Kiểm tra: thời lượng ${d}ms (mong đợi ${exp.durMs}ms), khung xanh tại (ms): $green")
            if (d <= 0) Result("không đọc được thời lượng", null)
            else if (exp.hw && green.isNotEmpty()) Result("khung hình bị xanh lá", null)
            else Result(null, if (d < exp.durMs * 0.95 - 500) "file ngắn hơn bản gốc (${d / 1000}s / ${exp.durMs / 1000}s)" else null)
        } catch (e: Exception) {
            Result("không đọc được file (${e.message})", null)
        } finally {
            try { r.release() } catch (_: Exception) {}
        }
    }
}

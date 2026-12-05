package com.alex.videoconv

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.nio.ByteBuffer

// Kiểm tra kỹ file mới TRƯỚC khi cho phép xoá file gốc
object Verify {
    class Expect(val durMs: Long, val w: Int, val h: Int, val mime: String, val audio: Boolean, val fps: Double)

    // err != null: file lỗi (phải làm lại). warn != null: file dùng được nhưng chưa đủ chắc để xoá file gốc.
    class Res(val err: String?, val warn: String?)

    private class Scan(val n: Int, val lastUs: Long, val bad: String?)

    private fun sec(ms: Long) = "${ms / 1000}s"

    private fun open(ctx: Context, uri: Uri?, file: File?): MediaExtractor {
        val ex = MediaExtractor()
        try {
            if (file != null) ex.setDataSource(file.absolutePath) else ex.setDataSource(ctx, uri!!, null)
        } catch (t: Throwable) { try { ex.release() } catch (_: Exception) {}; throw t }
        return ex
    }

    // Đọc hết các mẫu của một luồng: phát hiện file bị cắt cụt / hỏng container
    private fun scan(ctx: Context, uri: Uri?, file: File?, track: Int, stop: () -> Boolean): Scan {
        val ex = open(ctx, uri, file)
        try {
            ex.selectTrack(track)
            var buf = ByteBuffer.allocate(1 shl 20)
            var n = 0; var maxUs = 0L; var prev = -1L
            while (true) {
                if (stop()) break
                val need = ex.sampleSize
                if (need < 0) break
                if (need > buf.capacity()) buf = ByteBuffer.allocate(need.toInt() + 4096)
                buf.clear()
                val sz = ex.readSampleData(buf, 0)
                if (sz < 0) break
                val t = ex.sampleTime
                if (t < 0) return Scan(n, maxUs, "mẫu thứ ${n + 1} không có thời gian")
                if (sz == 0) return Scan(n, maxUs, "mẫu thứ ${n + 1} rỗng")
                if (t > maxUs) maxUs = t
                prev = t
                n++
                if (!ex.advance()) break
            }
            return Scan(n, maxUs, null)
        } catch (t: Throwable) {
            return Scan(0, 0, "đọc mẫu lỗi: ${t.message ?: t.javaClass.simpleName}")
        } finally { try { ex.release() } catch (_: Exception) {} }
    }

    private fun sizeOf(ctx: Context, u: Uri): Long = try {
        ctx.contentResolver.query(u, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { if (it.moveToFirst()) it.getLong(0) else 0L } ?: 0L
    } catch (_: Exception) { 0L }

    fun check(ctx: Context, uri: Uri?, file: File?, e: Expect, lenientDecode: Boolean, stop: () -> Boolean = { false }): Res {
        try {
            val size = if (file != null) file.length() else sizeOf(ctx, uri!!)
            if (size < 16 * 1024) return Res("file quá nhỏ ($size B)", null)
            if (e.durMs <= 0) return Res(null, "không đo được thời lượng gốc để đối chiếu")

            // 1) Cấu trúc file: luồng video/âm thanh, codec, kích thước
            var vi = -1; var ai = -1; var vf: MediaFormat? = null
            val ex = try { open(ctx, uri, file) } catch (t: Throwable) { return Res("không mở được file (${t.message ?: t.javaClass.simpleName})", null) }
            try {
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                    if (m.startsWith("video/") && vi < 0) { vi = i; vf = f }
                    if (m.startsWith("audio/") && ai < 0) ai = i
                }
            } finally { try { ex.release() } catch (_: Exception) {} }
            val vfmt = vf
            if (vi < 0 || vfmt == null) return Res("không có luồng video", null)
            if (e.audio && ai < 0) return Res("mất luồng âm thanh", null)
            val vm = vfmt.getString(MediaFormat.KEY_MIME)
            if (vm != e.mime) return Res("sai codec ($vm)", null)
            if (e.w > 0 && e.h > 0 && vfmt.containsKey(MediaFormat.KEY_WIDTH) && vfmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                val ow = vfmt.getInteger(MediaFormat.KEY_WIDTH); val oh = vfmt.getInteger(MediaFormat.KEY_HEIGHT)
                val a = Math.max(ow, oh); val b = Math.min(ow, oh)
                val ea = Math.max(e.w, e.h); val eb = Math.min(e.w, e.h)
                if (Math.abs(a - ea) > 16 || Math.abs(b - eb) > 16) return Res("sai kích thước ${ow}×${oh} (gốc ${e.w}×${e.h})", null)
            }

            // 2) Đọc hết mẫu video: đủ thời lượng, đủ khung hình, không bị cắt cụt
            val v = scan(ctx, uri, file, vi, stop)
            if (stop()) return Res(null, null)
            if (v.bad != null) return Res("luồng video hỏng: ${v.bad}", null)
            if (v.n < 2) return Res("chỉ có ${v.n} khung hình", null)
            val vEndMs = v.lastUs / 1000
            if (vEndMs < e.durMs * 0.97 - 500) return Res("video bị cắt cụt (${sec(vEndMs)}/${sec(e.durMs)})", null)
            if (e.fps > 0 && v.n < e.durMs / 1000.0 * e.fps * 0.5) return Res("thiếu khung hình (${v.n} khung)", null)

            // 3) Âm thanh
            if (e.audio && ai >= 0) {
                val a = scan(ctx, uri, file, ai, stop)
                if (stop()) return Res(null, null)
                if (a.bad != null) return Res("luồng âm thanh hỏng: ${a.bad}", null)
                if (a.n < 1) return Res("âm thanh rỗng", null)
                val aEnd = a.lastUs / 1000
                if (aEnd < e.durMs * 0.9 - 1000) return Res("âm thanh bị cắt cụt (${sec(aEnd)}/${sec(e.durMs)})", null)
            }

            // 4) Thời lượng + giải mã thử ở đầu / giữa / cuối
            val r = MediaMetadataRetriever()
            try {
                try { if (file != null) r.setDataSource(file.absolutePath) else r.setDataSource(ctx, uri!!) }
                catch (t: Throwable) { return Res("bộ phát không mở được file (${t.message ?: t.javaClass.simpleName})", null) }
                val d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                if (d <= 0 || Math.abs(d - e.durMs) > Math.max(1000L, e.durMs / 50))
                    return Res("lệch thời lượng (${sec(d)} so với gốc ${sec(e.durMs)})", null)
                if (Enc.canDecode(e.mime)) {
                    val pts = doubleArrayOf(0.02, 0.5, 0.97)
                    for (p in pts) {
                        if (stop()) return Res(null, null)
                        val t = (d * 1000 * p).toLong()
                        val bm = try {
                            r.getFrameAtTime(t, if (p > 0.9) MediaMetadataRetriever.OPTION_CLOSEST else MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        } catch (_: Throwable) { null }
                        if (bm == null) {
                            val why = "không giải mã được khung hình ở ${sec(t / 1000)}"
                            return if (lenientDecode) Res(null, why) else Res(why, null)
                        }
                        bm.recycle()
                    }
                }
            } finally { try { r.release() } catch (_: Exception) {} }
            return Res(null, null)
        } catch (t: Throwable) {
            return Res("kiểm tra lỗi: ${t.message ?: t.javaClass.simpleName}", null)
        }
    }
}

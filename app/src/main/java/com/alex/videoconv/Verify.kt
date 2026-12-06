package com.alex.videoconv

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer

/**
 * Kiểm tra file mới trước khi hoàn tất / xoá file gốc.
 * err != null: file hỏng (xoá file mới, làm lại). warn != null: file dùng được nhưng nên giữ file gốc.
 */
object Verify {
    class Expect(val durMs: Long, val w: Int, val h: Int, val mime: String, val hasAudio: Boolean, val fps: Double)
    class Result(val err: String?, val warn: String?)

    fun check(ctx: Context, uri: Uri?, file: File?, exp: Expect, strict: Boolean, cancelled: () -> Boolean): Result {
        if (file != null && (!file.exists() || file.length() <= 0)) return Result("file rỗng hoặc không tồn tại", null)
        if (file == null && uri == null) return Result("không có file để kiểm tra", null)

        val warns = ArrayList<String>()
        val ex = MediaExtractor()
        try {
            try {
                if (file != null) ex.setDataSource(file.absolutePath) else ex.setDataSource(ctx, uri!!, null)
            } catch (e: Exception) { return Result("không đọc được file (${e.message})", null) }

            var vTrack = -1; var aTrack = -1
            var vFmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("video/") && vTrack < 0) { vTrack = i; vFmt = f }
                else if (m.startsWith("audio/") && aTrack < 0) aTrack = i
            }
            if (vTrack < 0) return Result("file không có luồng hình", null)
            if (exp.hasAudio && aTrack < 0) return Result("file mới bị mất âm thanh", null)

            val vm = vFmt?.getString(MediaFormat.KEY_MIME)
            if (vm != null && !vm.equals(exp.mime, true)) warns.add("định dạng hình là $vm, không phải ${exp.mime}")
            val fw = if (vFmt!!.containsKey(MediaFormat.KEY_WIDTH)) vFmt.getInteger(MediaFormat.KEY_WIDTH) else 0
            val fh = if (vFmt.containsKey(MediaFormat.KEY_HEIGHT)) vFmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
            if (fw <= 0 || fh <= 0) return Result("kích thước video không hợp lệ", null)

            // Đọc hết mẫu để phát hiện file bị cắt / hỏng
            ex.selectTrack(vTrack)
            if (aTrack >= 0) ex.selectTrack(aTrack)
            var buf = ByteBuffer.allocate(1 shl 20)
            var vCount = 0L; var aCount = 0L
            var lastV = 0L; var lastA = 0L
            var n = 0
            while (true) {
                if ((++n and 0xFF) == 0 && cancelled()) return Result(null, null)
                val sz = ex.sampleSize
                if (sz < 0) break
                if (sz > buf.capacity()) buf = ByteBuffer.allocate((sz * 3 / 2).toInt())
                buf.clear()
                val r = ex.readSampleData(buf, 0)
                if (r < 0) break
                val t = ex.sampleTime
                if (ex.sampleTrackIndex == vTrack) { vCount++; if (t > lastV) lastV = t }
                else { aCount++; if (t > lastA) lastA = t }
                if (!ex.advance()) break
            }
            if (vCount == 0L) return Result("file không có khung hình nào", null)
            if (exp.hasAudio && aCount == 0L) return Result("file mới không có mẫu âm thanh", null)

            val outMs = lastV / 1000
            if (exp.durMs > 0) {
                if (outMs < exp.durMs * 0.95 - 500)
                    return Result("file bị cắt ngắn (${outMs / 1000}s / ${exp.durMs / 1000}s)", null)
                if (outMs > exp.durMs * 1.1 + 1000)
                    warns.add("thời lượng dài hơn bản gốc (${outMs / 1000}s / ${exp.durMs / 1000}s)")
                if (exp.fps > 0) {
                    val want = exp.fps * exp.durMs / 1000.0
                    if (want > 10 && vCount < want * 0.6) warns.add("số khung hình thấp hơn dự kiến ($vCount / ${want.toInt()})")
                }
            }
        } catch (e: Exception) {
            return Result("lỗi khi kiểm tra file (${e.message})", null)
        } finally {
            try { ex.release() } catch (_: Exception) {}
        }

        if (cancelled()) return Result(null, null)

        // Giải mã thử vài khung hình (bỏ qua nếu máy không có decoder cho định dạng này)
        if (Enc.canDecode(exp.mime)) {
            val r = MediaMetadataRetriever()
            try {
                if (file != null) r.setDataSource(file.absolutePath) else r.setDataSource(ctx, uri!!)
                val durUs = (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: exp.durMs) * 1000
                val points = if (strict) listOf(0L, durUs / 4, durUs / 2, durUs * 3 / 4, (durUs - 200_000).coerceAtLeast(0))
                             else listOf(0L, durUs / 2)
                for ((idx, t) in points.withIndex()) {
                    if (cancelled()) return Result(null, null)
                    val bmp = try { r.getFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) } catch (_: Exception) { null }
                    if (bmp == null) {
                        if (idx == 0 || idx == 1 && points.size == 2 || idx == 2 && points.size == 5)
                            return Result("không giải mã được khung hình tại ${t / 1_000_000}s", null)
                        warns.add("không giải mã thử được khung hình tại ${t / 1_000_000}s")
                    } else bmp.recycle()
                }
            } catch (e: Exception) {
                warns.add("không giải mã thử được (${e.message})")
            } finally {
                try { r.release() } catch (_: Exception) {}
            }
        }
        return Result(null, warns.takeIf { it.isNotEmpty() }?.joinToString("; "))
    }
}

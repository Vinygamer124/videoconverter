package com.alex.videoconv

import android.content.Context
import android.media.MediaExtractor
import android.graphics.Bitmap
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
    /** Dấu hiệu trong thông báo lỗi: encoder trả về khung xanh lá đặc (dữ liệu YUV toàn 0). */
    const val GREEN_TAG = "khung hình xanh lá"

    // Khung YUV toàn 0 giải mã ra RGB ≈ (0, 135, 0): xanh lá đặc, gần như không có chi tiết.
    private fun flatGreen(b: Bitmap): Boolean {
        val w = b.width; val h = b.height
        if (w <= 0 || h <= 0) return false
        val px = IntArray(w * h); b.getPixels(px, 0, w, 0, 0, w, h)
        var sr = 0L; var sg = 0L; var sb = 0L; var sgg = 0L
        for (p in px) {
            val r = (p shr 16) and 255; val g = (p shr 8) and 255; val bl = p and 255
            sr += r; sg += g; sb += bl; sgg += g.toLong() * g
        }
        val n = px.size
        val mr = sr.toDouble() / n; val mg = sg.toDouble() / n; val mb = sb.toDouble() / n
        val varG = sgg.toDouble() / n - mg * mg
        return mg > 80 && mr < 50 && mb < 50 && varG < 100.0
    }

    // Lấy khung chính xác (không phải khung chính/sync) ở thời điểm t, thu nhỏ để kiểm tra nhanh
    private fun scaledFrame(r: MediaMetadataRetriever, t: Long): Bitmap? =
        try { r.getScaledFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST, 64, 64) } catch (_: Throwable) { null }

    /** Trả về thông báo lỗi nếu có khung xanh lá đặc ở file mới mà video gốc không có, ngược lại null. */
    private fun checkGreen(ctx: Context, uri: Uri?, file: File?, exp: Expect, durUs: Long, strict: Boolean, cancelled: () -> Boolean): String? {
        if (durUs <= 0) return null
        val out = MediaMetadataRetriever()
        val src = if (exp.src != null) MediaMetadataRetriever() else null
        try {
            if (file != null) out.setDataSource(file.absolutePath) else out.setDataSource(ctx, uri!!)
            try { src?.setDataSource(ctx, exp.src!!) } catch (_: Throwable) {}
            val n = if (strict) 14 else 8
            var bad = 0; var tested = 0
            for (k in 1..n) {
                if (cancelled()) return null
                // lệch nhẹ để không trùng khung chính; ba khung liền nhau ở một điểm để bắt kiểu "1 đúng, 2 sai"
                val t = (durUs * k / (n + 1) + 41_000L).coerceAtMost((durUs - 1_000).coerceAtLeast(0))
                val b = scaledFrame(out, t) ?: continue
                tested++
                val g = flatGreen(b); b.recycle()
                if (!g) continue
                // video gốc cũng xanh lá đặc ở đây thì không tính là lỗi
                val sb = if (src != null) scaledFrame(src, t) else null
                val srcGreen = sb != null && flatGreen(sb)
                sb?.recycle()
                if (!srcGreen) bad++
            }
            if (tested > 0 && bad > 0) return "$GREEN_TAG ($bad/$tested mẫu kiểm tra)"
        } catch (_: Throwable) {
        } finally {
            try { out.release() } catch (_: Exception) {}
            try { src?.release() } catch (_: Exception) {}
        }
        return null
    }

    class Expect(val durMs: Long, val w: Int, val h: Int, val mime: String, val hasAudio: Boolean, val fps: Double, val src: Uri? = null)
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

        // Kiểm tra nội dung: encoder phần cứng có máy trả về khung xanh lá đặc nhưng vẫn "giải mã được" nên các bước trên không bắt được
        if (cancelled()) return Result(null, null)
        if (Enc.canDecode(exp.mime)) {
            val r = MediaMetadataRetriever()
            val durUs = try {
                if (file != null) r.setDataSource(file.absolutePath) else r.setDataSource(ctx, uri!!)
                (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: exp.durMs) * 1000
            } catch (_: Exception) { 0L } finally { try { r.release() } catch (_: Exception) {} }
            val g = checkGreen(ctx, uri, file, exp, durUs, strict, cancelled)
            if (g != null) return Result(g, null)
        }
        return Result(null, warns.takeIf { it.isNotEmpty() }?.joinToString("; "))
    }
}

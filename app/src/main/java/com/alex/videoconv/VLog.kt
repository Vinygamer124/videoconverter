package com.alex.videoconv

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Log riêng cho từng video, lưu trong filesDir/vlogs (giữ 20 file mới nhất). */
object VLog {
    private const val MAX_BYTES = 1_500_000L

    fun dir(c: Context) = File(c.filesDir, "vlogs").apply { mkdirs() }
    fun list(c: Context): List<File> = dir(c).listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()

    fun create(c: Context, name: String): File {
        list(c).drop(19).forEach { it.delete() }
        val stamp = SimpleDateFormat("MMdd_HHmmss_SSS", Locale.US).format(Date())
        val f = File(dir(c), "${stamp}_${name.replace(Regex("[^\\p{L}\\p{N}._-]"), "_").take(60)}.log")
        add(f, "Thiết bị: ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) · ${Build.HARDWARE}")
        add(f, "Video: $name")
        return f
    }

    @Synchronized
    fun add(f: File?, msg: String) {
        if (f == null) return
        try {
            if (f.length() < MAX_BYTES)
                f.appendText(SimpleDateFormat("HH:mm:ss.SSS ", Locale.US).format(Date()) + msg + "\n")
        } catch (_: Exception) {}
    }

    /** Thông số track + phân tích mốc thời gian khung hình (không giải mã) để tìm chỗ đứng hình. */
    fun probe(c: Context, f: File?, tag: String, uri: Uri?, file: File?) {
        if (f == null) return
        val e = MediaExtractor()
        try {
            if (file != null) e.setDataSource(file.absolutePath) else e.setDataSource(c, uri!!, null)
            var video = -1
            for (i in 0 until e.trackCount) {
                val fmt = e.getTrackFormat(i)
                add(f, "[$tag] track $i: $fmt")
                if (video < 0 && fmt.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) video = i
            }
            if (video < 0) { add(f, "[$tag] KHÔNG có track hình"); return }
            e.selectTrack(video)
            val pts = ArrayList<Long>()
            var keys = 0
            while (pts.size < 500_000) {
                val t = e.sampleTime
                if (t < 0) break
                pts.add(t)
                if (e.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) keys++
                if (!e.advance()) break
            }
            if (pts.size < 2) { add(f, "[$tag] chỉ có ${pts.size} khung hình"); return }
            pts.sort()
            val d = (1 until pts.size).map { (pts[it] - pts[it - 1]) / 1000.0 }
            val avg = d.average()
            add(f, String.format(Locale.US, "[%s] %d khung, %d keyframe, FPS trung bình %.2f, khoảng cách khung min %.1f / max %.1f ms",
                tag, pts.size, keys, 1000.0 / avg, d.minOrNull(), d.maxOrNull()))
            val gaps = d.indices.filter { d[it] > 200 }
            add(f, "[$tag] ${gaps.size} chỗ cách nhau >200 ms" + gaps.take(40).joinToString("") {
                String.format(Locale.US, "\n    tại %.2fs: %.0f ms", pts[it] / 1e6, d[it])
            })
        } catch (x: Exception) {
            add(f, "[$tag] không đọc được: $x")
        } finally { e.release() }
    }

    /** Chép logcat của chính app (gồm thông báo MediaCodec / codec native). */
    fun logcat(f: File?) {
        if (f == null) return
        Thread {
            try {
                val p = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "threadtime",
                    "--pid=${android.os.Process.myPid()}", "-t", "600"))
                add(f, "----- logcat -----\n" + p.inputStream.bufferedReader().readText())
            } catch (x: Exception) { add(f, "không đọc được logcat: $x") }
        }.start()
    }
}

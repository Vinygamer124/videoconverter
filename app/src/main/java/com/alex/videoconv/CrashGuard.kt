package com.alex.videoconv

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build

// Ghi dấu "đang mã hoá" trước khi chạy encoder. Nếu app chết giữa chừng (crash native của codec,
// bị hệ thống tắt...), lần mở sau sẽ biết và báo đúng nguyên nhân thay vì chỉ thấy app biến mất.
object CrashGuard {
    class Verdict(val mime: String, val kind: Int, val detail: String)   // kind: 0 chưa rõ, 1 crash, 2 bị hệ thống tắt

    private var installed = false
    private fun p(c: Context) = c.getSharedPreferences("guard", Context.MODE_PRIVATE)

    fun install(c: Context) {
        if (installed) return
        installed = true
        val app = c.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { p(app).edit().putString("lastCrash", "${e.javaClass.simpleName}: ${e.message}".take(300)).commit() } catch (_: Throwable) {}
            prev?.uncaughtException(t, e)
        }
    }

    fun mark(c: Context, mime: String) { try { p(c).edit().putString("pending", "$mime|${System.currentTimeMillis()}").commit() } catch (_: Throwable) {} }
    fun clear(c: Context) { try { p(c).edit().remove("pending").commit() } catch (_: Throwable) {} }

    fun av1Bad(c: Context): Boolean = p(c).getBoolean("av1Bad", false)
    fun setAv1Bad(c: Context, v: Boolean) { p(c).edit().putBoolean("av1Bad", v).apply() }

    // Đọc và xoá dấu; trả về null nếu lần trước thoát bình thường
    fun check(c: Context): Verdict? {
        val s = p(c).getString("pending", null) ?: return null
        val last = p(c).getString("lastCrash", "") ?: ""
        p(c).edit().remove("pending").remove("lastCrash").commit()
        val mime = s.substringBefore('|')
        val at = s.substringAfter('|', "0").toLongOrNull() ?: 0L
        var kind = 0; var detail = last
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val am = c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val e = am.getHistoricalProcessExitReasons(c.packageName, 0, 5).firstOrNull { it.timestamp >= at }
                if (e != null) {
                    kind = when (e.reason) {
                        ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE -> 1
                        ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_SIGNALED,
                        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE, ApplicationExitInfo.REASON_USER_REQUESTED,
                        ApplicationExitInfo.REASON_OTHER -> 2
                        else -> 0
                    }
                    if (detail.isEmpty()) detail = e.description ?: ""
                    if (e.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                        val t = tombstone(e)
                        if (t.isNotEmpty()) detail = if (detail.isEmpty()) t else "$detail\n$t"
                    }
                }
            } catch (_: Throwable) {}
        } else if (last.isNotEmpty()) kind = 1
        return Verdict(mime, kind, detail)
    }

    // ---- Đọc tombstone (protobuf) từ ApplicationExitInfo.getTraceInputStream(), không cần thư viện protobuf ----
    @androidx.annotation.RequiresApi(30)
    private fun tombstone(e: ApplicationExitInfo): String {
        return try {
            val raw = e.traceInputStream?.use { st ->
                val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192); var total = 0
                while (total < 4_000_000) { val n = st.read(buf); if (n <= 0) break; out.write(buf, 0, n); total += n }
                out.toByteArray()
            } ?: return ""
            (parseTombstone(raw).ifEmpty { printableScan(raw) }).take(1500)
        } catch (_: Throwable) { "" }
    }

    // Duyệt các trường protobuf trong b[s,e): cb(số trường, kiểu dây, giá trị varint, đầu, cuối của dữ liệu độ dài)
    private fun pb(b: ByteArray, s: Int, e: Int, cb: (Int, Int, Long, Int, Int) -> Unit) {
        var p = s
        fun varint(): Long {
            var r = 0L; var sh = 0
            while (true) { val x = b[p++].toInt(); r = r or ((x and 0x7f).toLong() shl sh); if (x and 0x80 == 0) break; sh += 7; if (sh > 63) throw IllegalStateException() }
            return r
        }
        while (p < e) {
            val tag = varint().toInt(); val f = tag ushr 3; val wt = tag and 7
            when (wt) {
                0 -> cb(f, 0, varint(), 0, 0)
                1 -> { cb(f, 1, 0, p, p + 8); p += 8 }
                2 -> { val n = varint().toInt(); if (n < 0 || p + n > e) throw IllegalStateException(); cb(f, 2, 0, p, p + n); p += n }
                5 -> { cb(f, 5, 0, p, p + 4); p += 4 }
                else -> throw IllegalStateException()
            }
        }
    }
    private fun str(b: ByteArray, s: Int, e: Int) = String(b, s, e - s, Charsets.UTF_8)

    // Tombstone.proto: signal_info=10, abort_message=14, causes=15, threads=16 (map: key=1, value=2), tid=6
    // Thread: name=2, current_backtrace=4. BacktraceFrame: rel_pc=1, function_name=4, function_offset=5, file_name=6
    private fun parseTombstone(b: ByteArray): String {
        var tid = -1L; var sig = ""; var abort = ""; val causes = ArrayList<String>()
        class Th(val id: Long, val name: String, val frames: List<String>)
        val threads = ArrayList<Th>()
        pb(b, 0, b.size) { f, wt, v, s, e ->
            when {
                f == 6 && wt == 0 -> tid = v
                f == 10 && wt == 2 -> {
                    var name = ""; var code = ""; var addr = -1L; var has = false
                    pb(b, s, e) { f2, wt2, v2, s2, e2 ->
                        when { f2 == 2 && wt2 == 2 -> name = str(b, s2, e2); f2 == 4 && wt2 == 2 -> code = str(b, s2, e2)
                               f2 == 8 && wt2 == 0 -> has = v2 != 0L; f2 == 9 && wt2 == 0 -> addr = v2 }
                    }
                    sig = name + (if (code.isNotEmpty()) " ($code)" else "") + (if (has) " tại 0x${java.lang.Long.toHexString(addr)}" else "")
                }
                f == 14 && wt == 2 -> abort = str(b, s, e)
                f == 15 && wt == 2 -> pb(b, s, e) { f2, wt2, _, s2, e2 -> if (f2 == 1 && wt2 == 2) causes += str(b, s2, e2) }
                f == 16 && wt == 2 -> {
                    var id = -1L
                    pb(b, s, e) { f2, wt2, v2, s2, e2 ->
                        if (f2 == 1 && wt2 == 0) id = v2
                        if (f2 == 2 && wt2 == 2) {
                            var name = ""; val fr = ArrayList<String>()
                            pb(b, s2, e2) { f3, wt3, _, s3, e3 ->
                                if (f3 == 2 && wt3 == 2) name = str(b, s3, e3)
                                if (f3 == 4 && wt3 == 2) {
                                    var fn = ""; var file = ""; var off = 0L; var rel = 0L
                                    pb(b, s3, e3) { f4, wt4, v4, s4, e4 ->
                                        when { f4 == 1 && wt4 == 0 -> rel = v4; f4 == 4 && wt4 == 2 -> fn = str(b, s4, e4)
                                               f4 == 5 && wt4 == 0 -> off = v4; f4 == 6 && wt4 == 2 -> file = str(b, s4, e4) }
                                    }
                                    val lib = file.substringAfterLast('/')
                                    fr += "#${fr.size.toString().padStart(2, '0')} $lib" + (if (fn.isNotEmpty()) " $fn+$off" else " +0x${java.lang.Long.toHexString(rel)}")
                                }
                            }
                            threads += Th(id, name, fr)
                        }
                    }
                }
            }
        }
        val th = threads.firstOrNull { it.id == tid } ?: threads.firstOrNull { it.frames.isNotEmpty() }
        if (sig.isEmpty() && abort.isEmpty() && th == null) return ""
        return buildString {
            if (sig.isNotEmpty()) append("Tín hiệu: $sig")
            if (abort.isNotEmpty()) append("\nAbort: ${abort.take(200)}")
            if (causes.isNotEmpty()) append("\nNguyên nhân: ${causes.take(2).joinToString("; ")}")
            if (th != null) { append("\nLuồng: ${th.name}"); th.frames.take(12).forEach { append("\n").append(it) } }
        }.trim()
    }

    // Dự phòng khi không phải protobuf: lấy các chuỗi in được có dấu hiệu của native crash
    private fun printableScan(b: ByteArray): String {
        val out = LinkedHashSet<String>(); val sb = StringBuilder()
        fun flush() { if (sb.length >= 6) { val t = sb.toString(); if (t.contains(".so") || t.contains("SIG") || t.contains("aom") || t.contains("Abort")) out += t.take(160) }; sb.setLength(0) }
        for (x in b) { val c = x.toInt() and 0xff; if (c in 32..126) sb.append(c.toChar()) else flush() }
        flush()
        return out.take(12).joinToString("\n")
    }
}

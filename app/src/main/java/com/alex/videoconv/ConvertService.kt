package com.alex.videoconv

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.MediaCodecInfo
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.*
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.app.NotificationCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.FrameDropEffect
import androidx.media3.transformer.*
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class St { WAIT, RUN, SAVE, DONE, ERR }

class Job(
    val uri: Uri, val name: String, var mime: String, var fast: Boolean,
    var outDir: Uri?, var deleteOriginal: Boolean
) {
    var state = St.WAIT
    var progress = 0
    var msg = ""
    var t0 = 0L; var wallStart = 0L
    var durSec = 0.0
    var durSecSrc = 0.0         // thời lượng video gốc (giây)
    var srcBytes = 0L; var estBytes = 0L; var outBytes = 0L
    var enc = 0                 // 0 tự động, 1 phần cứng, 2 phần mềm, 3 libaom, 4 SVT-AV1
    var level = 1               // mức nén
    var capMbps = 0.0           // giới hạn tối đa, 0 = không giới hạn
    var targetMb = 0.0          // dung lượng mục tiêu (MB), 0 = tắt
    var fps = 0.0               // giới hạn FPS, 0 = giữ FPS gốc
    var srcFps = 0.0; var srcW = 0; var srcH = 0; var srcVideoBps = 0.0   // thông tin video gốc
    var keepTime = true
    var sameDir = false         // lưu cùng thư mục với video gốc (cần quyền toàn bộ file)
    var autoMbps = true         // mỗi video tự đo và chọn Mbps riêng
    var hasAudio = false; var noHw = ""; var tries = 0; var brMbps = 0.0
    var segs: List<Clip>? = null   // chỉnh sửa (tách / xoá / tốc độ); null = giữ nguyên video
    @Volatile var verifying = false
    var tCreate = 0L; var tMod = 0L
    var logFile: File? = null
    var hw2 = false             // dùng deepmedia/Transcoder khi chọn phần cứng
    var savePct = 0; var saveEta = -1.0; var saveSpeed = 0.0
    val eta = Eta()
    val szp = SizePred()
    @Volatile var thumb: Bitmap? = null
    fun reset() {
        logFile = null
        state = St.WAIT; progress = 0; msg = ""; noHw = ""; tries = 0; verifying = false
        savePct = 0; saveEta = -1.0; saveSpeed = 0.0
        eta.reset(SystemClock.elapsedRealtime()); szp.reset(estBytes)
    }
}

@androidx.media3.common.util.UnstableApi
private val IO_LIKE_CODES = setOf(
    ExportException.ERROR_CODE_IO_UNSPECIFIED,
    ExportException.ERROR_CODE_IO_FILE_NOT_FOUND,
    ExportException.ERROR_CODE_IO_NO_PERMISSION,
    ExportException.ERROR_CODE_MUXING_FAILED
)

fun clockText(ms: Long): String = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ms))

private class StopEx : Exception()

private const val USE_PERF_PARAMS = false

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class ConvertService : Service() {
    companion object {
        val jobs = mutableListOf<Job>()
        var onChange: (() -> Unit)? = null
        @Volatile var active = false
        const val CH = "convert"
        const val CH_DONE = "done"
        const val ACT_STOP = "com.alex.videoconv.STOP"
        const val ACCENT = 0xFF4F6BFF.toInt()
    }

    private val main = Handler(Looper.getMainLooper())
    private var current: Job? = null
    private var transformer: Transformer? = null
    private var hw2Task: java.util.concurrent.Future<Void>? = null
    private var ffSession: FFmpegSession? = null
    private var tmpFile: File? = null
    private var fileTmp: File? = null      // file tạm ghi thẳng trong thư mục đích (chế độ toàn bộ file)
    private var fileFin: File? = null
    private var forceSw = false
    private var forceSwDec = false   // ép bộ GIẢI MÃ phần mềm (khi file mới ra khung xanh lá dù đã đổi encoder)
    private var pfd: ParcelFileDescriptor? = null
    private var target: Uri? = null
    private var direct = false
    private var curBr = 0
    private var curChk: Enc.Check? = null
    private val session = ArrayList<Job>()
    @Volatile private var runId = 0
    private var wake: PowerManager.WakeLock? = null
    private lateinit var nm: NotificationManager

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        CrashGuard.install(applicationContext)
        cacheDir.listFiles()?.filter { it.name.startsWith("out_") }?.forEach { it.delete() }
        nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "Đang chuyển đổi", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Tiến độ chuyển đổi video"; setShowBadge(false)
        })
        nm.createNotificationChannel(NotificationChannel(CH_DONE, "Hoàn tất", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "Báo kết quả khi chuyển đổi xong"
        })
        wake = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "videoconv:wake").apply { acquire(6 * 60 * 60 * 1000L) }
        Thermal.start(applicationContext)
        Thermal.onChange = { _ -> current?.let { update(it) } }
        startForeground(1, notifFor(null),
            if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i?.action == ACT_STOP) { stopAll(); return START_NOT_STICKY }
        if (current == null) next()
        return START_NOT_STICKY
    }

    // ---------- Thông báo ----------
    private fun openApp() = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    private fun stopPi() = PendingIntent.getService(this, 1, Intent(this, ConvertService::class.java).setAction(ACT_STOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    private fun codecLabel(m: String) = when (m) { MimeTypes.VIDEO_H265 -> "H.265"; MimeTypes.VIDEO_AV1 -> "AV1"; else -> "H.264" }

    private fun notifFor(j: Job?): Notification {
        val b = NotificationCompat.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_stat).setColor(ACCENT)
            .setOngoing(true).setOnlyAlertOnce(true).setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(openApp()).addAction(0, "Dừng", stopPi())
        if (j == null) return b.setContentTitle("Video Converter").setContentText("Đang chuẩn bị…").setProgress(0, 0, true).build()
        b.setSubText("File ${jobs.indexOf(j) + 1}/${jobs.size} · ${codecLabel(j.mime)}" + (Thermal.label()?.let { " · 🌡" } ?: ""))
        b.setLargeIcon(j.thumb)
        if (j.wallStart > 0) b.setUsesChronometer(true).setWhen(j.wallStart).setShowWhen(true)   // đồng hồ đã chạy
        if (j.state == St.SAVE) {
            val sp = "%.0f MB/s".format(j.saveSpeed) + (if (j.saveEta >= 0) " · còn ${fmtDur(j.saveEta)}" else "")
            b.setContentTitle(if (j.verifying) "Đang lưu" else "Đang lưu · ${j.savePct}%").setContentText(j.name)
                .setProgress(100, j.savePct, j.verifying)
                .setStyle(NotificationCompat.BigTextStyle().bigText(if (j.verifying) "${j.name}\nĐang hoàn tất" else "${j.name}\n$sp"))
        } else {
            val e = j.eta.text()
            val etaPart = when { j.progress >= 98 -> "sắp xong"; j.eta.disp < 0 -> "đang đo tốc độ…"; else -> "còn ${e.t}" }
            val sz = j.szp.est()
            val szLine = if (sz != null) "≈ ${humanSize(sz[1])}" + (if (j.srcBytes > 0) " (${deltaText(sz[1], j.srcBytes)})" else "") else ""
            val big = buildString {
                append(j.name); append("\n$etaPart")
                Thermal.label()?.let { append("\n🌡 $it") }
                if (e.atMs > 0) append(" · xong lúc ${clockText(e.atMs)}")
                if (szLine.isNotEmpty()) append("\nDung lượng dự đoán $szLine")
            }
            b.setContentTitle("${j.progress}% · $etaPart")
                .setContentText(if (szLine.isNotEmpty()) "${j.name} · $szLine" else j.name)
                .setProgress(100, j.progress, j.progress == 0)
                .setStyle(NotificationCompat.BigTextStyle().bigText(big))
        }
        return b.build()
    }

    private fun update(j: Job) {
        if (j.state == St.RUN || j.state == St.SAVE) nm.notify(1, notifFor(j))
        onChange?.invoke()
    }

    // ---------- Dừng / kết thúc ----------
    private fun stopAll() {
        runId++
        transformer?.cancel(); hw2Task?.cancel(true); transformer = null; cancelFfmpeg()
        current?.let { if (it.state == St.RUN || it.state == St.SAVE) it.reset() }
        discardOutput()
        current = null; active = false
        onChange?.invoke()
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }

    private fun endAll() {
        current = null; active = false
        val done = session.filter { it.state == St.DONE }
        val err = session.count { it.state == St.ERR }
        if (done.isNotEmpty() || err > 0) {
            val src = done.sumOf { it.srcBytes }; val out = done.sumOf { it.outBytes }
            val saved = when {
                src <= 0 || out <= 0 -> ""
                out <= src -> "Nhẹ đi ${humanSize(src - out)} (${deltaText(out, src)})"
                else -> "Nặng hơn ${humanSize(out - src)} (${deltaText(out, src)})"
            }
            val title = if (err == 0) "Hoàn tất ${done.size} video" else "Xong ${done.size}/${session.size} video · $err lỗi"
            val lines = session.take(6).joinToString("\n") {
                if (it.state == St.DONE) "✓ ${it.name} · ${humanSize(it.outBytes)}" + (if (it.srcBytes > 0) " (${deltaText(it.outBytes, it.srcBytes)})" else "")
                else "✕ ${it.name} · ${it.msg.take(60)}"
            } + (if (session.size > 6) "\n… và ${session.size - 6} video khác" else "")
            nm.notify(2, NotificationCompat.Builder(this, CH_DONE)
                .setSmallIcon(R.drawable.ic_stat).setColor(ACCENT)
                .setContentTitle(title).setContentText(saved.ifEmpty { "Bấm để xem kết quả" })
                .setStyle(NotificationCompat.BigTextStyle().bigText(if (saved.isNotEmpty()) "$saved\n$lines" else lines))
                .setCategory(NotificationCompat.CATEGORY_STATUS).setAutoCancel(true).setContentIntent(openApp())
                .build())
        }
        onChange?.invoke()
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }

    private fun cancelFfmpeg() { ffSession?.let { FFmpegKit.cancel(it.getSessionId()) }; ffSession = null }

    private fun discardOutput() {
        CrashGuard.clear(this)
        try { pfd?.close() } catch (_: Exception) {}
        pfd = null
        tmpFile?.delete(); tmpFile = null
        fileTmp?.delete(); fileTmp = null; fileFin = null
        target?.let { deleteDoc(it) }; target = null
        direct = false
    }

    // ---------- Chạy từng file ----------
    private fun next() {
        val j = jobs.firstOrNull { it.state == St.WAIT }
        if (j == null) { endAll(); return }
        current = j
        val now = SystemClock.elapsedRealtime()
        j.state = St.RUN; j.progress = 0; j.msg = ""; j.t0 = now; j.wallStart = System.currentTimeMillis()
        j.tries = 0; j.verifying = false; forceSw = false; forceSwDec = false
        j.eta.reset(now)
        if (!session.contains(j)) session.add(j)
        if (j.logFile == null) {
            val lf = VLog.create(this, j.name); j.logFile = lf
            Thread { VLog.probe(applicationContext, lf, "gốc", j.uri, null) }.start()
        }
        VLog.add(j.logFile, "Bắt đầu: codec=${j.mime} enc=${j.enc} nhanh=${j.fast} mức=${j.level} fps giới hạn=${j.fps} cap=${j.capMbps} đích MB=${j.targetMb} lý do bỏ phần cứng='${j.noHw}'")
        update(j)
        readOrigTimes(j)
        if (j.thumb == null) j.thumb = Planner.thumb(this, j.uri)
        val info = Enc.list(j.mime)
        val cn = codecLabel(j.mime)
        // enc = 1: phần cứng (giải mã + mã hoá bằng MediaCodec); lỗi thì tự chuyển sang phần mềm
        if (j.noHw.isNotEmpty()) j.msg = "Phần cứng không xử lý được (${j.noHw}), đã chuyển sang phần mềm. "
        val hw = j.enc == 1 && j.noHw.isEmpty()
        if (!hw && j.enc < 3) j.enc = if (j.mime == MimeTypes.VIDEO_AV1) (if (SvtNative.available()) 4 else 3) else 0
        // Chế độ phần cứng cũng giải mã bằng phần mềm: tránh đường decoder phần cứng -> GPU -> encoder gây xanh lá / đứng hình
        // trên một số máy Samsung. Chỉ phần MÃ HOÁ chạy bằng phần cứng.
        forceSwDec = true
        if (j.enc >= 3) {
            val lib = if (j.enc == 4) "SVT-AV1" else "libaom"
            if (j.mime != MimeTypes.VIDEO_AV1) { fail(j, "$lib chỉ mã hoá AV1. Hãy chọn codec AV1 hoặc đổi bộ mã hoá."); return }
            if (!(if (j.enc == 4) SvtNative.available() else AomNative.available())) { fail(j, "Không nạp được $lib trên máy này (cần chip arm64)."); return }
        }
        val plan = Planner.plan(this, j.uri, j.mime, j.level, j.capMbps, j.autoMbps, j.fps, j.enc >= 3 && j.fast, j.targetMb, j.segs?.let { Edits.outMs(it) } ?: 0L)
        j.hasAudio = plan.hasAudio; j.brMbps = plan.bitrate / 1e6
        j.durSec = plan.durSec; j.durSecSrc = plan.srcDurSec; j.srcBytes = plan.srcBytes; j.estBytes = plan.estBytes
        j.segs?.let { sg -> if (plan.srcDurSec > 0) j.srcBytes = (plan.srcBytes * (Edits.keptMs(sg) / (plan.srcDurSec * 1000.0))).toLong() }
        j.srcFps = plan.fps; j.srcW = plan.w; j.srcH = plan.h; j.srcVideoBps = plan.srcVideoBps
        j.szp.reset(plan.estBytes)
        if (plan.srcMime == MimeTypes.VIDEO_AV1 && !Enc.canDecode(MimeTypes.VIDEO_AV1)) {
            fail(j, "Video gốc là AV1 nhưng máy không có bộ giải mã AV1 (cần decoder phần mềm như dav1d). Hãy thử video gốc H.264/H.265."); return
        }
        if (j.fps > 0 && plan.fps > 0 && j.fps >= plan.fps - 0.5) j.msg += "Giữ FPS gốc (${fmtFps(plan.fps)}) vì mức đặt không thấp hơn. "
        val effFps = if (j.fps > 0 && (plan.fps <= 0 || j.fps < plan.fps - 0.5)) j.fps else plan.fps
        // Kiểm tra encoder trước khi chạy để tránh crash / lỗi khó hiểu (nhất là AV1)
        val chk = if (hw) Enc.preflight(j.mime, 1, plan.w, plan.h, effFps, plan.bitrate, j.fast)
            else Enc.Check(true, "", plan.bitrate, if (j.enc == 4) "svt-av1" else if (j.enc == 3) "libaom" else "ffmpeg")
        if (!chk.ok) { if (hw) fallbackSw(j, chk.msg) else fail(j, chk.msg); return }
        curChk = chk
        VLog.add(j.logFile, "Kế hoạch: ${plan.w}x${plan.h} fps=${plan.fps} thời lượng=${plan.durSec}s bitrate gốc=${plan.srcVideoBps.toLong()} -> bitrate đích=${chk.bitrate} encoder=${chk.name} mode=${chk.bitrateMode} heat=${Thermal.label()}")
        j.brMbps = chk.bitrate / 1e6
        update(j)
        startEncode(j, chk.bitrate, true)
    }

    private fun spaceOk(path: String, need: Long): Boolean =
        try { StatFs(path).availableBytes >= need } catch (_: Exception) { true }

    private fun startEncode(j: Job, br: Int, tryDirect: Boolean) {
        val my = runId
        curBr = br
        val need = j.estBytes
        var outPath = ""
        direct = false; fileTmp = null; fileFin = null
        // H.264 / H.265 (kể cả video đã cắt / đổi tốc độ): FFmpeg. AV1: giải mã phần mềm + libaom / SVT-AV1
        val useFf = j.enc != 1 && j.mime != MimeTypes.VIDEO_AV1
        if (tryDirect && Storage.hasAll(this)) {
            // Có quyền toàn bộ file: ghi thẳng vào thư mục đích bằng đường dẫn thật (không qua bộ nhớ đệm)
            try {
                val src = Storage.srcFile(this, j.uri)
                val dir = Storage.outDir(src, j.sameDir, j.outDir)
                if (need > 0 && !spaceOk(dir.absolutePath, need)) throw IOException("Không đủ bộ nhớ: cần trống ~${humanSize(need)}")
                val fin = Storage.unique(dir, outName(j))
                val tmp = File(dir, ".${fin.name}.part")
                tmp.delete()
                if (!tmp.createNewFile()) throw IOException("không tạo được file tạm")
                fileTmp = tmp; fileFin = fin; outPath = tmp.absolutePath
            } catch (e: Exception) {
                val low = e.message?.startsWith("Không đủ bộ nhớ") == true
                discardOutput()
                if (low) { fail(j, e.message ?: "Không đủ bộ nhớ"); return }
            }
        }
        if (tryDirect && !useFf && fileTmp == null) {
            try {
                if (j.outDir == null && need > 0 && !spaceOk(Environment.getExternalStorageDirectory().absolutePath, need))
                    throw IOException("Không đủ bộ nhớ: cần trống ~${humanSize(need)}")
                val u = createTarget(j)
                target = u
                val p = contentResolver.openFileDescriptor(u, "rw") ?: throw IOException("không mở được file đích")
                pfd = p; direct = true
                outPath = "/proc/self/fd/${p.fd}"
            } catch (e: Exception) {
                val low = e.message?.startsWith("Không đủ bộ nhớ") == true
                discardOutput()
                if (low) { fail(j, e.message ?: "Không đủ bộ nhớ"); return }
            }
        }
        if (!direct && fileTmp == null) {
            if (need > 0 && !spaceOk(cacheDir.absolutePath, need)) {
                fail(j, "Không đủ bộ nhớ: cần trống ~${humanSize(need)} cho file tạm, hiện còn ${humanSize(StatFs(cacheDir.absolutePath).availableBytes)}")
                return
            }
            val tmp = File(cacheDir, "out_${System.nanoTime()}.mp4")
            tmpFile = tmp; outPath = tmp.absolutePath
        }

        VLog.add(j.logFile, "Đường xử lý: ${if (useFf) "FFmpeg (phần mềm)" else "Media3 Transformer"} · bitrate=$br ghi trực tiếp=${direct || fileTmp != null} giải mã phần mềm=$forceSwDec")
        if (useFf) { startFfmpeg(j, br, outPath, my); return }
        if (j.hw2 && j.enc == 1 && j.mime != MimeTypes.VIDEO_AV1) { startTranscoder(j, br, outPath, my); return }

        val chk = curChk
        val vb = VideoEncoderSettings.Builder().setBitrate(br)
            .setBitrateMode(chk?.bitrateMode ?: if (j.fast) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                            else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        // Keyframe mỗi 1 giây: nếu có khung lỗi thì không kéo dài, và tua mượt hơn
        if (j.enc == 1) vb.setiFrameIntervalSeconds(1f)
        // AV1: không ép operating-rate/priority vì một số encoder AV1 xử lý sai và làm app dừng đột ngột
        // Mặc định TẮT: operating-rate tối đa + priority 1 làm encoder phần cứng của một số máy (Samsung/Exynos) xuất khung xanh lá đặc
        // khi quay màn hình (VFR). Đặt USE_PERF_PARAMS = true nếu muốn thử lại để encode nhanh hơn.
        // Media3 TỰ đặt operating-rate tối đa + priority=1 nếu app không nói gì (xem log ACodec), nên phải tắt rõ ràng bằng RATE_UNSET
        if (!USE_PERF_PARAMS && j.mime != MimeTypes.VIDEO_AV1) {
            try {
                val unset = VideoEncoderSettings::class.java.getField("RATE_UNSET").getInt(null)
                vb.javaClass.getMethod("setEncoderPerformanceParameters", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                    .invoke(vb, unset, unset)
                VLog.add(j.logFile, "Đã tắt operating-rate/priority mặc định của Media3")
            } catch (e: Throwable) { VLog.add(j.logFile, "Không tắt được operating-rate/priority: $e") }
        }
        val defEnc = DefaultEncoderFactory.Builder(this)
            .setEnableFallback(false)
            .setVideoEncoderSelector(Enc.selector(if (j.enc >= 3) 0 else if (forceSw) 2 else j.enc, if (j.enc >= 3) null else chk?.name))
            .setRequestedVideoEncoderSettings(vb.build())
            .build()
        val outFps = if (j.fps > 0 && (j.srcFps <= 0 || j.fps < j.srcFps - 0.5)) j.fps else j.srcFps
        val enc: Codec.EncoderFactory = if (j.enc >= 3) AomEncoderFactory(defEnc, br, outFps, j.fast,
            if (!j.fast && j.level == 0 && j.targetMb <= 0) (if (j.enc == 4) Levels.SVT_CRF else Levels.LIBAOM_CQ_LEVEL) else 0, j.enc == 4) else defEnc

        val wasDirect = direct
        val fileTmpUsed = fileTmp; val fileFinUsed = fileFin
        val tmpUsed = tmpFile
        val t = Transformer.Builder(this)
            .setVideoMimeType(j.mime)
            .setEncoderFactory(enc)
            .apply { if (forceSwDec) setAssetLoaderFactory(softDecoderLoader()) }
            .apply { if (j.enc >= 3) { setMuxerFactory(InAppMp4Muxer.Factory()); setMaxDelayBetweenMuxerSamplesMs(androidx.media3.common.C.TIME_UNSET) } }
            .addListener(object : Transformer.Listener {
                override fun onCompleted(c: Composition, r: ExportResult) {
                    if (runId != my) return
                    CrashGuard.clear(this@ConvertService)
                    VLog.add(j.logFile, "Transformer xong: encoder=${r.videoEncoderName} số khung=${r.videoFrameCount} bitrate TB=${r.averageVideoBitrate}")
                    if (wasDirect) completeDirect(j, my)
                    else if (fileTmpUsed != null && fileFinUsed != null) completeFile(j, fileTmpUsed, fileFinUsed, my)
                    else saveFromTmp(j, tmpUsed!!, my)
                }
                override fun onError(c: Composition, r: ExportResult, e: ExportException) {
                    if (runId != my) return
                    transformer = null
                    VLog.add(j.logFile, "Transformer LỖI ${e.errorCodeName}\n" + android.util.Log.getStackTraceString(e))
                    // Không dùng ERROR_CODE_UNSPECIFIED (1000): lỗi libaom/SVT-AV1 cũng mang mã này, thử lại bằng file tạm là vô nghĩa
                    val ioLike = e.errorCode in IO_LIKE_CODES
                    android.util.Log.e("VideoConv", "Export lỗi ${e.errorCodeName}", e)
                    val detail = errDetail(e)
                    discardOutput()
                    if ((wasDirect || fileTmpUsed != null) && ioLike) {
                        restartClock(j)
                        j.msg = "Máy không cho ghi trực tiếp, đã chuyển sang file tạm. "
                        startEncode(j, br, false)
                    } else if (j.enc == 1) fallbackSw(j, e.errorCodeName)
                    else fail(j, "Lỗi: ${e.errorCodeName}" + (if (detail.isNotEmpty()) "\n$detail" else ""))
                }
            }).build()
        transformer = t
        // Giảm FPS bằng cách bỏ bớt khung hình (chỉ giảm được, không tăng)
        val dropFps = if (j.fps > 0 && (j.srcFps <= 0 || j.fps < j.srcFps - 0.5)) j.fps else 0.0
        val edited = EditedMediaItem.Builder(MediaItem.fromUri(j.uri)).apply {
            if (dropFps > 0) setEffects(Effects(emptyList(), listOf(FrameDropEffect.createDefaultFrameDropEffect(dropFps.toFloat()))))
        }.build()
        val segs = j.segs
        try {
            CrashGuard.mark(this, j.mime)      // nếu app chết ngay trong encoder, lần sau sẽ báo đúng nguyên nhân
            if (segs == null) t.start(
                Composition.Builder(EditedMediaItemSequence.Builder(edited).build())
                    .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL).build(), outPath)
            else t.start(buildComposition(j, segs, dropFps), outPath)
        } catch (e: Throwable) {
            CrashGuard.clear(this)
            val why = e.message ?: e.javaClass.simpleName
            VLog.add(j.logFile, "Không khởi động được Transformer\n" + android.util.Log.getStackTraceString(e))
            if (j.enc == 1) fallbackSw(j, why) else fail(j, "Không khởi động được bộ mã hoá ${codecLabel(j.mime)}: $why")
            return
        }
        poll(t, j, my)
    }


    // Đường "Phần cứng 2": giải mã + OpenGL + mã hoá bằng deepmedia/Transcoder
    private fun startTranscoder(j: Job, br: Int, outPath: String, my: Int) {
        val wasDirect = direct
        val part = fileTmp; val fin = fileFin; val tmp = tmpFile
        fun failed(e: Throwable) {
            hw2Task = null
            VLog.add(j.logFile, "Transcoder LỖI\n" + android.util.Log.getStackTraceString(e))
            fallbackSw(j, "Transcoder: ${e.message ?: e.javaClass.simpleName}")
        }
        try {
            val segs = j.segs
            if (segs != null && segs.any { Math.abs(it.sp - segs[0].sp) > 0.001f })
                throw IllegalStateException("chưa hỗ trợ mỗi đoạn một tốc độ khác nhau")
            val b = com.otaliastudios.transcoder.Transcoder.into(outPath)
            fun source() = com.otaliastudios.transcoder.source.UriDataSource(this, j.uri)
            if (segs == null) b.addDataSource(source())
            else {
                val endUs = (j.durSecSrc * 1_000_000).toLong()
                segs.forEach { c ->
                    b.addDataSource(
                        if (c.e * 1000 >= endUs - 80_000) com.otaliastudios.transcoder.source.ClipDataSource(source(), c.s * 1000)
                        else com.otaliastudios.transcoder.source.ClipDataSource(source(), c.s * 1000, c.e * 1000))
                }
                if (Math.abs(segs[0].sp - 1f) > 0.001f) b.setSpeed(segs[0].sp)
            }
            val fps = outFpsOf(j).let { if (it >= 1.0) Math.round(it).toInt() else 30 }
            val video = com.otaliastudios.transcoder.strategy.DefaultVideoStrategy.Builder()
                .mimeType(j.mime).bitRate(br.toLong()).frameRate(fps).keyFrameInterval(1f).build()
            VLog.add(j.logFile, "Transcoder: mime=${j.mime} bitrate=$br fps tối đa=$fps")
            // Không cắt / đổi tốc độ và tiếng đã là AAC: chép thẳng, khỏi giải mã rồi mã hoá lại
            if (segs == null && canCopyAudio(j.uri)) {
                b.setAudioTrackStrategy(com.otaliastudios.transcoder.strategy.PassThroughTrackStrategy())
                VLog.add(j.logFile, "Transcoder: chép thẳng tiếng AAC")
            }
            var lastUi = 0L
            hw2Task = b.setVideoTrackStrategy(video)
                .setListenerHandler(main)
                .setListener(object : com.otaliastudios.transcoder.TranscoderListener {
                    override fun onTranscodeProgress(progress: Double) {
                        if (runId != my || progress < 0) return
                        val now = SystemClock.elapsedRealtime()
                        j.progress = (progress * 100).toInt().coerceIn(0, 99)
                        j.eta.push((now - j.t0) / 1000.0, progress); j.eta.tick(now)
                        if (now - lastUi >= 500) { lastUi = now; update(j) }
                    }
                    override fun onTranscodeCompleted(successCode: Int) {
                        if (runId != my) return
                        hw2Task = null
                        CrashGuard.clear(this@ConvertService)
                        val took = (SystemClock.elapsedRealtime() - j.t0) / 1000.0
                        VLog.add(j.logFile, "Transcoder xong, mã $successCode · ${"%.1f".format(took)}s cho ${"%.1f".format(j.durSec)}s video = ${"%.2f".format(j.durSec / took)}x")
                        if (wasDirect) completeDirect(j, my)
                        else if (part != null && fin != null) completeFile(j, part, fin, my)
                        else saveFromTmp(j, tmp!!, my)
                    }
                    override fun onTranscodeCanceled() {}
                    override fun onTranscodeFailed(exception: Throwable) { if (runId == my) failed(exception) }
                }).transcode()
            CrashGuard.mark(this, j.mime)
        } catch (e: Throwable) { failed(e) }
    }

    private fun canCopyAudio(uri: Uri): Boolean {
        val ex = android.media.MediaExtractor()
        return try {
            ex.setDataSource(this, uri, null)
            val f = (0 until ex.trackCount).map { ex.getTrackFormat(it) }
                .firstOrNull { it.getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
            f != null && f.getString(android.media.MediaFormat.KEY_MIME) == "audio/mp4a-latm" &&
                f.containsKey(android.media.MediaFormat.KEY_MAX_INPUT_SIZE)
        } catch (_: Exception) { false } finally { ex.release() }
    }

    // Cắt từng đoạn, đổi tốc độ rồi nối lại
    private fun editFilter(segs: List<Clip>, audio: Boolean, even: String): String {
        val f = StringBuilder()
        segs.forEachIndexed { i, c ->
            val range = "start=${c.s / 1000.0}:end=${c.e / 1000.0}"
            f.append("[0:v:0]trim=$range,setpts=(PTS-STARTPTS)/${c.sp}[v$i];")
            if (audio) {
                var sp = c.sp.toDouble()
                val tempo = ArrayList<String>()
                while (sp < 0.5) { tempo.add("atempo=0.5"); sp /= 0.5 }   // atempo tối thiểu 0.5
                tempo.add("atempo=$sp")
                f.append("[0:a:0]atrim=$range,asetpts=PTS-STARTPTS,${tempo.joinToString(",")}[a$i];")
            }
        }
        segs.indices.forEach { f.append("[v$it]"); if (audio) f.append("[a$it]") }
        f.append("concat=n=${segs.size}:v=1:a=${if (audio) 1 else 0}[vc]")
        if (audio) f.append("[a]")
        f.append(";[vc]$even[v]")
        return f.toString()
    }

    private fun startFfmpeg(j: Job, br: Int, outPath: String, my: Int) {
        val wasTmp = tmpFile; val part = fileTmp; val fin = fileFin
        val outFps = outFpsOf(j)
        val args = mutableListOf("-hide_banner", "-nostdin", "-y")
        val even = "scale=trunc(iw/2)*2:trunc(ih/2)*2"
        var segs = j.segs
        val only = segs?.singleOrNull()?.takeIf { Math.abs(it.sp - 1f) < 0.001f }
        if (only != null) {
            args += listOf("-ss", (only.s / 1000.0).toString(), "-t", ((only.e - only.s) / 1000.0).toString())
            segs = null
        }
        args += listOf("-i", FFmpegKitConfig.getSafParameterForRead(this, j.uri))
        if (segs == null) args += listOf("-map", "0:v:0", "-map", "0:a:0?", "-vf", even)
        else args += listOf("-filter_complex", editFilter(segs, j.hasAudio, even), "-map", "[v]") +
            (if (j.hasAudio) listOf("-map", "[a]") else emptyList())
        args += listOf("-sn", "-dn", "-map_metadata", "0",
            "-c:v", if (j.mime == MimeTypes.VIDEO_H265) "libx265" else "libx264",
            "-preset", if (j.fast) "superfast" else "veryfast", "-pix_fmt", "yuv420p")
        if (j.targetMb <= 0 && j.capMbps <= 0) {
            val crf = (if (j.mime == MimeTypes.VIDEO_H265) intArrayOf(22, 25, 28) else intArrayOf(19, 21, 24))[j.level.coerceIn(0, 2)]
            args += listOf("-crf", crf.toString())
        } else args += listOf("-b:v", br.toString(), "-maxrate", (br * 3L / 2).toString(), "-bufsize", (br * 3L).toString())
        if (j.fps > 0 && outFps == j.fps) args += listOf("-fpsmax", j.fps.toString())
        if (j.mime == MimeTypes.VIDEO_H265) {
            // Video VFR (quay màn hình, 90k tbr) / sau concat không có FPS rõ ràng -> x265 tưởng FPS cực lớn,
            // chia mỗi khung vài bit và kẹt ở q=51. Báo FPS thật cho bộ điều khiển bitrate (không đổi mốc thời gian khung hình).
            val rcFps = if (outFps in 1.0..240.0) Math.round(outFps) else 30L
            args += listOf("-tag:v", "hvc1", "-x265-params", "fps=$rcFps")
        }
        args += listOf("-c:a", "aac", "-b:a", "192k", "-movflags", "+faststart", "-f", "mp4", outPath)
        val totalMs = j.durSec * 1000.0
        VLog.add(j.logFile, "FFmpeg args: " + args.joinToString(" "))
        ffSession = FFmpegKit.executeWithArgumentsAsync(args.toTypedArray(), { s ->
            main.post {
                if (runId != my) return@post
                ffSession = null
                VLog.add(j.logFile, "FFmpeg kết thúc, mã ${s.getReturnCode()}\n" + s.getAllLogsAsString().takeLast(60_000))
                if (ReturnCode.isSuccess(s.getReturnCode())) {
                    if (part != null && fin != null) completeFile(j, part, fin, my) else saveFromTmp(j, wasTmp!!, my)
                } else fail(j, "Lỗi FFmpeg:\n" + s.getAllLogsAsString().takeLast(400))
            }
        }, null, { st ->
            main.post {
                if (runId != my || j.state != St.RUN || totalMs <= 0) return@post
                val p = (st.time.toDouble() / totalMs).coerceIn(0.0, 0.99)
                val now = SystemClock.elapsedRealtime()
                j.progress = (p * 100).toInt()
                j.eta.push((now - j.t0) / 1000.0, p); j.eta.tick(now)
                j.szp.push(p, (part ?: wasTmp)?.length() ?: 0L)
                update(j)
            }
        })
    }

    // Video đã chỉnh sửa: mỗi đoạn là một EditedMediaItem (cắt theo mốc + đổi tốc độ), nối theo thứ tự
    private fun buildComposition(j: Job, segs: List<Clip>, dropFps: Double): Composition {
        val srcEnd = (j.durSecSrc * 1000).toLong()
        val items = segs.map { c ->
            val clip = MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(c.s)
                .setEndPositionMs(if (srcEnd > 0 && c.e >= srcEnd - 80) androidx.media3.common.C.TIME_END_OF_SOURCE else c.e)
                .build()
            val mi = MediaItem.Builder().setUri(j.uri).setClippingConfiguration(clip).build()
            val audio = ArrayList<androidx.media3.common.audio.AudioProcessor>()
            val video = ArrayList<androidx.media3.common.Effect>()
            if (Math.abs(c.sp - 1f) > 0.001f) {
                audio.add(androidx.media3.common.audio.SonicAudioProcessor().apply { setSpeed(c.sp); setPitch(1f) })
                video.add(androidx.media3.effect.SpeedChangeEffect(c.sp))
            }
            if (dropFps > 0) video.add(FrameDropEffect.createDefaultFrameDropEffect(dropFps.toFloat()))
            EditedMediaItem.Builder(mi).setEffects(Effects(audio, video)).build()
        }
        val seq = EditedMediaItemSequence.Builder(items[0]).apply { for (k in 1 until items.size) addItem(items[k]) }.build()
        return Composition.Builder(seq).setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL).build()
    }

    // Gom message của cả chuỗi cause để hiện ra chuỗi lỗi gốc (vd. "libaom: aom_codec_encode: ...")
    private fun errDetail(e: Throwable): String {
        val parts = ArrayList<String>()
        var t: Throwable? = e.cause; var n = 0
        while (t != null && n < 5) {
            val m = t.message?.trim()
            if (!m.isNullOrEmpty() && parts.none { it.contains(m) }) parts += m
            t = t.cause; n++
        }
        return parts.joinToString(" ← ").take(400)
    }

    private fun outName(j: Job): String {
        val base = j.name.substringBeforeLast('.')
        val tag = when (j.mime) { MimeTypes.VIDEO_H265 -> "h265"; MimeTypes.VIDEO_AV1 -> "av1"; else -> "h264" }
        return "${base}${if (j.segs != null) "_edit" else ""}_$tag.mp4"
    }

    private fun outFpsOf(j: Job): Double = if (j.fps > 0 && (j.srcFps <= 0 || j.fps < j.srcFps - 0.5)) j.fps else j.srcFps

    private fun expect(j: Job) = Verify.Expect((j.durSec * 1000).toLong(), j.srcW, j.srcH, j.mime, j.hasAudio, if (j.segs != null) 0.0 else outFpsOf(j), if (j.segs == null) j.uri else null, j.enc == 1, j.logFile)

    // Asset loader chỉ dùng decoder phần mềm (c2.android.*/OMX.google.*); không có thì dùng mặc định
    private fun softDecoderLoader(): AssetLoader.Factory {
        val sel = androidx.media3.exoplayer.mediacodec.MediaCodecSelector { mime, secure, tunneling ->
            val all = androidx.media3.exoplayer.mediacodec.MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling)
            val sw = all.filter { it.softwareOnly }
            if (sw.isNotEmpty()) sw else all
        }
        val df = DefaultDecoderFactory.Builder(this).setMediaCodecSelector(sel).setEnableDecoderFallback(true).build()
        return DefaultAssetLoaderFactory(this, df, androidx.media3.common.util.Clock.DEFAULT)
    }

    private fun retryAfterBad(j: Job, why: String) {
        j.verifying = false
        if (j.enc == 1) fallbackSw(j, why)
        else fail(j, "File mới bị lỗi ($why), đã giữ nguyên file gốc.")
    }

    // Bỏ file hỏng rồi xếp job chạy lại bằng phần mềm (file gốc chưa bị đụng tới)
    private fun fallbackSw(j: Job, why: String) {
        VLog.add(j.logFile, "CHUYỂN SANG PHẦN MỀM: $why")
        VLog.logcat(j.logFile)
        discardOutput(); transformer = null
        j.noHw = why.take(120); j.state = St.WAIT; current = null
        next()
    }

    private fun restartClock(j: Job) {
        val now = SystemClock.elapsedRealtime()
        j.progress = 0; j.t0 = now; j.wallStart = System.currentTimeMillis()
        j.eta.reset(now); j.szp.reset(j.estBytes)
    }

    private fun fail(j: Job, m: String) {
        j.state = St.ERR; j.msg = m
        VLog.add(j.logFile, "THẤT BẠI: $m")
        VLog.logcat(j.logFile)
        discardOutput(); transformer = null
        update(j); current = null; next()
    }

    private fun poll(t: Transformer, j: Job, my: Int) {
        if (runId != my || transformer !== t || j.state != St.RUN) return
        val h = ProgressHolder()
        val now = SystemClock.elapsedRealtime()
        if (t.getProgress(h) != Transformer.PROGRESS_STATE_NOT_STARTED) {
            j.progress = h.progress
            j.eta.push((now - j.t0) / 1000.0, h.progress / 100.0)
            val sz = if (direct) (try { pfd?.statSize ?: 0L } catch (_: Exception) { 0L }) else (tmpFile?.length() ?: 0L)
            j.szp.push(h.progress / 100.0, sz)
        }
        j.eta.tick(now)
        update(j)
        main.postDelayed({ poll(t, j, my) }, 500)
    }

    // ---------- Hoàn tất ----------
    private fun completeDirect(j: Job, my: Int) {
        j.progress = 100
        val sz = try { pfd?.statSize ?: 0L } catch (_: Exception) { 0L }
        if (j.keepTime && j.tCreate > 0 && sz > 0) pfd?.let { patchFd(it, j.tCreate) }
        try { pfd?.close() } catch (_: Exception) {}
        pfd = null
        val u = target
        if (u == null || sz <= 0) {
            discardOutput(); transformer = null
            restartClock(j)
            j.msg = "Máy không cho ghi trực tiếp, đã chuyển sang file tạm. "
            startEncode(j, curBr, false); return
        }
        transformer = null
        j.outBytes = sz
        // Chỉ xem nhanh thời lượng trước khi hoàn tất / xoá file gốc
        j.state = St.SAVE; j.verifying = true; j.savePct = 0; j.saveSpeed = 0.0; j.saveEta = -1.0
        update(j)
        Thread {
            val res = Verify.check(this, u, null, expect(j))
            main.post {
                if (runId != my) return@post
                j.verifying = false
                val er = res.err
                if (er != null) retryAfterBad(j, er)      // discardOutput() xoá file mới (target), giữ nguyên file gốc
                else { target = null; finalizeOk(j, u, res.warn); update(j); current = null; next() }
            }
        }.start()
    }

    // Chế độ toàn bộ file: file tạm nằm cùng thư mục đích -> kiểm tra -> đổi tên (không copy) -> thay file gốc
    private fun completeFile(j: Job, tmp: File, fin: File, my: Int) {
        j.state = St.SAVE; j.progress = 100; j.verifying = true
        j.savePct = 0; j.saveSpeed = 0.0; j.saveEta = -1.0
        update(j)
        Thread {
            var bad: String? = null; var saveErr: String? = null
            var note = ""; var renamed = false
            try {
                if (j.keepTime && j.tCreate > 0) patchFile(tmp, j.tCreate)
                val res = Verify.check(this, null, tmp, expect(j))
                if (runId != my) throw StopEx()
                bad = res.err
                val warn = res.warn
                if (bad == null) {
                    val len = tmp.length()
                    if (!tmp.renameTo(fin)) { tmp.copyTo(fin, true); tmp.delete() }
                    renamed = true
                    if (fin.length() != len || len <= 0) throw IOException("file ghi ra không đầy đủ")
                    if (j.keepTime && j.tMod > 0) fin.setLastModified(j.tMod)
                    j.outBytes = len
                    var cur = fin
                    note = "Đã lưu ${fin.name}"
                    val src = Storage.srcFile(this, j.uri)
                    if (j.deleteOriginal) {
                        if (warn != null) note += " · giữ file gốc ($warn)"
                        else {
                            // Nguyên tắc: KHÔNG BAO GIỜ xoá file gốc trước khi file mới đã nằm đúng chỗ và kiểm tra đủ dung lượng.
                            var handled = false
                            if (src != null && src != fin && src.exists() && cur.parentFile == src.parentFile) {
                                val want = File(src.parentFile, src.nameWithoutExtension + ".mp4")
                                if (want.name.equals(src.name, ignoreCase = true)) {
                                    // Gốc đã là .mp4: ghi đè bằng rename (nguyên tử), không xoá trước
                                    if (cur.renameTo(src) && src.exists() && src.length() == len) {
                                        cur = src; handled = true
                                        note = "Đã thay file gốc bằng ${src.name}"
                                    } else {
                                        note += " · không thay được file gốc, đã giữ cả hai"
                                        handled = true
                                    }
                                } else if (!want.exists() && cur.renameTo(want)) {
                                    // Gốc là mov/mkv/avi...: đổi tên file mới thành <tên gốc>.mp4 rồi mới xoá gốc
                                    if (want.exists() && want.length() == len) {
                                        cur = want; handled = true
                                        Storage.scan(this, cur)
                                        val gone = src.delete() || deleteDoc(j.uri)
                                        note = if (gone) "Đã thay file gốc bằng ${want.name}"
                                               else "Đã lưu ${want.name} · không xoá được file gốc"
                                    } else if (want.exists() && !cur.exists()) want.renameTo(cur)
                                }
                            }
                            if (!handled) {
                                // Không cùng thư mục / không biết đường dẫn thật: chỉ xoá gốc khi file mới còn nguyên
                                if (cur.exists() && cur.length() == len) {
                                    val gone = (src != null && src != fin && src.exists() && src.delete()) || deleteDoc(j.uri)
                                    note += if (gone) " · đã xoá file gốc" else " · không xoá được file gốc"
                                } else note += " · giữ file gốc (file mới không còn nguyên)"
                            }
                            if (src != null) Storage.scan(this, src)
                        }
                    } else if (warn != null) note += " · ⚠ $warn"
                    Storage.scan(this, cur)
                }
            } catch (e: StopEx) {
                tmp.delete(); return@Thread
            } catch (e: Exception) {
                saveErr = if ((e.message ?: "").let { it.contains("ENOSPC") || it.contains("No space", true) })
                    "Hết bộ nhớ khi lưu. Hãy dọn thêm chỗ trống hoặc chọn thư mục ở thẻ nhớ."
                else "Lỗi lưu: ${e.message}"
            }
            if (bad != null || saveErr != null) { tmp.delete(); if (renamed) fin.delete() }
            main.post {
                if (runId != my) return@post
                j.verifying = false
                fileTmp = null; fileFin = null
                val b = bad; val se = saveErr
                if (se != null) fail(j, se)
                else if (b != null) retryAfterBad(j, b)
                else {
                    transformer = null
                    j.msg += note
                    VLog.add(j.logFile, "Hoàn tất: ${j.outBytes} byte · ${j.msg}")
                    VLog.logcat(j.logFile)
                    j.state = St.DONE; j.progress = 100
                    update(j); current = null; next()
                }
            }
        }.start()
    }

    private fun saveFromTmp(j: Job, tmp: File, my: Int) {
        j.state = St.SAVE; j.progress = 100; j.verifying = true; j.savePct = 0; update(j)
        Thread {
            var u: Uri? = null
            var warn: String? = null
            try {
                if (j.keepTime && j.tCreate > 0) patchFile(tmp, j.tCreate)
                // Kiểm tra file tạm TRƯỚC khi ghi ra thư mục đích
                val res = Verify.check(this, null, tmp, expect(j))
                if (runId != my) throw StopEx()
                val er = res.err
                if (er != null) {
                    tmp.delete()
                    main.post { if (runId == my) { tmpFile = null; j.verifying = false; retryAfterBad(j, er) } }
                    return@Thread
                }
                warn = res.warn
                j.verifying = false
                u = createTarget(j)
                var copied = 0L
                val total = tmp.length(); val ts = SystemClock.elapsedRealtime(); var lastUi = 0L
                j.savePct = 0; j.saveEta = -1.0; j.saveSpeed = 0.0
                contentResolver.openOutputStream(u, "w")!!.use { o ->
                    tmp.inputStream().use { ins ->
                        val buf = ByteArray(1 shl 20)
                        while (true) {
                            if (runId != my) throw StopEx()
                            val n = ins.read(buf); if (n < 0) break
                            o.write(buf, 0, n); copied += n
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastUi >= 300) {
                                lastUi = now
                                val el = (now - ts) / 1000.0
                                val sp = if (el > 0.5) copied / el else 0.0
                                j.savePct = if (total > 0) (copied * 100 / total).toInt() else 0
                                j.saveSpeed = sp / 1048576.0
                                j.saveEta = if (sp > 0) (total - copied) / sp else -1.0
                                update(j)
                            }
                        }
                    }
                }
                if (runId != my) throw StopEx()
                j.savePct = 100
                if (copied <= 0 || copied != tmp.length()) throw IOException("file ghi ra không đầy đủ")
                j.outBytes = copied
                finalizeOk(j, u, warn); j.state = St.DONE
            } catch (e: StopEx) {
                u?.let { deleteDoc(it) }; tmp.delete(); return@Thread
            } catch (e: Exception) {
                u?.let { deleteDoc(it) }
                j.verifying = false
                j.state = St.ERR
                VLog.add(j.logFile, "Lỗi lưu\n" + android.util.Log.getStackTraceString(e))
                j.msg = if ((e.message ?: "").let { it.contains("ENOSPC") || it.contains("No space", true) })
                    "Hết bộ nhớ khi lưu. Hãy dọn thêm chỗ trống hoặc chọn thư mục ở thẻ nhớ."
                else "Lỗi lưu: ${e.message}"
            }
            tmp.delete()
            main.post { if (runId == my) { tmpFile = null; transformer = null; update(j); current = null; next() } }
        }.start()
    }

    private fun finalizeOk(j: Job, u: Uri, warn: String? = null) {
        val keep = j.keepTime && j.tMod > 0
        if (keep) setMtime(u, j.tMod)
        if (u.authority == MediaStore.AUTHORITY) {
            val ok = try {
                contentResolver.update(u, ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                    if (keep) {
                        put(MediaStore.Video.Media.DATE_TAKEN, j.tCreate)
                        put(MediaStore.Video.Media.DATE_MODIFIED, j.tMod / 1000)
                        put(MediaStore.Video.Media.DATE_ADDED, j.tMod / 1000)
                    }
                }, null, null) > 0
            } catch (_: Exception) { false }
            if (!ok) {
                try { contentResolver.update(u, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null) } catch (_: Exception) {}
                if (keep) setDates(u, j.tCreate, j.tMod)
            }
            if (keep) { val c = j.tCreate; val m = j.tMod; main.postDelayed({ setDates(u, c, m) }, 4000) }
        }
        VLog.add(j.logFile, "Hoàn tất: ${j.outBytes} byte")
        VLog.logcat(j.logFile)
        j.state = St.DONE; j.progress = 100
        j.msg += "Đã lưu ${nameOfUri(u)}${where(u)}"
        // Tới đây file mới đã qua Verify.check; kiểm tra thêm lần cuối là nó còn nguyên rồi mới được xoá file gốc
        if (j.deleteOriginal) {
            val intact = j.outBytes > 0 && sizeOf(u) == j.outBytes
            j.msg += if (warn != null) " · giữ file gốc ($warn)"
                     else if (!intact) " · giữ file gốc (không xác nhận được file mới)"
                     else if (deleteDoc(j.uri)) " · đã xoá file gốc" else " · không xoá được file gốc"
        } else if (warn != null) j.msg += " · ⚠ $warn"
    }

    // ---------- Mốc thời gian gốc ----------
    private fun readOrigTimes(j: Job) {
        var mod = 0L
        try {
            contentResolver.query(j.uri, arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use {
                if (it.moveToFirst() && !it.isNull(0)) mod = it.getLong(0)
            }
        } catch (_: Exception) {}
        var create = 0L
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(this, j.uri)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)?.let { create = parseMetaDate(it) }
        } catch (_: Exception) {} finally { r.release() }
        val min = 631152000000L
        if (mod < min) mod = 0L
        if (create < min) create = 0L
        if (create == 0L) create = mod
        if (mod == 0L) mod = create
        j.tCreate = create; j.tMod = mod
    }

    private fun parseMetaDate(s: String): Long = try {
        val f = java.text.SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.US)
        f.timeZone = java.util.TimeZone.getTimeZone("UTC")
        f.parse(s.substring(0, 15))?.time ?: 0L
    } catch (_: Exception) { 0L }

    private fun setMtime(u: Uri, ms: Long) {
        try { contentResolver.openFileDescriptor(u, "rw")?.use { p -> File("/proc/self/fd/${p.fd}").setLastModified(ms) } } catch (_: Exception) {}
    }

    private fun setDates(u: Uri, create: Long, mod: Long) {
        try {
            contentResolver.update(u, ContentValues().apply {
                put(MediaStore.Video.Media.DATE_TAKEN, create)
                put(MediaStore.Video.Media.DATE_MODIFIED, mod / 1000)
            }, null, null)
        } catch (_: Exception) {}
    }

    private fun patchFd(p: ParcelFileDescriptor, ms: Long) {
        try {
            ParcelFileDescriptor.AutoCloseInputStream(p.dup()).use { ins ->
                ParcelFileDescriptor.AutoCloseOutputStream(p.dup()).use { outs -> patchMp4(ins.channel, outs.channel, ms) }
            }
        } catch (_: Exception) {}
    }

    private fun patchFile(f: File, ms: Long) {
        try { RandomAccessFile(f, "rw").use { patchMp4(it.channel, it.channel, ms) } } catch (_: Exception) {}
    }

    private fun patchMp4(rd: FileChannel, wr: FileChannel, unixMs: Long) {
        val t = unixMs / 1000 + 2082844800L
        val size = rd.size()
        var pos = 0L
        val hdr = ByteBuffer.allocate(16)
        while (pos + 8 <= size) {
            hdr.clear()
            val n = rd.read(hdr, pos); if (n < 8) return
            var boxSize = hdr.getInt(0).toLong() and 0xFFFFFFFFL
            val type = hdr.getInt(4)
            var headerLen = 8
            if (boxSize == 1L) { if (n < 16) return; boxSize = hdr.getLong(8); headerLen = 16 }
            else if (boxSize == 0L) boxSize = size - pos
            if (boxSize < headerLen) return
            if (type == 0x6D6F6F76) {
                if (boxSize > 64L * 1024 * 1024) return
                val len = boxSize.toInt()
                val arr = ByteArray(len)
                val bb = ByteBuffer.wrap(arr)
                while (bb.hasRemaining()) { if (rd.read(bb, pos + bb.position()) < 0) return }
                patchBoxes(arr, headerLen, len, t)
                val out = ByteBuffer.wrap(arr)
                var wp = pos
                while (out.hasRemaining()) wp += wr.write(out, wp)
                try { wr.force(true) } catch (_: Exception) {}
                return
            }
            pos += boxSize
        }
    }

    private fun i32(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 255) shl 24) or ((b[o + 1].toInt() and 255) shl 16) or ((b[o + 2].toInt() and 255) shl 8) or (b[o + 3].toInt() and 255)

    private fun patchBoxes(b: ByteArray, start: Int, end: Int, t: Long) {
        var o = start
        while (o + 8 <= end) {
            val sz = i32(b, o)
            if (sz < 8 || o + sz > end) return
            when (i32(b, o + 4)) {
                0x6D766864, 0x746B6864, 0x6D646864 -> setTimes(b, o + 8, t)
                0x7472616B, 0x6D646961 -> patchBoxes(b, o + 8, o + sz, t)
            }
            o += sz
        }
    }

    private fun put(b: ByteArray, o: Int, v: Long, n: Int) { for (i in 0 until n) b[o + i] = (v shr (8 * (n - 1 - i))).toByte() }

    private fun setTimes(b: ByteArray, p: Int, t: Long) {
        if (b[p].toInt() == 1) { put(b, p + 4, t, 8); put(b, p + 12, t, 8) }
        else { val v = t and 0xFFFFFFFFL; put(b, p + 4, v, 4); put(b, p + 8, v, 4) }
    }

    // ---------- File đích ----------
    private fun createTarget(j: Job): Uri {
        val base = j.name.substringBeforeLast('.')
        val tag = when (j.mime) { MimeTypes.VIDEO_H265 -> "h265"; MimeTypes.VIDEO_AV1 -> "av1"; else -> "h264" }
        val fileName = "${base}_$tag.mp4"
        j.outDir?.let { dir ->
            try {
                val parent = DocumentsContract.buildDocumentUriUsingTree(dir, DocumentsContract.getTreeDocumentId(dir))
                DocumentsContract.createDocument(contentResolver, parent, "video/mp4", fileName)?.let { return it }
            } catch (_: Exception) {}
            if (!j.msg.contains("Movies/Converted")) j.msg += "Không ghi được vào thư mục đã chọn, đã lưu ở Movies/Converted. "
        }
        val v = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Converted")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        return contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v)
            ?: throw IOException("không tạo được file đầu ra")
    }

    // Cho biết file mới nằm ở đâu (vì không có quyền toàn bộ file thì nó KHÔNG nằm cạnh video gốc)
    private fun where(u: Uri): String {
        if (u.authority != MediaStore.AUTHORITY) return ""
        return try {
            contentResolver.query(u, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0)?.takeIf { p -> p.isNotEmpty() }?.let { p -> " (trong $p)" } else null
            } ?: ""
        } catch (_: Exception) { "" }
    }

    private fun sizeOf(u: Uri): Long = try {
        contentResolver.query(u, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { if (it.moveToFirst()) it.getLong(0) else 0L } ?: 0L
    } catch (_: Exception) { 0L }

    private fun nameOfUri(u: Uri): String = try {
        contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "video"
    } catch (_: Exception) { "video" }

    private fun outDurMs(u: Uri): Long {
        val r = MediaMetadataRetriever()
        return try { r.setDataSource(this, u); r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L }
        catch (_: Exception) { 0L } finally { r.release() }
    }

    private fun deleteDoc(u: Uri): Boolean {
        try { if (DocumentsContract.isDocumentUri(this, u) && DocumentsContract.deleteDocument(contentResolver, u)) return true } catch (_: Exception) {}
        return try { contentResolver.delete(u, null, null) > 0 } catch (_: Exception) { false }
    }

    // Android 15+ (targetSdk 35): dataSync và mediaProcessing đều bị giới hạn ~6 giờ/24 giờ, hết hạn phải dừng ngay
    override fun onTimeout(startId: Int, fgsType: Int) {
        runCatching { stopAll() }
        stopSelf()
    }

    override fun onDestroy() {
        Thermal.stop()
        runId++
        transformer?.cancel(); hw2Task?.cancel(true); cancelFfmpeg(); discardOutput(); active = false
        wake?.takeIf { it.isHeld }?.release(); super.onDestroy()
    }
}

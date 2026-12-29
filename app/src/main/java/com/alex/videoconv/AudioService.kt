package com.alex.videoconv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.io.IOException

enum class AudioFmt(val label: String, val ext: String, val mime: String) {
    MP3("MP3", "mp3", "audio/mpeg"),
    M4A("M4A", "m4a", "audio/mp4"),
    OGG("OGG", "ogg", "audio/ogg"),
    WAV("WAV", "wav", "audio/x-wav")
}

class AudioJob(val uri: Uri, val name: String, val srcBytes: Long) {
    var state = St.WAIT
    var progress = 0
    var msg = ""
    var fmt = AudioFmt.MP3
    var kbps = 128
    var rate = 0          // 0 = giữ nguyên
    var mono = false
    var sameDir = false
}

/** Nén / đổi định dạng âm thanh, chạy nền, lần lượt từng tệp. */
class AudioService : Service() {
    companion object {
        val jobs = ArrayList<AudioJob>()
        var active = false
        var onChange: (() -> Unit)? = null
        const val ACT_STOP = "audio.stop"
        private const val CH = "audio"
        private const val NID = 7
    }

    private val main = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var sessionId = -1L
    private var current: AudioJob? = null
    private var tmp: File? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CH, "Đang nén âm thanh", NotificationManager.IMPORTANCE_LOW))
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "videoconv:audio").apply { acquire(6 * 60 * 60 * 1000L) }
    }

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        if (i?.action == ACT_STOP) { stopAll(); return START_NOT_STICKY }
        val n = notif("Đang chuẩn bị…", 0)
        if (Build.VERSION.SDK_INT >= 29) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(NID, n)
        active = true
        if (current == null) next()
        return START_NOT_STICKY
    }

    private fun notif(text: String, p: Int): Notification = Notification.Builder(this, CH)
        .setSmallIcon(R.drawable.ic_stat).setContentTitle("Nén âm thanh").setContentText(text)
        .setProgress(100, p, false).setOngoing(true).setOnlyAlertOnce(true)
        .setContentIntent(PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        .build()

    private fun notifyUi(j: AudioJob) {
        getSystemService(NotificationManager::class.java).notify(NID, notif(j.name, j.progress))
        onChange?.invoke()
    }

    private fun next() {
        val j = jobs.firstOrNull { it.state == St.WAIT }
        if (j == null) { finishAll(); return }
        current = j; j.state = St.RUN; j.progress = 0; j.msg = ""
        notifyUi(j)
        val out = File(cacheDir, "aud_${System.currentTimeMillis()}.${j.fmt.ext}")
        tmp = out
        try {
            val durMs = duration(j.uri)
            val args = mutableListOf("-hide_banner", "-nostdin", "-y",
                "-i", FFmpegKitConfig.getSafParameterForRead(this, j.uri),
                "-map", "0:a:0", "-vn", "-sn", "-dn", "-map_metadata", "0")
            when (j.fmt) {
                AudioFmt.MP3 -> args += listOf("-c:a", "libmp3lame", "-b:a", "${j.kbps}k", "-id3v2_version", "3")
                AudioFmt.M4A -> args += listOf("-c:a", "aac", "-b:a", "${j.kbps}k", "-movflags", "+faststart")
                // FFmpeg trong app không có libvorbis nên OGG dùng codec Opus
                AudioFmt.OGG -> args += listOf("-c:a", "libopus", "-b:a", "${minOf(j.kbps, 256)}k")
                AudioFmt.WAV -> args += listOf("-c:a", "pcm_s16le")
            }
            if (j.fmt == AudioFmt.OGG) args += listOf("-ar", "48000")   // Opus chỉ nhận 48 kHz
            else if (j.rate > 0) args += listOf("-ar", j.rate.toString())
            if (j.mono) args += listOf("-ac", "1")
            args += out.absolutePath
            val session = FFmpegKit.executeWithArgumentsAsync(args.toTypedArray(), { s ->
                main.post {
                    if (current !== j) return@post
                    if (ReturnCode.isSuccess(s.getReturnCode())) save(j, out)
                    else done(j, false, "Lỗi FFmpeg: " + s.getAllLogsAsString().takeLast(250))
                }
            }, null, { st ->
                main.post {
                    if (current !== j || durMs <= 0) return@post
                    val p = (st.time.toDouble() / durMs * 100).toInt().coerceIn(0, 99)
                    if (p != j.progress) { j.progress = p; notifyUi(j) }
                }
            })
            sessionId = session.getSessionId()
        } catch (e: Exception) {
            done(j, false, e.message ?: "Không đọc được tệp")
        }
    }

    private fun duration(u: Uri): Long {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(this, u)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
        } catch (_: Exception) { 0L } finally { r.release() }
    }

    /** Thư mục của tệp gốc (chỉ khi xác định chắc chắn được). */
    private fun srcDir(u: Uri): File? {
        if (u.authority == "com.android.externalstorage.documents") return Storage.srcFile(this, u)?.parentFile
        if (u.authority != "com.android.providers.media.documents") return null
        return try {
            val id = DocumentsContract.getDocumentId(u)
            val base = if (id.startsWith("video:")) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            val item = ContentUris.withAppendedId(base, id.substringAfter(':').toLong())
            contentResolver.query(item, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0)?.let { p -> File(p).parentFile } else null
            }
        } catch (_: Exception) { null }
    }

    private fun save(j: AudioJob, out: File) {
        val fileName = j.name.substringBeforeLast('.') + "." + j.fmt.ext
        val dir = if (j.sameDir && Storage.hasAll(this)) srcDir(j.uri) else null
        val size = out.length()
        Thread {
            val result = runCatching {
                if (dir != null && dir.canWrite()) {
                    val f = Storage.unique(dir, fileName)
                    out.copyTo(f); Storage.scan(this, f); f.absolutePath
                } else toMusic(this, out, fileName, j.fmt.mime)
            }
            main.post {
                if (current !== j) return@post
                result.fold(
                    { path -> done(j, true, "${mb(j.srcBytes)} → ${mb(size)}\n$path") },
                    { done(j, false, "Không lưu được: ${it.message}") })
            }
        }.start()
    }

    private fun toMusic(ctx: Context, src: File, name: String, mime: String): String {
        val cr = ctx.contentResolver
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Music/Converted")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val u = cr.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, v) ?: throw IOException("không tạo được tệp")
        try {
            (cr.openOutputStream(u) ?: throw IOException("không mở được tệp")).use { o -> src.inputStream().use { it.copyTo(o) } }
            cr.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) { cr.delete(u, null, null); throw e }
        return "Music/Converted/$name"
    }

    private fun mb(b: Long) = if (b <= 0) "?" else String.format("%.2f MB", b / 1048576.0)

    private fun done(j: AudioJob, ok: Boolean, msg: String) {
        tmp?.delete(); tmp = null
        j.state = if (ok) St.DONE else St.ERR; j.progress = if (ok) 100 else 0; j.msg = msg
        current = null; sessionId = -1L
        onChange?.invoke()
        next()
    }

    private fun stopAll() {
        if (sessionId >= 0) FFmpegKit.cancel(sessionId)
        current?.let { it.state = St.WAIT; it.progress = 0 }
        current = null; sessionId = -1L
        tmp?.delete(); tmp = null
        finishAll()
    }

    private fun finishAll() {
        active = false
        onChange?.invoke()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        wake?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }
}

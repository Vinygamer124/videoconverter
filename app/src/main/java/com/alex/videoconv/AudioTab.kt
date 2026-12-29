package com.alex.videoconv

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat

/** Giao diện tab "Nén âm thanh". */
class AudioTab(
    private val act: ComponentActivity,
    private val cSf: Int, private val cSv: Int, private val cTx: Int,
    private val cMu: Int, private val cAc: Int, private val cOk: Int, private val cEr: Int,
    private val pickFiles: () -> Unit
) {
    private val prefs = act.getSharedPreferences("settings", 0)
    private val rates = listOf(64, 96, 128, 192, 256, 320)
    private val samples = listOf(0, 48000, 44100, 22050)
    private var fmt = AudioFmt.values()[prefs.getInt("aFmt", 0).coerceIn(0, 3)]
    private var kbpsIdx = prefs.getInt("aKbps", 2).coerceIn(0, rates.lastIndex)
    private var rateIdx = prefs.getInt("aRate", 0).coerceIn(0, samples.lastIndex)
    private var mono = prefs.getBoolean("aMono", false)
    private var sameDir = prefs.getBoolean("aSame", false)

    val view = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    private val kbpsBox = column()
    private val rateBox = column()
    private val note = tv("", 12f, cMu)
    private val list = column()
    private val btnMain = tv("", 15f, Color.WHITE, true)

    init {
        val content = column().apply { setPadding(dp(16), dp(12), dp(16), dp(12)) }

        val card = column().apply { background = shape(cSf, 22); setPadding(dp(16), dp(14), dp(16), dp(14)) }
        card.addView(label("Định dạng"))
        card.addView(seg(AudioFmt.values().map { it.label }, fmt.ordinal) {
            fmt = AudioFmt.values()[it]; prefs.edit().putInt("aFmt", it).apply(); updateOptions()
        }, lp(top = 6))
        kbpsBox.addView(label("Bitrate (kbps) · càng thấp tệp càng nhỏ"))
        kbpsBox.addView(seg(rates.map { it.toString() }, kbpsIdx) {
            kbpsIdx = it; prefs.edit().putInt("aKbps", it).apply()
        }, lp(top = 6))
        card.addView(kbpsBox, lp(top = 12))
        rateBox.addView(label("Tần số lấy mẫu"))
        rateBox.addView(seg(listOf("Gốc", "48k", "44.1k", "22k"), rateIdx) {
            rateIdx = it; prefs.edit().putInt("aRate", it).apply()
        }, lp(top = 6))
        card.addView(rateBox, lp(top = 12))
        card.addView(label("Kênh"), lp(top = 12))
        card.addView(seg(listOf("Giữ nguyên", "Mono"), if (mono) 1 else 0) {
            mono = it == 1; prefs.edit().putBoolean("aMono", mono).apply()
        }, lp(top = 6))
        card.addView(Switch(act).apply {
            text = "Lưu cùng thư mục tệp gốc"; setTextColor(cTx); isChecked = sameDir
            setOnCheckedChangeListener { _, on ->
                sameDir = on; prefs.edit().putBoolean("aSame", on).apply()
                if (on && !Storage.hasAll(act)) Storage.requestAll(act)
            }
        }, lp(top = 12))
        card.addView(note, lp(top = 8))
        content.addView(card)

        val head = LinearLayout(act).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(tv("Hàng đợi", 17f, cTx, true), LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(tv("Xoá mục đã xong", 13f, cAc, true).apply {
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener { AudioService.jobs.removeAll { it.state == St.DONE || it.state == St.ERR }; render() }
        })
        content.addView(head, lp(top = 14))
        content.addView(list)

        view.addView(ScrollView(act).apply { addView(content) }, LinearLayout.LayoutParams(-1, 0, 1f))

        val bottom = LinearLayout(act).apply { setPadding(dp(16), dp(8), dp(16), dp(14)) }
        bottom.addView(tv("+  Thêm tệp", 15f, cAc, true).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(17), 0, dp(17)); background = shape(cSv, 28)
            setOnClickListener { pickFiles() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        btnMain.gravity = Gravity.CENTER
        btnMain.setPadding(0, dp(17), 0, dp(17))
        btnMain.setOnClickListener { onMain() }
        bottom.addView(btnMain, LinearLayout.LayoutParams(0, -2, 1.25f).apply { marginStart = dp(10) })
        view.addView(bottom)

        updateOptions(); render()
    }

    fun add(uris: List<Uri>) {
        uris.forEach { u ->
            try { act.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            var name = "audio"; var size = 0L
            try {
                act.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                    if (it.moveToFirst()) { name = it.getString(0) ?: name; size = it.getLong(1) }
                }
            } catch (_: Exception) {}
            AudioService.jobs.add(AudioJob(u, name, size))
        }
        render()
    }

    private fun onMain() {
        if (AudioService.active) {
            act.startService(Intent(act, AudioService::class.java).setAction(AudioService.ACT_STOP))
            return
        }
        AudioService.jobs.filter { it.state == St.WAIT }.forEach {
            it.fmt = fmt; it.kbps = rates[kbpsIdx]; it.rate = samples[rateIdx]; it.mono = mono; it.sameDir = sameDir
        }
        AudioService.active = true
        ContextCompat.startForegroundService(act, Intent(act, AudioService::class.java))
        render()
    }

    private fun updateOptions() {
        kbpsBox.visibility = if (fmt == AudioFmt.WAV) View.GONE else View.VISIBLE
        rateBox.visibility = if (fmt == AudioFmt.OGG) View.GONE else View.VISIBLE
        note.text = when (fmt) {
            AudioFmt.MP3 -> "Phát được trên hầu hết thiết bị."
            AudioFmt.M4A -> "AAC, thường nghe tốt hơn MP3 ở cùng bitrate."
            AudioFmt.OGG -> "Dùng codec Opus (48 kHz, tối đa 256 kbps), nhỏ mà vẫn rõ."
            AudioFmt.WAV -> "Không nén (PCM 16-bit): tệp thường LỚN hơn bản gốc."
        } + " Mặc định lưu vào Music/Converted."
    }

    fun render() {
        list.removeAllViews()
        if (AudioService.jobs.isEmpty()) {
            list.addView(tv("Chưa có tệp nào. Chọn được cả video để tách tiếng.", 13f, cMu).apply {
                gravity = Gravity.CENTER; setPadding(0, dp(32), 0, dp(32))
            })
        }
        AudioService.jobs.toList().forEach { j ->
            val c = column().apply { background = shape(cSf, 14); setPadding(dp(14), dp(12), dp(14), dp(12)) }
            val row = LinearLayout(act).apply { gravity = Gravity.CENTER_VERTICAL }
            row.addView(tv(j.name, 14f, cTx, true).apply { maxLines = 2 }, LinearLayout.LayoutParams(0, -2, 1f))
            if (j.state != St.RUN && j.state != St.SAVE) row.addView(tv("✕", 16f, cMu).apply {
                setPadding(dp(12), dp(6), dp(4), dp(6))
                setOnClickListener { AudioService.jobs.remove(j); render() }
            })
            c.addView(row)
            val (text, color) = when (j.state) {
                St.WAIT -> String.format("Đang chờ · %.2f MB", j.srcBytes / 1048576.0) to cMu
                St.RUN, St.SAVE -> "Đang nén… ${j.progress}%" to cAc
                St.DONE -> "✓ ${j.msg}" to cOk
                St.ERR -> j.msg to cEr
            }
            c.addView(tv(text, 12.5f, color), lp(top = 4))
            list.addView(c, lp(top = 8))
        }
        val waiting = AudioService.jobs.count { it.state == St.WAIT }
        btnMain.visibility = if (AudioService.active || waiting > 0) View.VISIBLE else View.GONE
        btnMain.text = if (AudioService.active) "Dừng" else "Bắt đầu ($waiting)"
        btnMain.background = shape(if (AudioService.active) cEr else cAc, 28)
    }

    private fun dp(x: Int) = (x * act.resources.displayMetrics.density).toInt()
    private fun shape(fill: Int, radius: Int) = GradientDrawable().apply { setColor(fill); cornerRadius = dp(radius).toFloat() }
    private fun column() = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    private fun tv(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(act).apply {
        text = t; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
    }
    private fun label(t: String) = tv(t, 12f, cMu, true)
    private fun lp(top: Int = 0) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, -2).apply { topMargin = dp(top) }

    private fun seg(labels: List<String>, sel: Int, on: (Int) -> Unit): LinearLayout {
        val box = LinearLayout(act).apply { background = shape(cSv, 14); setPadding(dp(3), dp(3), dp(3), dp(3)) }
        val views = ArrayList<TextView>()
        fun paint(s: Int) = views.forEachIndexed { i, t ->
            t.background = if (i == s) shape(cAc, 11) else null
            t.setTextColor(if (i == s) Color.WHITE else cTx)
        }
        labels.forEachIndexed { i, l ->
            val t = tv(l, 12.5f, cTx, true).apply {
                gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(10)); maxLines = 1
                setOnClickListener { paint(i); on(i) }
            }
            views.add(t); box.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
        }
        paint(sel); return box
    }
}

package com.alex.videoconv

import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.*
import android.view.animation.DecelerateInterpolator
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters

// ---------- Icon vẽ tay (không cần file ảnh) ----------
class Ico(ctx: Context, var kind: Int, var color: Int = Color.WHITE) : View(ctx) {
    companion object { const val CLOSE = 0; const val CHECK = 1; const val PLAY = 2; const val PAUSE = 3
        const val UNDO = 4; const val REDO = 5; const val SPLIT = 6; const val SPEED = 7; const val DELETE = 8 }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val path = Path()

    override fun onDraw(c: Canvas) {
        val s = Math.min(width, height).toFloat()
        if (s <= 0f) return
        c.save(); c.translate((width - s) / 2f, (height - s) / 2f)
        p.color = color; p.strokeWidth = s * 0.085f
        fun ln(a: Float, b: Float, x: Float, y: Float) = c.drawLine(a * s, b * s, x * s, y * s, p)
        path.reset()
        when (kind) {
            CLOSE -> { ln(.25f, .25f, .75f, .75f); ln(.75f, .25f, .25f, .75f) }
            CHECK -> { path.moveTo(.2f * s, .52f * s); path.lineTo(.42f * s, .72f * s); path.lineTo(.8f * s, .3f * s); c.drawPath(path, p) }
            PLAY -> { path.moveTo(.32f * s, .2f * s); path.lineTo(.8f * s, .5f * s); path.lineTo(.32f * s, .8f * s); path.close(); c.drawPath(path, p) }
            PAUSE -> { ln(.36f, .22f, .36f, .78f); ln(.64f, .22f, .64f, .78f) }
            UNDO, REDO -> {
                if (kind == REDO) c.scale(-1f, 1f, s / 2f, s / 2f)
                path.moveTo(.16f * s, .4f * s); path.lineTo(.6f * s, .4f * s)
                path.cubicTo(.9f * s, .4f * s, .9f * s, .86f * s, .6f * s, .86f * s); path.lineTo(.36f * s, .86f * s)
                c.drawPath(path, p)
                path.reset(); path.moveTo(.36f * s, .18f * s); path.lineTo(.16f * s, .4f * s); path.lineTo(.36f * s, .62f * s)
                c.drawPath(path, p)
            }
            SPLIT -> {
                ln(.5f, .1f, .5f, .9f)
                c.drawRoundRect(.14f * s, .26f * s, .4f * s, .74f * s, s * .05f, s * .05f, p)
                c.drawRoundRect(.6f * s, .26f * s, .86f * s, .74f * s, s * .05f, s * .05f, p)
            }
            SPEED -> {
                c.drawArc(RectF(.12f * s, .2f * s, .88f * s, .96f * s), 180f, 180f, false, p)
                ln(.5f, .58f, .7f, .36f); ln(.12f, .58f, .88f, .58f)
            }
            DELETE -> {
                ln(.2f, .28f, .8f, .28f)
                path.moveTo(.4f * s, .28f * s); path.lineTo(.4f * s, .16f * s); path.lineTo(.6f * s, .16f * s); path.lineTo(.6f * s, .28f * s)
                path.moveTo(.27f * s, .28f * s); path.lineTo(.32f * s, .88f * s); path.lineTo(.68f * s, .88f * s); path.lineTo(.73f * s, .28f * s)
                c.drawPath(path, p)
                ln(.44f, .44f, .44f, .72f); ln(.56f, .44f, .56f, .72f)
            }
        }
        c.restore()
    }
}

// Khung tự co theo tỉ lệ video, nằm giữa vùng xem trước
class AspectFrame(ctx: Context) : FrameLayout(ctx) {
    var ratio = 9f / 16f
    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val w = MeasureSpec.getSize(wSpec); val h = MeasureSpec.getSize(hSpec)
        var cw = w; var ch = (w / ratio).toInt()
        if (ch > h) { ch = h; cw = (h * ratio).toInt() }
        super.onMeasure(MeasureSpec.makeMeasureSpec(Math.max(cw, 1), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(Math.max(ch, 1), MeasureSpec.EXACTLY))
    }
}

// ---------- Timeline: kéo ngang để đưa đầu phát (vạch trắng giữa) tới vị trí khác, chụm 2 ngón để zoom ----------
class TimelineView(ctx: Context) : View(ctx) {
    private fun dpf(x: Float) = x * resources.displayMetrics.density
    var clips: List<Clip> = emptyList(); private set
    var playMs = 0L; private set
    var sel = -1; private set
    var pxPerSec = dpf(70f)
    var thumbs: Array<Bitmap?> = emptyArray()
    var thumbStep = 1000L
    var onSeek: ((Long) -> Unit)? = null
    var onTouchStart: (() -> Unit)? = null

    private val cBg = 0xFF161618.toInt()
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bmpP = Paint(Paint.FILTER_BITMAP_FLAG)
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; textSize = dpf(11f) * 1f; color = 0xFF8E8E93.toInt() }
    private val badgeTx = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = dpf(11f); color = Color.WHITE; typeface = Typeface.DEFAULT_BOLD }
    private val clipPath = Path()
    private var fling: ValueAnimator? = null

    fun total(): Long = clips.sumOf { it.outLen }

    fun set(c: List<Clip>, play: Long, selected: Int) {
        clips = c; playMs = play; sel = selected; invalidate()
    }

    private fun setPlay(t: Long, user: Boolean) {
        val v = t.coerceIn(0L, total())
        playMs = v; invalidate()
        if (user) onSeek?.invoke(v)
    }

    private val scale = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            pxPerSec = (pxPerSec * d.scaleFactor).coerceIn(dpf(18f), dpf(420f)); invalidate(); return true
        }
    })
    private val gd = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { fling?.cancel(); onTouchStart?.invoke(); return true }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            setPlay(playMs + (dx / (pxPerSec / 1000f)).toLong(), true); return true
        }
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            setPlay(playMs + ((e.x - width / 2f) / (pxPerSec / 1000f)).toLong(), true); return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            val from = playMs
            val to = (from + (-vx * 0.35f / (pxPerSec / 1000f)).toLong()).coerceIn(0L, total())
            if (to == from) return true
            fling = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 450; interpolator = DecelerateInterpolator(2f)
                addUpdateListener { setPlay(from + ((to - from) * (it.animatedValue as Float)).toLong(), true) }
                start()
            }
            return true
        }
    })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scale.onTouchEvent(e)
        if (!scale.isInProgress) gd.onTouchEvent(e)
        return true
    }

    override fun onDetachedFromWindow() { fling?.cancel(); super.onDetachedFromWindow() }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val hh = height.toFloat(); val cx = w / 2f
        val pxMs = pxPerSec / 1000f
        c.drawColor(cBg)
        val total = total()

        // Thước thời gian
        val steps = doubleArrayOf(0.1, 0.2, 0.5, 1.0, 2.0, 5.0, 10.0, 30.0, 60.0, 120.0, 300.0, 600.0)
        var stepS = steps.last()
        for (s in steps) if (s * pxPerSec >= dpf(64f)) { stepS = s; break }
        val stepMs = (stepS * 1000).toLong()
        val t0 = playMs - (cx / pxMs).toLong(); val t1 = playMs + (cx / pxMs).toLong()
        var k = Math.max(0L, t0 / stepMs)
        while (k * stepMs <= Math.min(total, t1) + stepMs) {
            val t = k * stepMs
            val x = cx + (t - playMs) * pxMs
            if (t <= total) c.drawText(fmtRuler(t, stepS), x, dpf(16f), txt)
            p.color = 0xFF5A5A60.toInt()
            c.drawCircle(x + stepMs * pxMs / 2f, dpf(12f), dpf(1.6f), p)
            k++
        }

        // Các đoạn
        val top = dpf(28f); val bot = Math.min(hh - dpf(10f), top + dpf(64f))
        var acc = 0L
        for ((i, cl) in clips.withIndex()) {
            val x0 = cx + (acc - playMs) * pxMs
            val x1 = x0 + cl.outLen * pxMs
            acc += cl.outLen
            if (x1 < 0f || x0 > w) continue
            drawClip(c, cl, x0, x1, top, bot, i == sel, w)
        }

        // Đầu phát
        p.color = Color.WHITE; p.style = Paint.Style.FILL
        c.drawRoundRect(cx - dpf(1.2f), dpf(3f), cx + dpf(1.2f), hh - dpf(3f), dpf(1.2f), dpf(1.2f), p)
    }

    private fun fmtRuler(ms: Long, stepS: Double): String {
        val s = ms / 1000.0
        val m = (s / 60).toInt(); val x = s - m * 60
        return if (stepS < 1.0) String.format(java.util.Locale.US, "%02d:%04.1f", m, x)
        else String.format(java.util.Locale.US, "%02d:%02d", m, x.toInt())
    }

    private fun drawClip(c: Canvas, cl: Clip, x0: Float, x1: Float, top: Float, bot: Float, selected: Boolean, w: Float) {
        val gap = dpf(1f); val rr = dpf(7f)
        val rect = RectF(x0 + gap, top, x1 - gap, bot)
        clipPath.reset(); clipPath.addRoundRect(rect, rr, rr, Path.Direction.CW)
        c.save(); c.clipPath(clipPath)
        p.style = Paint.Style.FILL; p.color = 0xFF2A2A2E.toInt()
        c.drawRect(rect, p)
        val tile = bot - top
        val pxMs = pxPerSec / 1000f
        if (thumbs.isNotEmpty() && tile > 0f) {
            val n0 = Math.max(0, Math.floor(((0f - x0) / tile).toDouble()).toInt())
            val n1 = Math.ceil(((Math.min(x1, w) - x0) / tile).toDouble()).toInt()
            for (n in n0 until n1) {
                val tx = x0 + n * tile
                val rel = (n * tile + tile / 2f) / pxMs
                val srcMs = cl.s + (rel * cl.sp).toLong()
                var idx = (srcMs / thumbStep).toInt().coerceIn(0, thumbs.size - 1)
                while (idx > 0 && thumbs[idx] == null) idx--
                val bm = thumbs[idx] ?: continue
                c.drawBitmap(bm, null, RectF(tx, top, tx + tile, bot), bmpP)
            }
        }
        c.restore()
        if (selected) {
            p.style = Paint.Style.STROKE; p.color = Color.WHITE; p.strokeWidth = dpf(2f)
            c.drawRoundRect(RectF(rect.left + dpf(1f), rect.top + dpf(1f), rect.right - dpf(1f), rect.bottom - dpf(1f)), rr, rr, p)
            p.style = Paint.Style.FILL
        }
        if (cl.sp != 1f) {
            val label = Edits.fmtSpeed(cl.sp)
            val tw = badgeTx.measureText(label)
            val bx = Math.max(rect.left, 0f) + dpf(6f); val by = top + dpf(6f)
            if (bx + tw + dpf(12f) < rect.right) {
                p.color = 0xB3000000.toInt()
                c.drawRoundRect(RectF(bx, by, bx + tw + dpf(12f), by + dpf(20f)), dpf(10f), dpf(10f), p)
                c.drawText(label, bx + dpf(6f), by + dpf(14.5f), badgeTx)
            }
        }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class EditorActivity : ComponentActivity() {
    private val cBg = 0xFF111113.toInt()
    private val cPanel = 0xFF1C1C1F.toInt()
    private val cChip = 0xFF2C2C30.toInt()
    private val cMu = 0xFF8E8E93.toInt()
    private val cAc = 0xFF19D3EC.toInt()

    private lateinit var uri: Uri
    private var srcDur = 0L
    private var clips: List<Clip> = emptyList()
    private val undo = ArrayList<List<Clip>>()
    private val redo = ArrayList<List<Clip>>()
    private var playTl = 0L
    private var playing = false
    private var curIdx = -1
    private lateinit var player: ExoPlayer
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var aspect: AspectFrame
    private lateinit var tl: TimelineView
    private lateinit var icoPlay: Ico
    private lateinit var icoUndo: Ico
    private lateinit var icoRedo: Ico
    private lateinit var timeTv: TextView
    private lateinit var toolbar: LinearLayout
    private lateinit var spPanel: LinearLayout
    private lateinit var spVal: TextView
    private lateinit var spInfo: TextView
    private lateinit var spSeek: SeekBar
    private lateinit var delBox: View
    private var settingSeek = false

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()
    private fun shape(fill: Int, r: Int) = GradientDrawable().apply { setColor(fill); cornerRadius = dp(r).toFloat() }
    private fun tv(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    // ---------- Tính toán trên timeline ----------
    private fun total() = clips.sumOf { it.outLen }
    private fun tlStart(i: Int): Long { var a = 0L; for (k in 0 until i) a += clips[k].outLen; return a }
    private fun clipAt(t: Long): Int {
        var a = 0L
        for ((i, c) in clips.withIndex()) { val n = a + c.outLen; if (t < n) return i; a = n }
        return clips.size - 1
    }
    private fun tlToSrc(t: Long): Long {
        val i = clipAt(t); val c = clips[i]
        return (c.s + ((t - tlStart(i)) * c.sp).toLong()).coerceIn(c.s, c.e)
    }
    private fun fmtT(ms: Long): String { val s = ms / 1000; return String.format(java.util.Locale.US, "%02d:%02d", s / 60, s % 60) }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val u = intent.data
        if (u == null) { finish(); return }
        uri = u
        srcDur = try {
            val r = MediaMetadataRetriever()
            try { r.setDataSource(this, uri); r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L } finally { r.release() }
        } catch (_: Throwable) { 0L }
        if (srcDur <= 0L) { Toast.makeText(this, "Không đọc được video này", Toast.LENGTH_LONG).show(); finish(); return }
        clips = Edits.get(intent)?.map { Clip(it.s.coerceIn(0L, srcDur), it.e.coerceIn(0L, srcDur), it.sp) }?.filter { it.e > it.s }
            ?.takeIf { it.isNotEmpty() } ?: listOf(Clip(0L, srcDur, 1f))

        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(cBg) }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, ins ->
            val bars = ins.getInsets(WindowInsetsCompat.Type.systemBars()); v.setPadding(0, bars.top, 0, bars.bottom); ins
        }

        // Thanh trên: ✕ ... Xuất
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(6), dp(16), dp(6)) }
        top.addView(Ico(this, Ico.CLOSE).apply { setPadding(dp(13), dp(13), dp(13), dp(13)); setOnClickListener { onBackPressedDispatcher.onBackPressed() } }, LinearLayout.LayoutParams(dp(48), dp(48)))
        top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        top.addView(tv("Xuất", 16f, 0xFF04282D.toInt(), true).apply {
            gravity = Gravity.CENTER; background = shape(cAc, 12); setPadding(dp(26), dp(10), dp(26), dp(10))
            setOnClickListener { finishEdit() }
        })
        root.addView(top)

        // Xem trước
        aspect = AspectFrame(this)
        val surface = SurfaceView(this)
        aspect.addView(surface, FrameLayout.LayoutParams(-1, -1))
        val previewBox = FrameLayout(this)
        previewBox.addView(aspect, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        root.addView(previewBox, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(4) })

        // Hàng điều khiển: thời gian | phát | hoàn tác / làm lại
        val ctl = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), dp(4), dp(8), dp(4)) }
        timeTv = tv("", 13f, Color.WHITE, true)
        ctl.addView(timeTv, LinearLayout.LayoutParams(0, -2, 1f))
        icoPlay = Ico(this, Ico.PLAY).apply { setPadding(dp(11), dp(11), dp(11), dp(11)); setOnClickListener { if (playing) stopPlay() else startPlay() } }
        ctl.addView(icoPlay, LinearLayout.LayoutParams(dp(52), dp(52)))
        val rt = LinearLayout(this).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        icoUndo = Ico(this, Ico.UNDO).apply { setPadding(dp(12), dp(12), dp(12), dp(12)); setOnClickListener { doUndo() } }
        icoRedo = Ico(this, Ico.REDO).apply { setPadding(dp(12), dp(12), dp(12), dp(12)); setOnClickListener { doRedo() } }
        rt.addView(icoUndo, LinearLayout.LayoutParams(dp(46), dp(46))); rt.addView(icoRedo, LinearLayout.LayoutParams(dp(46), dp(46)))
        ctl.addView(rt, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(ctl)

        // Timeline
        tl = TimelineView(this)
        tl.onTouchStart = { if (playing) stopPlay() }
        tl.onSeek = { ms -> seekTl(ms) }
        root.addView(tl, LinearLayout.LayoutParams(-1, dp(112)))

        // Thanh công cụ + bảng tốc độ
        val bottom = FrameLayout(this).apply { setBackgroundColor(cPanel) }
        toolbar = LinearLayout(this).apply { setPadding(dp(8), dp(8), dp(8), dp(8)) }
        toolbar.addView(toolBtn(Ico.SPLIT, "Tách") { doSplit() }, LinearLayout.LayoutParams(0, -2, 1f))
        toolbar.addView(toolBtn(Ico.SPEED, "Tốc độ") { openSpeed() }, LinearLayout.LayoutParams(0, -2, 1f))
        delBox = toolBtn(Ico.DELETE, "Xoá") { doDelete() }
        toolbar.addView(delBox, LinearLayout.LayoutParams(0, -2, 1f))
        bottom.addView(toolbar, FrameLayout.LayoutParams(-1, -2))
        buildSpeedPanel()
        bottom.addView(spPanel, FrameLayout.LayoutParams(-1, -2))
        root.addView(bottom, LinearLayout.LayoutParams(-1, -2))

        setContentView(root)
        try { WindowCompat.getInsetsController(window, root).apply { isAppearanceLightStatusBars = false; isAppearanceLightNavigationBars = false } } catch (_: Exception) {}

        // Trình phát
        player = ExoPlayer.Builder(this).build().apply {
            setSeekParameters(SeekParameters.EXACT)
            setMediaItem(MediaItem.fromUri(uri))
            setVideoSurfaceView(surface)
            prepare()
            addListener(object : Player.Listener {
                override fun onVideoSizeChanged(v: VideoSize) {
                    if (v.width > 0 && v.height > 0) { aspect.ratio = v.width * v.pixelWidthHeightRatio / v.height; aspect.requestLayout() }
                }
                override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_ENDED && playing) onEnded() }
            })
        }
        player.seekTo(tlToSrc(0L))
        loadThumbs()
        refresh()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (undo.isEmpty()) { setResult(RESULT_CANCELED); finish(); return }
                AlertDialog.Builder(this@EditorActivity).setTitle("Thoát không lưu?")
                    .setMessage("Các chỉnh sửa chưa xuất sẽ bị bỏ.")
                    .setPositiveButton("Thoát") { _, _ -> setResult(RESULT_CANCELED); finish() }
                    .setNegativeButton("Ở lại", null).show()
            }
        })
    }

    private fun toolBtn(kind: Int, label: String, on: () -> Unit): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(0, dp(6), 0, dp(6))
        addView(Ico(this@EditorActivity, kind), LinearLayout.LayoutParams(dp(28), dp(28)))
        addView(tv(label, 12f, Color.WHITE, true).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4) })
        setOnClickListener { on() }
    }

    // ---------- Bảng tốc độ ----------
    private fun spToProg(v: Float): Int = (1000.0 * Math.log(v / 0.1) / Math.log(80.0)).toInt().coerceIn(0, 1000)
    private fun progToSp(p: Int): Float {
        val v = 0.1 * Math.pow(80.0, p / 1000.0)
        val r = if (v < 3.0) Math.round(v * 20) / 20.0 else Math.round(v * 10) / 10.0
        return r.coerceIn(0.1, 8.0).toFloat()
    }

    private fun buildSpeedPanel() {
        spPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(14), dp(18), dp(14)); visibility = View.GONE }
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(tv("Tốc độ", 15f, Color.WHITE, true), LinearLayout.LayoutParams(0, -2, 1f))
        spVal = tv("1×", 18f, cAc, true); head.addView(spVal)
        spPanel.addView(head)
        spSeek = SeekBar(this).apply {
            max = 1000
            progressTintList = android.content.res.ColorStateList.valueOf(cAc)
            thumbTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(cChip)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { if (fromUser && !settingSeek) setSpeed(progToSp(p), false) }
                override fun onStartTrackingTouch(s: SeekBar) { pushUndo() }
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        spPanel.addView(spSeek, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val chips = LinearLayout(this)
        listOf(0.25f, 0.5f, 0.75f, 1f, 1.5f, 2f, 3f, 4f, 8f).forEach { v ->
            chips.addView(tv(Edits.fmtSpeed(v), 13f, Color.WHITE, true).apply {
                gravity = Gravity.CENTER; background = shape(cChip, 14); setPadding(dp(14), dp(8), dp(14), dp(8))
                setOnClickListener { pushUndo(); setSpeed(v, true) }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        }
        spPanel.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chips) },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        spInfo = tv("", 12f, cMu)
        spPanel.addView(spInfo, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })
        spPanel.addView(tv("Xong", 15f, 0xFF04282D.toInt(), true).apply {
            gravity = Gravity.CENTER; background = shape(cAc, 14); setPadding(0, dp(12), 0, dp(12))
            setOnClickListener { spPanel.visibility = View.GONE; toolbar.visibility = View.VISIBLE }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
    }

    private fun openSpeed() {
        if (playing) stopPlay()
        toolbar.visibility = View.GONE; spPanel.visibility = View.VISIBLE
        syncSpeedPanel()
    }

    private fun syncSpeedPanel() {
        if (spPanel.visibility != View.VISIBLE) return
        val c = clips[clipAt(playTl)]
        settingSeek = true; spSeek.progress = spToProg(c.sp); settingSeek = false
        spVal.text = Edits.fmtSpeed(c.sp)
        spInfo.text = String.format(java.util.Locale.US, "Đoạn đang chọn: %.1fs → %.1fs", c.srcLen / 1000.0, c.outLen / 1000.0)
    }

    private fun setSpeed(sp: Float, fromChip: Boolean) {
        val i = clipAt(playTl); val c = clips[i]
        if (c.sp == sp) { if (fromChip) syncSpeedPanel(); return }
        val start = tlStart(i)
        val rel = playTl - start
        val nl = clips.toMutableList(); nl[i] = c.copy(sp = sp); clips = nl
        playTl = (start + (rel * c.sp / sp).toLong()).coerceIn(0L, Math.max(0L, total()))
        player.seekTo(tlToSrc(playTl))
        refresh()
    }

    // ---------- Hoàn tác ----------
    private fun pushUndo() { undo.add(clips); redo.clear(); updateUndoUi() }
    private fun updateUndoUi() { icoUndo.alpha = if (undo.isEmpty()) 0.35f else 1f; icoRedo.alpha = if (redo.isEmpty()) 0.35f else 1f }
    private fun doUndo() {
        if (undo.isEmpty()) return
        if (playing) stopPlay()
        redo.add(clips); clips = undo.removeAt(undo.size - 1)
        playTl = playTl.coerceIn(0L, total()); player.seekTo(tlToSrc(playTl)); refresh()
    }
    private fun doRedo() {
        if (redo.isEmpty()) return
        if (playing) stopPlay()
        undo.add(clips); clips = redo.removeAt(redo.size - 1)
        playTl = playTl.coerceIn(0L, total()); player.seekTo(tlToSrc(playTl)); refresh()
    }

    // ---------- Tách / Xoá ----------
    private fun doSplit() {
        if (playing) stopPlay()
        val i = clipAt(playTl); val c = clips[i]
        val off = ((playTl - tlStart(i)) * c.sp).toLong()
        if (off < 120L || c.srcLen - off < 120L) { Toast.makeText(this, "Đưa vạch trắng vào giữa một đoạn rồi bấm Tách", Toast.LENGTH_SHORT).show(); return }
        pushUndo()
        val nl = clips.toMutableList()
        nl[i] = Clip(c.s, c.s + off, c.sp); nl.add(i + 1, Clip(c.s + off, c.e, c.sp))
        clips = nl
        refresh()
    }

    private fun doDelete() {
        if (playing) stopPlay()
        if (clips.size <= 1) { Toast.makeText(this, "Cần giữ lại ít nhất 1 đoạn. Hãy tách video trước rồi xoá đoạn không cần.", Toast.LENGTH_LONG).show(); return }
        val i = clipAt(playTl)
        pushUndo()
        val st = tlStart(i)
        val nl = clips.toMutableList(); nl.removeAt(i); clips = nl
        playTl = st.coerceIn(0L, total())
        player.seekTo(tlToSrc(playTl))
        refresh()
    }

    // ---------- Phát ----------
    private fun seekTl(ms: Long) {
        playTl = ms.coerceIn(0L, total())
        player.seekTo(tlToSrc(playTl))
        refresh(false)
    }

    private fun startPlay() {
        if (playTl >= total() - 30) playTl = 0L
        player.seekTo(tlToSrc(playTl))
        curIdx = clipAt(playTl)
        player.setPlaybackParameters(PlaybackParameters(clips[curIdx].sp))
        player.play(); playing = true
        icoPlay.kind = Ico.PAUSE; icoPlay.invalidate()
        handler.removeCallbacks(tick); handler.post(tick)
    }

    private fun stopPlay() {
        playing = false; player.pause(); handler.removeCallbacks(tick)
        icoPlay.kind = Ico.PLAY; icoPlay.invalidate()
    }

    private fun onEnded() { playTl = total(); stopPlay(); refresh(false) }

    private val tick = object : Runnable {
        override fun run() {
            if (!playing) return
            val pos = player.currentPosition
            var idx = -1
            for ((i, c) in clips.withIndex()) {
                val m = (25 * c.sp).toLong()
                if (pos >= c.s - 5 && pos < c.e - m) { idx = i; break }
            }
            if (idx < 0) {
                val ni = clips.indexOfFirst { it.s > pos }
                if (ni < 0) { onEnded(); return }
                curIdx = ni
                player.setPlaybackParameters(PlaybackParameters(clips[ni].sp))
                player.seekTo(clips[ni].s)
                playTl = tlStart(ni)
            } else {
                if (idx != curIdx) { curIdx = idx; player.setPlaybackParameters(PlaybackParameters(clips[idx].sp)) }
                val c = clips[idx]
                playTl = (tlStart(idx) + ((pos - c.s) / c.sp).toLong()).coerceIn(0L, total())
            }
            refresh(false)
            handler.postDelayed(this, 16)
        }
    }

    // ---------- Giao diện ----------
    private fun refresh(full: Boolean = true) {
        if (clips.isEmpty()) return
        playTl = playTl.coerceIn(0L, total())
        tl.set(clips, playTl, clipAt(playTl))
        timeTv.text = "${fmtT(playTl)} / ${fmtT(total())}"
        if (full) {
            updateUndoUi()
            delBox.alpha = if (clips.size > 1) 1f else 0.35f
        }
        syncSpeedPanel()
    }

    private fun loadThumbs() {
        val step = Math.max(500L, srcDur / 80)
        val n = (srcDur / step).toInt() + 1
        tl.thumbStep = step
        tl.thumbs = arrayOfNulls<Bitmap>(n)
        val arr = tl.thumbs
        Thread {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(this, uri)
                for (i in 0 until n) {
                    if (isDestroyed) break
                    val got: Bitmap? = try { r.getFrameAtTime(i * step * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) } catch (_: Throwable) { null }
                    val bm = got ?: continue
                    val s = Math.min(bm.width, bm.height)
                    val sq = Bitmap.createBitmap(bm, (bm.width - s) / 2, (bm.height - s) / 2, s, s)
                    val out = Bitmap.createScaledBitmap(sq, 144, 144, true)
                    if (sq !== bm) bm.recycle()
                    if (out !== sq) sq.recycle()
                    arr[i] = out
                    tl.postInvalidate()
                }
            } catch (_: Throwable) {} finally { try { r.release() } catch (_: Exception) {} }
        }.start()
    }

    // ---------- Xuất: trả danh sách đoạn về màn hình chính ----------
    private fun finishEdit() {
        if (playing) stopPlay()
        val untouched = clips.size == 1 && clips[0].s <= 0L && clips[0].e >= srcDur && clips[0].sp == 1f
        val res = android.content.Intent().putExtra("uri", uri.toString())
        Edits.put(res, if (untouched) null else clips)
        setResult(RESULT_OK, res)
        finish()
    }

    override fun onPause() { super.onPause(); if (playing) stopPlay() }
    override fun onDestroy() {
        handler.removeCallbacks(tick)
        try { player.release() } catch (_: Throwable) {}
        super.onDestroy()
    }
}

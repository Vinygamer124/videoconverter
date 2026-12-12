package com.alex.videoconv

import android.content.Intent

/** Một đoạn của video gốc: từ s đến e (ms, theo thời gian video gốc), phát với tốc độ sp. */
data class Clip(val s: Long, val e: Long, val sp: Float) {
    val srcLen: Long get() = e - s
    val outLen: Long get() = (srcLen / sp).toLong()
}

object Edits {
    fun outMs(c: List<Clip>): Long = c.sumOf { it.outLen }
    fun keptMs(c: List<Clip>): Long = c.sumOf { it.srcLen }

    fun summary(c: List<Clip>): String =
        "${c.size} đoạn · ${fmtDur(keptMs(c) / 1000.0)} → ${fmtDur(outMs(c) / 1000.0)}"

    fun fmtSpeed(v: Float): String {
        if (Math.abs(v - Math.round(v)) < 0.005f) return "${Math.round(v)}×"
        return String.format(java.util.Locale.US, "%.2f", v).trimEnd('0').trimEnd('.') + "×"
    }

    fun put(i: Intent, c: List<Clip>?) {
        val l = c ?: emptyList()
        i.putExtra("starts", LongArray(l.size) { l[it].s })
        i.putExtra("ends", LongArray(l.size) { l[it].e })
        i.putExtra("speeds", FloatArray(l.size) { l[it].sp })
    }

    /** null = không có chỉnh sửa. */
    fun get(i: Intent): List<Clip>? {
        val s = i.getLongArrayExtra("starts") ?: return null
        val e = i.getLongArrayExtra("ends") ?: return null
        val p = i.getFloatArrayExtra("speeds") ?: return null
        if (s.isEmpty() || s.size != e.size || s.size != p.size) return null
        return List(s.size) { Clip(s[it], e[it], p[it]) }
    }
}

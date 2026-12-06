package com.alex.videoconv

import android.content.Context
import android.os.PowerManager
import java.io.File
import java.util.function.BooleanSupplier

// Theo dõi nhiệt độ máy và chọn số luồng cho libaom (ăn hết lõi nhiều giờ liền).
object Thermal {
    @Volatile var status = PowerManager.THERMAL_STATUS_NONE
        private set
    var onChange: ((Int) -> Unit)? = null
    private var pm: PowerManager? = null
    private val listener = PowerManager.OnThermalStatusChangedListener { s -> status = s; onChange?.invoke(s) }

    fun start(c: Context) {
        try {
            val p = c.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm = p; status = p.currentThermalStatus
            p.addThermalStatusListener(listener)
        } catch (_: Throwable) {}
    }

    fun stop() { try { pm?.removeThermalStatusListener(listener) } catch (_: Throwable) {}; pm = null; onChange = null; status = PowerManager.THERMAL_STATUS_NONE }

    fun label(s: Int = status): String? = when {
        s >= PowerManager.THERMAL_STATUS_CRITICAL -> "Máy rất nóng, đang tạm dừng chờ nguội"
        s >= PowerManager.THERMAL_STATUS_SEVERE -> "Máy nóng, đang giảm tốc để hạ nhiệt"
        else -> null
    }

    // Gọi trước mỗi khung. SEVERE: nghỉ bằng thời gian vừa mã hoá (~50% công suất). CRITICAL trở lên: dừng hẳn tới khi hạ xuống SEVERE.
    // Tạm dừng làm ImageReader đầy nên cả đường ống của Transformer tự chờ theo.
    @JvmStatic fun gate(lastEncodeMs: Long, cancelled: BooleanSupplier) {
        try {
            while (status >= PowerManager.THERMAL_STATUS_CRITICAL && !cancelled.asBoolean) Thread.sleep(1000)
            if (status >= PowerManager.THERMAL_STATUS_SEVERE && !cancelled.asBoolean) Thread.sleep(lastEncodeMs.coerceIn(50L, 2000L))
        } catch (_: InterruptedException) {}
    }

    private var big = -1
    // Số lõi lớn: lõi có xung tối đa >= 75% xung của lõi mạnh nhất (bỏ lõi nhỏ). Đọc không được thì lấy một nửa số lõi.
    @JvmStatic fun bigCores(): Int {
        if (big > 0) return big
        val n = Runtime.getRuntime().availableProcessors()
        val f = IntArray(n) { i ->
            try { File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toInt() } catch (_: Throwable) { 0 }
        }
        val mx = f.maxOrNull() ?: 0
        big = if (mx <= 0) maxOf(2, n / 2) else f.count { it >= mx * 0.75 }.coerceAtLeast(2)
        return big
    }

    // Số luồng cho libaom: theo lõi lớn, giảm một nửa nếu máy đã ấm lúc bắt đầu
    @JvmStatic fun encoderThreads(): Int {
        var t = bigCores().coerceIn(2, 8)
        if (status >= PowerManager.THERMAL_STATUS_MODERATE) t = maxOf(2, t / 2)
        return t
    }
}

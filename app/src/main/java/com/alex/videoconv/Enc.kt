package com.alex.videoconv

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import androidx.media3.transformer.EncoderSelector
import com.google.common.collect.ImmutableList

/** Tra cứu và chọn encoder/decoder của máy. enc: 0 tự động, 1 phần cứng, 2 phần mềm. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object Enc {
    class Info(val hw: List<String>, val sw: List<String>)

    class Check(
        val ok: Boolean,
        val msg: String,
        val bitrate: Int,
        val name: String?,
        val bitrateMode: Int? = null
    )

    private fun all(): List<MediaCodecInfo> =
        try { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList() } catch (_: Throwable) { emptyList() }

    private fun supports(i: MediaCodecInfo, mime: String) = i.supportedTypes.any { it.equals(mime, true) }

    private fun isSw(i: MediaCodecInfo) = i.isSoftwareOnly
    private fun isHw(i: MediaCodecInfo) = i.isHardwareAccelerated && !i.isSoftwareOnly

    private fun encoders(mime: String): List<MediaCodecInfo> =
        all().filter { it.isEncoder && supports(it, mime) }

    private fun pick(mime: String, mode: Int): List<MediaCodecInfo> {
        val e = encoders(mime)
        return when (mode) {
            1 -> e.filter { isHw(it) }
            2 -> e.filter { isSw(it) }
            else -> e.filter { isHw(it) } + e.filter { !isHw(it) }
        }
    }

    fun list(mime: String): Info {
        val e = encoders(mime)
        return Info(e.filter { isHw(it) }.map { it.name }, e.filter { isSw(it) }.map { it.name })
    }

    fun canDecode(mime: String): Boolean =
        all().any { !it.isEncoder && supports(it, mime) }

    /** Kiểm tra trước khi chạy: có encoder hỗ trợ kích thước / FPS / bitrate này không. */
    fun preflight(mime: String, enc: Int, w: Int, h: Int, fps: Double, bitrate: Int, fast: Boolean): Check {
        val cands = pick(mime, enc)
        if (cands.isEmpty()) {
            return Check(false, "Máy không có encoder phù hợp cho định dạng này.", bitrate, null)
        }
        var lastWhy = ""
        for (info in cands) {
            try {
                val caps = info.getCapabilitiesForType(mime)
                val vc = caps.videoCapabilities
                if (w > 0 && h > 0 && !(vc.isSizeSupported(w, h) || vc.isSizeSupported(h, w))) {
                    lastWhy = "${info.name} không hỗ trợ ${w}x$h"; continue
                }
                if (w > 0 && h > 0 && fps > 0) {
                    val okRate = vc.areSizeAndRateSupported(w, h, fps) || vc.areSizeAndRateSupported(h, w, fps)
                    if (!okRate) { lastWhy = "${info.name} không hỗ trợ ${w}x$h ở ${fps.toInt()} fps"; continue }
                }
                val br = bitrate.coerceIn(vc.bitrateRange.lower, vc.bitrateRange.upper)
                val ec = caps.encoderCapabilities
                val wantCbr = fast
                val mode = when {
                    wantCbr && ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) ->
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                    ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR) ->
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                    ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) ->
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                    else -> null
                }
                return Check(true, "", br, info.name, mode)
            } catch (e: Throwable) {
                lastWhy = "${info.name}: ${e.message}"
            }
        }
        return Check(false, "Không có encoder nào nhận được video này ($lastWhy).", bitrate, null)
    }

    /**
     * Bộ chọn encoder cho Media3. mode: 0 tự động (ưu tiên phần cứng), 1 chỉ phần cứng, 2 chỉ phần mềm.
     * Nếu có name (đã chọn lúc preflight) thì dùng đúng encoder đó.
     */
    fun selector(mode: Int, name: String?): EncoderSelector = EncoderSelector { mime ->
        var list = pick(mime, mode)
        if (name != null) {
            val byName = encoders(mime).filter { it.name == name }
            if (byName.isNotEmpty()) list = byName
        }
        ImmutableList.copyOf(list)
    }
}

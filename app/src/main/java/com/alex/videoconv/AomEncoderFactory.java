package com.alex.videoconv;

import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.transformer.Codec;
import androidx.media3.transformer.ExportException;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Collections;

/**
 * Encoder AV1 phần mềm dùng libaom hoặc SVT-AV1 (cờ svt), cắm vào Transformer qua Codec.EncoderFactory.
 * Transformer vẽ khung hình lên Surface của ImageReader (RGBA) -> đổi sang I420 -> libaom/SVT-AV1 -> gói AV1 -> muxer.
 * Âm thanh vẫn dùng encoder mặc định (audioFactory).
 */
@UnstableApi
public final class AomEncoderFactory implements Codec.EncoderFactory {
    // preset SVT-AV1 (0..13, cao = nhanh). Chế độ nhanh bắt buộc >= 10 vì dùng RTC + CBR low-delay
    static final int SVT_PRESET_STD = 8, SVT_PRESET_FAST = 10;
    private final Codec.EncoderFactory audioFactory;
    private final int bitrate;
    private final double fps;
    private final boolean fast;
    private final int cqLevel;
    private final boolean svt;

    public AomEncoderFactory(Codec.EncoderFactory audioFactory, int bitrate, double fps, boolean fast, int cqLevel) { this(audioFactory, bitrate, fps, fast, cqLevel, false); }

    public AomEncoderFactory(Codec.EncoderFactory audioFactory, int bitrate, double fps, boolean fast, int cqLevel, boolean svt) {
        this.audioFactory = audioFactory; this.bitrate = bitrate; this.fps = fps > 0 ? fps : 30.0; this.fast = fast; this.cqLevel = cqLevel; this.svt = svt;
    }

    @Override
    public Codec createForAudioEncoding(Format format) throws ExportException {
        return audioFactory.createForAudioEncoding(format);
    }

    @Override
    public Codec createForVideoEncoding(Format format) throws ExportException {
        if (svt ? !SvtNative.available() : !AomNative.available())
            throw ExportException.createForUnexpected(new IllegalStateException(svt ? "Không nạp được SVT-AV1 (svtjni)" : "Không nạp được libaom (aomjni)"));
        int w = Math.max(2, format.width) & ~1, h = Math.max(2, format.height) & ~1;   // kích thước chẵn
        return new AomCodec(w, h, fps, bitrate, fast, cqLevel, svt);
    }

    @Override public boolean audioNeedsEncoding() { return audioFactory.audioNeedsEncoding(); }
    @Override public boolean videoNeedsEncoding() { return true; }   // luôn mã hoá lại, không để Transformer chọn transmux

    // ---------------------------------------------------------------------------------------------
    private static final class Packet {
        final ByteBuffer data; final long ptsUs; final boolean key; private boolean freed;
        Packet(ByteBuffer d, long p, boolean k) { data = d; ptsUs = p; key = k; }
        // bộ nhớ gói do malloc ở phía C cấp, phải trả về đúng 1 lần
        void free(boolean svt) { if (!freed) { freed = true; if (svt) SvtNative.nFree(data); else AomNative.nFree(data); } }
    }

    private static final class AomCodec implements Codec {
        private final int w, h; private final double fps; private final int bitrate; private final boolean svt;
        private final long handle;
        private final ImageReader reader;
        private final HandlerThread thread;
        private final Handler handler;
        private final ArrayDeque<Packet> queue = new ArrayDeque<>();
        private volatile long lastEncMs = 0;
        private final long[] meta = new long[2];   // [pts, key] — chỉ dùng trên luồng aom-enc
        private final Format outFormat;
        private final Format cfgFormat;
        private volatile String error;
        private volatile boolean eosSignalled, flushed, released;

        // --- chọn engine: libaom hoặc SVT-AV1 (cùng bộ hàm native) ---
        private long nCreate(int w, int h, int num, int den, int kbps, int speed, int threads, boolean fast, int cq) { return svt ? SvtNative.nCreate(w, h, num, den, kbps, speed, threads, fast, cq) : AomNative.nCreate(w, h, num, den, kbps, speed, threads, fast, cq); }
        private byte[] nAv1C() { return svt ? SvtNative.nAv1C(handle) : AomNative.nAv1C(handle); }
        private int nEncode(java.nio.ByteBuffer b, int stride, long pts) { return svt ? SvtNative.nEncode(handle, b, stride, pts, false) : AomNative.nEncode(handle, b, stride, pts, false); }
        private int nFlush() { return svt ? SvtNative.nFlush(handle) : AomNative.nFlush(handle); }
        private ByteBuffer nNext() { return svt ? SvtNative.nNext(handle, meta) : AomNative.nNext(handle, meta); }
        private String nError() { return svt ? SvtNative.nError(handle) : AomNative.nError(handle); }
        private void nDestroy() { if (svt) SvtNative.nDestroy(handle); else AomNative.nDestroy(handle); }

        AomCodec(int w, int h, double fps, int bitrate, boolean fast, int cqLevel, boolean svt) throws ExportException {
            this.w = w; this.h = h; this.fps = fps; this.bitrate = bitrate; this.svt = svt;
            int threads = Thermal.encoderThreads();   // chỉ tính lõi lớn, giảm nếu máy đã ấm
            int num = (int) Math.round(fps * 1000), den = 1000;
            // libaom: cpu-used 9 (nhanh) / 6 (chuẩn). SVT-AV1: preset 10 + RTC (nhanh) / 8 (chuẩn)
            int speed = svt ? (fast ? SVT_PRESET_FAST : SVT_PRESET_STD) : (fast ? 9 : 6);
            handle = nCreate(w, h, num, den, Math.max(50, bitrate / 1000), speed, threads, fast, cqLevel);
            if (handle == 0)
                throw ExportException.createForUnexpected(new IllegalStateException((svt ? "SVT-AV1" : "libaom") + " không khởi tạo được (" + w + "×" + h + ")"));
            byte[] av1c = nAv1C();
            Format.Builder fb = new Format.Builder().setSampleMimeType(MimeTypes.VIDEO_AV1)
                    .setWidth(w).setHeight(h).setFrameRate((float) fps).setAverageBitrate(bitrate);
            cfgFormat = fb.build();
            outFormat = av1c != null ? fb.setInitializationData(Collections.singletonList(av1c)).build() : cfgFormat;
            thread = new HandlerThread(svt ? "svt-enc" : "aom-enc", android.os.Process.THREAD_PRIORITY_BACKGROUND);
            thread.start();
            handler = new Handler(thread.getLooper());
            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 4);
            reader.setOnImageAvailableListener(r -> pump(true), handler);
        }

        // Lấy hết khung đang chờ trong ImageReader, mã hoá, đẩy gói vào hàng đợi
        private void pump(boolean unused) {
            if (released || error != null) return;
            try {
                Image img;
                while (true) {
                    img = reader.acquireNextImage();
                    if (img == null) break;
                    try { Thermal.gate(lastEncMs, () -> released); } catch (Throwable ignored) {}   // nghỉ/tạm dừng khi máy nóng
                    if (released) { img.close(); return; }
                    try {
                        Image.Plane p = img.getPlanes()[0];
                        long pts = img.getTimestamp() / 1000L;
                        long t0 = android.os.SystemClock.elapsedRealtime();
                        int n = nEncode(p.getBuffer(), p.getRowStride(), pts);
                        lastEncMs = android.os.SystemClock.elapsedRealtime() - t0;
                        if (n < 0) { error = nError(); return; }
                        collect();
                    } finally { img.close(); }
                }
            } catch (Throwable t) { error = String.valueOf(t.getMessage()); }
        }

        // Mỗi gói là một direct ByteBuffer bọc thẳng vùng nhớ native (không copy, không allocateDirect)
        private void collect() {
            ByteBuffer d;
            while ((d = nNext()) != null) {
                synchronized (queue) { queue.add(new Packet(d, meta[0], meta[1] != 0)); }
            }
        }

        private ExportException fail() { return ExportException.createForUnexpected(new IllegalStateException((svt ? "SVT-AV1: " : "libaom: ") + error)); }

        @Override public Format getConfigurationFormat() { return cfgFormat; }
        @Override public String getName() { return svt ? "svt-av1" : "libaom"; }
        @Override public Format getInputFormat() { return cfgFormat; }
        public int getMaxPendingFrameCount() { return Integer.MAX_VALUE; }
        @Override public Surface getInputSurface() { return reader.getSurface(); }

        @Override public void signalEndOfInputStream() throws ExportException {
            if (error != null) throw fail();
            eosSignalled = true;
            handler.post(() -> {
                pump(true);
                if (error == null && !released) {
                    if (nFlush() < 0) error = nError(); else collect();
                }
                flushed = true;
            });
        }

        @Override public boolean maybeDequeueInputBuffer(DecoderInputBuffer inputBuffer) { return false; }
        @Override public void queueInputBuffer(DecoderInputBuffer inputBuffer) { throw new UnsupportedOperationException(); }

        @Override public Format getOutputFormat() throws ExportException { if (error != null) throw fail(); return outFormat; }

        @Override public ByteBuffer getOutputBuffer() throws ExportException {
            if (error != null) throw fail();
            synchronized (queue) { Packet p = queue.peek(); if (p == null) return null; p.data.rewind(); return p.data; }
        }

        @Override public MediaCodec.BufferInfo getOutputBufferInfo() throws ExportException {
            if (error != null) throw fail();
            synchronized (queue) {
                Packet p = queue.peek(); if (p == null) return null;
                MediaCodec.BufferInfo i = new MediaCodec.BufferInfo();
                i.set(0, p.data.capacity(), p.ptsUs, p.key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                return i;
            }
        }

        @Override public void releaseOutputBuffer(boolean render) { dropHead(); }
        @Override public void releaseOutputBuffer(long renderPresentationTimeUs) { dropHead(); }

        private void dropHead() { Packet p; synchronized (queue) { p = queue.poll(); } if (p != null) p.free(svt); }

        @Override public boolean isEnded() { synchronized (queue) { return eosSignalled && flushed && queue.isEmpty(); } }

        @Override public void release() {
            if (released) return;
            released = true;
            try { reader.setOnImageAvailableListener(null, null); } catch (Throwable ignored) {}
            // dừng thread xong mới giải phóng bộ nhớ native để tránh đua
            handler.post(() -> { nDestroy(); synchronized (queue) { for (Packet p : queue) p.free(svt); queue.clear(); } try { reader.close(); } catch (Throwable ignored) {} thread.quitSafely(); });
        }
    }
}

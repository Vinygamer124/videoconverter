package com.alex.videoconv;

// Cầu nối JNI tới libaom (xem src/main/cpp/aomjni.c)
public final class AomNative {
    private static boolean loaded;
    static {
        try { System.loadLibrary("aomjni"); loaded = true; } catch (Throwable t) { loaded = false; }
    }
    private AomNative() {}
    public static boolean available() { return loaded; }

    static native long nCreate(int w, int h, int fpsNum, int fpsDen, int bitrateKbps, int cpuUsed, int threads, boolean fast, int cqLevel);
    static native byte[] nAv1C(long h);
    static native int nEncode(long h, java.nio.ByteBuffer rgba, int rowStride, long ptsUs, boolean key);
    static native int nFlush(long h);
    // Trả direct ByteBuffer bọc gói (meta[0]=pts, meta[1]=key) hoặc null; phải gọi nFree đúng 1 lần cho mỗi gói
    static native java.nio.ByteBuffer nNext(long h, long[] meta);
    static native void nFree(java.nio.ByteBuffer buf);
    static native String nError(long h);
    static native void nDestroy(long h);
}

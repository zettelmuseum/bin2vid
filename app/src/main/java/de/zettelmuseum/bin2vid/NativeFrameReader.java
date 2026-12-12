package de.zettelmuseum.bin2vid;

import android.graphics.Bitmap;

/** JNI bridge for native per-tile image sampling and carrier correlation. */
final class NativeFrameReader {
    static {
        System.loadLibrary("bin2vid");
    }

    private NativeFrameReader() { }

    static int[] sample(Bitmap bitmap, int[] reference, int cellLimit) {
        return nativeSample(bitmap, reference, cellLimit);
    }

    private static native int[] nativeSample(Bitmap bitmap, int[] reference, int cellLimit);
}

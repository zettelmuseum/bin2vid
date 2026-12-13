package de.zettelmuseum.bin2vid;

import android.graphics.Bitmap;

/** JNI bridge for native per-tile image sampling and carrier correlation. */
final class NativeFrameReader {
    static {
        System.loadLibrary("bin2vid");
    }

    private NativeFrameReader() { }

    static int[] sampleGray(byte[] gray, int[] reference, int cellLimit,
                            float[] confidence) {
        if (gray == null || gray.length != FramePacketCodec.VIDEO_WIDTH
                * FramePacketCodec.VIDEO_HEIGHT) {
            throw new IllegalArgumentException("Wrong grayscale frame size");
        }
        if (reference == null || reference.length != FramePacketCodec.VIDEO_WIDTH
                * FramePacketCodec.VIDEO_HEIGHT) {
            throw new IllegalArgumentException("Wrong reference pixel count");
        }
        if (confidence == null || confidence.length
                != FramePacketCodec.CELL_COUNT * FramePacketCodec.SYMBOL_BITS) {
            throw new IllegalArgumentException("Wrong carrier-confidence array size");
        }
        return nativeSampleGray(gray, reference, cellLimit, confidence);
    }

    private static native int[] nativeSampleGray(byte[] gray, int[] reference,
                                                  int cellLimit, float[] confidence);

    static int[] sampleBootstrapGray(byte[] gray) {
        if (gray == null || gray.length != FramePacketCodec.VIDEO_WIDTH
                * FramePacketCodec.VIDEO_HEIGHT) {
            throw new IllegalArgumentException("Wrong grayscale bootstrap frame size");
        }
        return nativeSampleBootstrapGray(gray);
    }

    private static native int[] nativeSampleBootstrapGray(byte[] gray);

    static int[] sampleBootstrap(Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled()
                || bitmap.getWidth() != FramePacketCodec.VIDEO_WIDTH
                || bitmap.getHeight() != FramePacketCodec.VIDEO_HEIGHT) {
            throw new IllegalArgumentException("Wrong bootstrap bitmap dimensions");
        }
        return nativeSampleBootstrap(bitmap);
    }

    private static native int[] nativeSampleBootstrap(Bitmap bitmap);

    static int[] sampleRgb(byte[] rgb, int[] reference, int cellLimit) {
        if (rgb == null || rgb.length != FramePacketCodec.VIDEO_WIDTH
                * FramePacketCodec.VIDEO_HEIGHT * 3) {
            throw new IllegalArgumentException("Wrong RGB24 frame size");
        }
        if (reference == null || reference.length != FramePacketCodec.VIDEO_WIDTH
                * FramePacketCodec.VIDEO_HEIGHT) {
            throw new IllegalArgumentException("Wrong reference pixel count");
        }
        return nativeSampleRgb(rgb, reference, cellLimit);
    }

    private static native int[] nativeSampleRgb(byte[] rgb, int[] reference,
                                                 int cellLimit);

    static int[] sample(Bitmap bitmap, int[] reference, int cellLimit) {
        return nativeSample(bitmap, reference, cellLimit);
    }

    private static native int[] nativeSample(Bitmap bitmap, int[] reference, int cellLimit);
}

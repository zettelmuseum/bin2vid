package de.zettelmuseum.bin2vid;

import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.media.Image;

import java.io.IOException;

/**
 * Thin Android adapter for the native artwork renderer and native carrier codec.
 * Java is limited to Android image/file interfaces; all artwork and quote rasterization
 * is performed by the shared C++ core.
 */
public final class ArtFrameCodec {
    private static final int WIDTH = FramePacketCodec.VIDEO_WIDTH;
    private static final int HEIGHT = FramePacketCodec.VIDEO_HEIGHT;
    private static final int PIXELS = WIDTH * HEIGHT;
    private static final int CHROMA = PIXELS / 4;
    private static final int PACKED_BASE_SIZE = PIXELS * 2 + CHROMA * 2;

    private static int[] cachedBootstrapPixels;
    private static int[] cachedReferencePixels;
    private static int cachedReferenceSeed = Integer.MIN_VALUE;
    private static String cachedReferenceQuote;

    private ArtFrameCodec() { }

    /** Prepare the unique, quote-bearing picture once per video, entirely in C++. */
    public static YuvBase prepareBaseYuv(String quote, int visualSeed) {
        String normalized = FramePacketCodec.normalizeQuote(quote);
        byte[] packed = NativeArtwork.prepareBase(normalized, visualSeed);
        if (packed == null || packed.length != PACKED_BASE_SIZE) {
            throw new IllegalStateException("Native artwork renderer returned an invalid YUV base.");
        }
        return new YuvBase(packed);
    }

    public static void writeToImage(int[] symbols, YuvBase base, Image image)
            throws IOException {
        if (symbols == null || symbols.length != FramePacketCodec.CELL_COUNT) {
            throw new IllegalArgumentException("Wrong frame symbol count");
        }
        if (base == null || image == null || image.getFormat() != ImageFormat.YUV_420_888
                || image.getWidth() != WIDTH || image.getHeight() != HEIGHT) {
            throw new IOException("Der Video-Encoder liefert kein passendes YUV-Bild.");
        }
        NativeFrameWriter.write(image, base.packed, symbols);
    }

    public static void writeToRaw(int[] symbols, YuvBase base, byte[] yuv)
            throws IOException {
        int expected = WIDTH * HEIGHT * 3 / 2;
        if (symbols == null || symbols.length != FramePacketCodec.CELL_COUNT
                || base == null || yuv == null || yuv.length != expected) {
            throw new IOException("Wrong raw YUV frame or carrier dimensions");
        }
        NativeFrameWriter.writeRaw(yuv, base.packed, symbols);
    }

    public static int[] sampleBootstrap(Bitmap source) {
        if (source == null || source.isRecycled()
                || source.getWidth() < 320 || source.getHeight() < 180) {
            throw new IllegalArgumentException("Video frame is too small");
        }
        Bitmap normalized = source;
        boolean recycleNormalized = false;
        if (source.getWidth() != WIDTH || source.getHeight() != HEIGHT) {
            normalized = Bitmap.createScaledBitmap(source, WIDTH, HEIGHT, true);
            recycleNormalized = normalized != source;
        }
        try {
            return NativeFrameReader.sampleBootstrap(normalized);
        } finally {
            if (recycleNormalized) normalized.recycle();
        }
    }

    public static int[] sample(Bitmap source, String quote, int visualSeed) {
        return sampleWithReference(source, seededReferencePixels(quote, visualSeed),
                FramePacketCodec.CELL_COUNT);
    }

    /** Legacy sampler retained for callers that do not have a decoded seed yet. */
    public static int[] sample(Bitmap source) {
        return sampleWithReference(source, bootstrapPixels(), FramePacketCodec.CELL_COUNT);
    }

    private static int[] sampleWithReference(Bitmap source, int[] base, int cellLimit) {
        if (source == null || source.isRecycled()
                || source.getWidth() < 320 || source.getHeight() < 180) {
            throw new IllegalArgumentException("Video frame is too small");
        }
        Bitmap normalized = source;
        boolean recycleNormalized = false;
        if (source.getWidth() != WIDTH || source.getHeight() != HEIGHT) {
            normalized = Bitmap.createScaledBitmap(source, WIDTH, HEIGHT, true);
            recycleNormalized = normalized != source;
        }
        try {
            return NativeFrameReader.sample(normalized, base, cellLimit);
        } finally {
            if (recycleNormalized) normalized.recycle();
        }
    }

    public static int[] sampleBootstrapGray(byte[] gray) {
        return NativeFrameReader.sampleBootstrapGray(gray);
    }

    public static int[] sampleGray(byte[] gray, String quote, int visualSeed,
                                   float[] confidence) {
        return NativeFrameReader.sampleGray(gray, seededReferencePixels(quote, visualSeed),
                FramePacketCodec.CELL_COUNT, confidence);
    }

    public static int[] sampleBootstrapRgb(byte[] rgb) {
        return NativeFrameReader.sampleRgb(rgb, bootstrapPixels(),
                FramePacketCodec.BOOTSTRAP_CELLS);
    }

    public static int[] sampleRgb(byte[] rgb, String quote, int visualSeed) {
        return NativeFrameReader.sampleRgb(rgb, seededReferencePixels(quote, visualSeed),
                FramePacketCodec.CELL_COUNT);
    }

    private static int[] bootstrapPixels() {
        synchronized (ArtFrameCodec.class) {
            if (cachedBootstrapPixels == null) {
                cachedBootstrapPixels = NativeArtwork.bootstrapPixels();
                if (cachedBootstrapPixels == null || cachedBootstrapPixels.length != PIXELS) {
                    throw new IllegalStateException("Native bootstrap artwork has invalid dimensions.");
                }
            }
            return cachedBootstrapPixels;
        }
    }

    private static int[] seededReferencePixels(String quote, int seed) {
        String normalized = FramePacketCodec.normalizeQuote(quote);
        synchronized (ArtFrameCodec.class) {
            if (cachedReferencePixels == null || cachedReferenceSeed != seed
                    || !normalized.equals(cachedReferenceQuote)) {
                cachedReferencePixels = NativeArtwork.referencePixels(normalized, seed);
                if (cachedReferencePixels == null || cachedReferencePixels.length != PIXELS) {
                    throw new IllegalStateException("Native reference artwork has invalid dimensions.");
                }
                cachedReferenceSeed = seed;
                cachedReferenceQuote = normalized;
            }
            return cachedReferencePixels;
        }
    }

    public static final class YuvBase {
        private final byte[] packed;

        private YuvBase(byte[] packed) {
            this.packed = packed;
        }
    }
}

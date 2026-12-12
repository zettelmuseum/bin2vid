package de.zettelmuseum.bin2vid;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.LinearGradient;
import android.graphics.Typeface;
import android.media.Image;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;

/** Seeded quote artwork with the data carrier embedded across the entire image. */
public final class ArtFrameCodec {
    private static final int WIDTH = FramePacketCodec.VIDEO_WIDTH;
    private static final int HEIGHT = FramePacketCodec.VIDEO_HEIGHT;
    private static final int TILE = FramePacketCodec.TILE_SIZE;
    private static final int BOOTSTRAP_SAFE_TOP = 112;
    private static final double[][][] BASIS = new double[4][TILE][TILE];
    private static final int[][] CARRIERS = { {0, 1}, {1, 0}, {1, 1}, {0, 2} };

    private static int[] cachedBootstrapPixels;
    private static int[] cachedReferencePixels;
    private static int cachedReferenceSeed = Integer.MIN_VALUE;
    private static String cachedReferenceQuote;

    static {
        for (int k = 0; k < CARRIERS.length; k++) {
            int u = CARRIERS[k][0];
            int v = CARRIERS[k][1];
            double norm = 0.0;
            for (int y = 0; y < TILE; y++) {
                for (int x = 0; x < TILE; x++) {
                    double value = Math.cos(Math.PI * (x + 0.5) * u / TILE)
                            * Math.cos(Math.PI * (y + 0.5) * v / TILE);
                    BASIS[k][y][x] = value;
                    norm += value * value;
                }
            }
            double scale = 1.0 / Math.sqrt(norm);
            for (int y = 0; y < TILE; y++) {
                for (int x = 0; x < TILE; x++) BASIS[k][y][x] *= scale;
            }
        }
    }

    private ArtFrameCodec() { }

    /** Prepare the unique, quote-bearing picture once per video. */
    public static YuvBase prepareBaseYuv(String quote, int visualSeed) {
        Bitmap bitmap = createSeededArtwork(visualSeed);
        drawQuote(new Canvas(bitmap), quote, visualSeed);
        int[] pixels = new int[WIDTH * HEIGHT];
        bitmap.getPixels(pixels, 0, WIDTH, 0, 0, WIDTH, HEIGHT);
        bitmap.recycle();

        byte[] yPlane = new byte[WIDTH * HEIGHT];
        byte[] yRemainder = new byte[WIDTH * HEIGHT];
        byte[] uPlane = new byte[(WIDTH / 2) * (HEIGHT / 2)];
        byte[] vPlane = new byte[uPlane.length];

        for (int y = 0; y < HEIGHT; y++) {
            int row = y * WIDTH;
            for (int x = 0; x < WIDTH; x++) {
                int pixel = pixels[row + x];
                int red = (pixel >>> 16) & 0xFF;
                int green = (pixel >>> 8) & 0xFF;
                int blue = pixel & 0xFF;
                int numerator = 66 * red + 129 * green + 25 * blue + 128;
                yPlane[row + x] = (byte) clamp((numerator >> 8) + 16);
                yRemainder[row + x] = (byte) (numerator & 0xFF);
            }
        }

        for (int y = 0; y < HEIGHT; y += 2) {
            for (int x = 0; x < WIDTH; x += 2) {
                int sumU = 0;
                int sumV = 0;
                for (int dy = 0; dy < 2; dy++) {
                    for (int dx = 0; dx < 2; dx++) {
                        int pixel = pixels[(y + dy) * WIDTH + x + dx];
                        int red = (pixel >>> 16) & 0xFF;
                        int green = (pixel >>> 8) & 0xFF;
                        int blue = pixel & 0xFF;
                        sumU += clamp(((-38 * red - 74 * green + 112 * blue + 128) >> 8) + 128);
                        sumV += clamp(((112 * red - 94 * green - 18 * blue + 128) >> 8) + 128);
                    }
                }
                int chroma = (y / 2) * (WIDTH / 2) + x / 2;
                uPlane[chroma] = (byte) ((sumU + 2) / 4);
                vPlane[chroma] = (byte) ((sumV + 2) / 4);
            }
        }
        Arrays.fill(pixels, 0);
        return new YuvBase(yPlane, yRemainder, uPlane, vPlane);
    }

    /** Writes the complete frame through the native ARM-optimized pixel loop. */
    public static void writeToImage(int[] symbols, YuvBase base, Image image)
            throws IOException {
        if (symbols == null || symbols.length != FramePacketCodec.CELL_COUNT) {
            throw new IllegalArgumentException("Wrong frame symbol count");
        }
        if (image == null || image.getFormat() != ImageFormat.YUV_420_888
                || image.getWidth() != WIDTH || image.getHeight() != HEIGHT) {
            throw new IOException("Der Video-Encoder liefert kein passendes YUV-Bild.");
        }
        NativeFrameWriter.write(image, base.y, base.remainder, base.u, base.v, symbols);
    }

    /** Writes one complete planar YUV420 frame for the native FFmpeg pipeline. */
    public static void writeToRaw(int[] symbols, YuvBase base, byte[] yuv)
            throws IOException {
        int expected = WIDTH * HEIGHT * 3 / 2;
        if (yuv == null || yuv.length != expected) {
            throw new IOException("Wrong raw YUV frame size");
        }
        NativeFrameWriter.writeRaw(yuv, base.y, base.u, base.v, symbols);
    }

    /** Samples only the header region against its invariant background; used to learn quote and seed. */
    public static int[] sampleBootstrap(Bitmap source) {
        return sampleWithReference(source, bootstrapPixels(), FramePacketCodec.BOOTSTRAP_CELLS);
    }

    /** Samples the full video against the exact per-video artwork and quote recovered from its header. */
    public static int[] sample(Bitmap source, String quote, int visualSeed) {
        return sampleWithReference(source, seededReferencePixels(quote, visualSeed),
                FramePacketCodec.CELL_COUNT);
    }

    /** Legacy sampler for v2/v3 videos. */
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

    /** Samples an 8-bit luma frame decoded by FFmpeg without creating a Bitmap. */
    public static int[] sampleBootstrapGray(byte[] gray) {
        return NativeFrameReader.sampleGray(gray, bootstrapPixels(),
                FramePacketCodec.BOOTSTRAP_CELLS);
    }

    /** Samples a full luma frame against the exact quote/artwork reference. */
    public static int[] sampleGray(byte[] gray, String quote, int visualSeed) {
        return NativeFrameReader.sampleGray(gray, seededReferencePixels(quote, visualSeed),
                FramePacketCodec.CELL_COUNT);
    }

    /** Samples an RGB24 frame decoded by FFmpeg without creating an Android Bitmap. */
    public static int[] sampleBootstrapRgb(byte[] rgb) {
        return NativeFrameReader.sampleRgb(rgb, bootstrapPixels(),
                FramePacketCodec.BOOTSTRAP_CELLS);
    }

    /** Samples a full RGB24 frame against the exact quote/artwork reference. */
    public static int[] sampleRgb(byte[] rgb, String quote, int visualSeed) {
        return NativeFrameReader.sampleRgb(rgb, seededReferencePixels(quote, visualSeed),
                FramePacketCodec.CELL_COUNT);
    }

    private static int[] bootstrapPixels() {
        synchronized (ArtFrameCodec.class) {
            if (cachedBootstrapPixels == null) {
                Bitmap bitmap = createBaseArtwork();
                cachedBootstrapPixels = new int[WIDTH * HEIGHT];
                bitmap.getPixels(cachedBootstrapPixels, 0, WIDTH, 0, 0, WIDTH, HEIGHT);
                bitmap.recycle();
            }
            return cachedBootstrapPixels;
        }
    }

    private static int[] seededReferencePixels(String quote, int seed) {
        String normalizedQuote = FramePacketCodec.normalizeQuote(quote);
        synchronized (ArtFrameCodec.class) {
            if (cachedReferencePixels == null || cachedReferenceSeed != seed
                    || !normalizedQuote.equals(cachedReferenceQuote)) {
                Bitmap bitmap = createSeededArtwork(seed);
                drawQuote(new Canvas(bitmap), normalizedQuote, seed);
                cachedReferencePixels = new int[WIDTH * HEIGHT];
                bitmap.getPixels(cachedReferencePixels, 0, WIDTH, 0, 0, WIDTH, HEIGHT);
                bitmap.recycle();
                cachedReferenceSeed = seed;
                cachedReferenceQuote = normalizedQuote;
            }
            return cachedReferencePixels;
        }
    }

    private static Bitmap createSeededArtwork(int seed) {
        Bitmap bitmap = createBaseArtwork();
        Canvas canvas = new Canvas(bitmap);
        Random random = new Random(((long) seed << 32) ^ (seed * 0x9E3779B97F4A7C15L));
        canvas.save();
        canvas.clipRect(0, BOOTSTRAP_SAFE_TOP, WIDTH, HEIGHT);

        int[][] palettes = {
                { 0xA84C9C9C, 0x557A6B83, 0x008F6A87 },
                { 0xA97E9A75, 0x557B879B, 0x008A6F8C },
                { 0xA98E6A87, 0x557F9DB0, 0x008B9C9C },
                { 0xA96F8E9B, 0x557E6B61, 0x008C7A83 },
                { 0xA99B8068, 0x557D9E91, 0x008A7B9C },
                { 0xA97F9DB0, 0x557E6B8C, 0x008D8B74 }
        };
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
        for (int i = 0; i < 7; i++) {
            float x = 90 + random.nextFloat() * (WIDTH - 180);
            float y = BOOTSTRAP_SAFE_TOP + 80 + random.nextFloat() * (HEIGHT - BOOTSTRAP_SAFE_TOP - 160);
            float radius = 180 + random.nextFloat() * 520;
            drawGlow(canvas, paint, x, y, radius, palettes[random.nextInt(palettes.length)]);
        }

        int composition = Math.floorMod(seed, 5);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        if (composition == 0 || composition == 3) {
            paint.setStyle(Paint.Style.STROKE);
            int bands = composition == 0 ? 5 : 11;
            for (int i = 0; i < bands; i++) {
                float y0 = BOOTSTRAP_SAFE_TOP + random.nextFloat() * 760;
                Path ribbon = new Path();
                ribbon.moveTo(-100, y0);
                ribbon.cubicTo(WIDTH * 0.22f, y0 - 220 + random.nextFloat() * 440,
                        WIDTH * 0.70f, y0 + 220 - random.nextFloat() * 440,
                        WIDTH + 100, y0 - 100 + random.nextFloat() * 200);
                paint.setStrokeWidth((composition == 0 ? 24 : 9) + random.nextFloat() * 42);
                paint.setColor(random.nextBoolean() ? 0x28FFFFFF : 0x267FBDD0);
                canvas.drawPath(ribbon, paint);
            }
        } else if (composition == 1) {
            paint.setStyle(Paint.Style.STROKE);
            float cx = random.nextFloat() * WIDTH;
            float cy = BOOTSTRAP_SAFE_TOP + 360 + random.nextFloat() * 300;
            for (int i = 0; i < 13; i++) {
                float radius = 100 + i * 74;
                paint.setStrokeWidth(7 + random.nextFloat() * 13);
                paint.setColor(i % 2 == 0 ? 0x35FFFFFF : 0x357FBDD0);
                canvas.drawCircle(cx, cy, radius, paint);
            }
        } else if (composition == 2) {
            paint.setStyle(Paint.Style.FILL);
            for (int i = 0; i < 18; i++) {
                float x = random.nextFloat() * WIDTH;
                float y = BOOTSTRAP_SAFE_TOP + random.nextFloat() * 850;
                float w = 180 + random.nextFloat() * 620;
                float h = 90 + random.nextFloat() * 330;
                Path facet = new Path();
                facet.moveTo(x, y);
                facet.lineTo(x + w, y - h * 0.35f);
                facet.lineTo(x + w * 0.72f, y + h);
                facet.lineTo(x - w * 0.28f, y + h * 0.58f);
                facet.close();
                paint.setColor(i % 2 == 0 ? 0x287FBDD0 : 0x25FFFFFF);
                canvas.drawPath(facet, paint);
            }
        } else {
            paint.setStyle(Paint.Style.FILL);
            for (int i = 0; i < 22; i++) {
                float x = random.nextFloat() * WIDTH;
                float y = BOOTSTRAP_SAFE_TOP + random.nextFloat() * 850;
                float radius = 55 + random.nextFloat() * 260;
                paint.setColor(i % 3 == 0 ? 0x357FBDD0 : 0x24FFFFFF);
                canvas.drawCircle(x, y, radius, paint);
            }
        }
        canvas.restore();
        return bitmap;
    }

    private static void drawQuote(Canvas canvas, String text, int seed) {
        String quote = FramePacketCodec.normalizeQuote(text);
        TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        paint.setColor(0xFFF8F3E9);
        String family = (seed & 1) == 0 ? "serif" : "sans-serif";
        paint.setTypeface(Typeface.create(family, Typeface.BOLD_ITALIC));
        paint.setShadowLayer(7.0f, 0.0f, 3.0f, 0xD0000000);

        float textSize = quote.length() > 58 ? 82.0f
                : quote.length() > 42 ? 96.0f : 112.0f;
        StaticLayout layout = buildQuoteLayout(quote, paint, textSize);
        while ((layout.getHeight() > 520 || layout.getLineCount() > 4) && textSize > 40.0f) {
            textSize -= 2.0f;
            layout = buildQuoteLayout(quote, paint, textSize);
        }

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(8.0f);
        paint.setColor(0xC0101720);
        canvas.save();
        canvas.translate(0, (HEIGHT - layout.getHeight()) / 2.0f);
        layout.draw(canvas);
        canvas.restore();

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xFFF8F3E9);
        paint.setShadowLayer(7.0f, 0.0f, 3.0f, 0xC0000000);
        canvas.save();
        canvas.translate(0, (HEIGHT - layout.getHeight()) / 2.0f);
        layout.draw(canvas);
        canvas.restore();
    }

    private static StaticLayout buildQuoteLayout(String quote, TextPaint paint, float size) {
        paint.setTextSize(size);
        return StaticLayout.Builder.obtain(quote, 0, quote.length(), paint, WIDTH - 240)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(false)
                .setLineSpacing(3.0f, 1.05f)
                .setMaxLines(4)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build();
    }

    private static void drawGlow(Canvas canvas, Paint paint, float x, float y,
                                 float radius, int[] colours) {
        paint.setShader(new RadialGradient(x, y, radius, colours, null,
                Shader.TileMode.CLAMP));
        canvas.drawCircle(x, y, radius, paint);
        paint.setShader(null);
    }

    private static Bitmap createBaseArtwork() {
        Bitmap bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
        paint.setShader(new LinearGradient(0, 0, WIDTH, HEIGHT,
                new int[] { 0xFF24384E, 0xFF416C77, 0xFF8F8A78, 0xFFBE9275, 0xFFE0C9A0 },
                new float[] { 0.0f, 0.26f, 0.54f, 0.78f, 1.0f }, Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, WIDTH, HEIGHT, paint);
        paint.setShader(null);

        drawGlow(canvas, paint, WIDTH * 0.22f, HEIGHT * 0.28f, 520,
                new int[] { 0xA94C9C9C, 0x553F8C91, 0x004C9C9C });
        drawGlow(canvas, paint, WIDTH * 0.72f, HEIGHT * 0.34f, 610,
                new int[] { 0x998F6A87, 0x557A6B83, 0x008F6A87 });
        drawGlow(canvas, paint, WIDTH * 0.48f, HEIGHT * 0.78f, 720,
                new int[] { 0x887D9E91, 0x557D9E91, 0x007D9E91 });
        drawGlow(canvas, paint, WIDTH * 0.91f, HEIGHT * 0.82f, 430,
                new int[] { 0x887F9DB0, 0x447F9DB0, 0x007F9DB0 });
        drawGlow(canvas, paint, WIDTH * 0.08f, HEIGHT * 0.88f, 390,
                new int[] { 0x887E6B61, 0x337E6B61, 0x007E6B61 });

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(34.0f);
        paint.setColor(0x1CFFFFFF);
        Path ribbon = new Path();
        ribbon.moveTo(-80, HEIGHT * 0.62f);
        ribbon.cubicTo(WIDTH * 0.20f, HEIGHT * 0.05f,
                WIDTH * 0.43f, HEIGHT * 1.05f, WIDTH * 0.62f, HEIGHT * 0.43f);
        ribbon.cubicTo(WIDTH * 0.78f, HEIGHT * 0.02f,
                WIDTH * 0.88f, HEIGHT * 0.94f, WIDTH + 90, HEIGHT * 0.31f);
        canvas.drawPath(ribbon, paint);

        paint.setStrokeWidth(15.0f);
        paint.setColor(0x18F4E3C8);
        Path ribbon2 = new Path();
        ribbon2.moveTo(-60, HEIGHT * 0.20f);
        ribbon2.cubicTo(WIDTH * 0.22f, HEIGHT * 0.74f,
                WIDTH * 0.44f, HEIGHT * 0.02f, WIDTH * 0.67f, HEIGHT * 0.70f);
        ribbon2.cubicTo(WIDTH * 0.81f, HEIGHT * 1.05f,
                WIDTH * 0.89f, HEIGHT * 0.20f, WIDTH + 60, HEIGHT * 0.62f);
        canvas.drawPath(ribbon2, paint);

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0x187E9CA8);
        canvas.drawCircle(WIDTH * 0.24f, HEIGHT * 0.54f, 150, paint);
        paint.setColor(0x147D5F68);
        canvas.drawCircle(WIDTH * 0.78f, HEIGHT * 0.52f, 190, paint);
        return bitmap;
    }

    private static int gray(int binary) {
        return binary ^ (binary >>> 1);
    }
    private static int basePhaseX(int cell) {
        int value = cell * 0x45D9F3B + 0x27100001;
        value ^= value >>> 16;
        return (value >>> 30) & 3;
    }
    private static int basePhaseY(int cell) {
        int value = cell * 0x119DE1F3 + 0x6A09E667;
        value ^= value >>> 13;
        return (value >>> 28) & 3;
    }
    private static int nearestPhase(double angle) {
        if (angle < 0) angle += 2.0 * Math.PI;
        return ((int) Math.round(angle / (Math.PI / 2.0))) & 3;
    }
    private static int luma(int colour) {
        return (77 * Color.red(colour) + 150 * Color.green(colour)
                + 29 * Color.blue(colour)) >> 8;
    }
    private static int clamp(int value) {
        return value < 0 ? 0 : (value > 255 ? 255 : value);
    }

    public static final class YuvBase {
        private final byte[] y, remainder, u, v;
        private YuvBase(byte[] y, byte[] remainder, byte[] u, byte[] v) {
            this.y = y;
            this.remainder = remainder;
            this.u = u;
            this.v = v;
        }
    }
}

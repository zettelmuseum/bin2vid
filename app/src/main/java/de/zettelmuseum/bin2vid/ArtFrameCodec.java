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
    private static final int AMPLITUDE = 11;
    private static final int BOOTSTRAP_SAFE_TOP = 112;

    private static final double[] COS = new double[TILE];
    private static final double[] SIN = new double[TILE];
    private static final double[] PHASE_COS = { 1.0, 0.0, -1.0, 0.0 };
    private static final double[] PHASE_SIN = { 0.0, 1.0, 0.0, -1.0 };
    private static final int[] GRAY_TO_BINARY = { 0, 1, 3, 2 };
    private static final int[][][][] DELTA = new int[4][4][TILE][TILE];

    private static int[] cachedBootstrapPixels;
    private static int[] cachedReferencePixels;
    private static int cachedReferenceSeed = Integer.MIN_VALUE;
    private static String cachedReferenceQuote;

    static {
        for (int i = 0; i < TILE; i++) {
            double angle = 2.0 * Math.PI * (i + 0.5) / TILE;
            COS[i] = Math.cos(angle);
            SIN[i] = Math.sin(angle);
        }
        for (int px = 0; px < 4; px++) {
            for (int py = 0; py < 4; py++) {
                for (int y = 0; y < TILE; y++) {
                    double vertical = COS[y] * PHASE_COS[py] - SIN[y] * PHASE_SIN[py];
                    for (int x = 0; x < TILE; x++) {
                        double horizontal = COS[x] * PHASE_COS[px] - SIN[x] * PHASE_SIN[px];
                        DELTA[px][py][y][x] =
                                (int) Math.round(AMPLITUDE * (horizontal + vertical));
                    }
                }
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

    /** Writes the phase carrier over every tile, including the pixels beneath the quote glyphs. */
    public static void writeToImage(int[] symbols, YuvBase base, Image image)
            throws IOException {
        if (symbols == null || symbols.length != FramePacketCodec.CELL_COUNT) {
            throw new IllegalArgumentException("Wrong frame symbol count");
        }
        if (image == null || image.getFormat() != ImageFormat.YUV_420_888
                || image.getWidth() != WIDTH || image.getHeight() != HEIGHT) {
            throw new IOException("Der Video-Encoder liefert kein passendes YUV-Bild.");
        }
        Image.Plane[] planes = image.getPlanes();
        if (planes.length < 3) {
            throw new IOException("Der Video-Encoder liefert keine drei YUV-Ebenen.");
        }

        ByteBuffer yBuffer = planes[0].getBuffer();
        int yBase = yBuffer.position();
        int yRowStride = planes[0].getRowStride();
        int yPixelStride = planes[0].getPixelStride();

        if (yPixelStride == 1) {
            ByteBuffer output = yBuffer.duplicate();
            for (int y = 0; y < HEIGHT; y++) {
                output.position(yBase + y * yRowStride);
                output.put(base.y, y * WIDTH, WIDTH);
            }
        } else {
            for (int y = 0; y < HEIGHT; y++) {
                int targetRow = yBase + y * yRowStride;
                int sourceRow = y * WIDTH;
                for (int x = 0; x < WIDTH; x++) {
                    yBuffer.put(targetRow + x * yPixelStride, base.y[sourceRow + x]);
                }
            }
        }

        for (int cell = 0; cell < FramePacketCodec.CELL_COUNT; cell++) {
            int symbol = symbols[cell] & 0x0F;
            int phaseX = (gray(symbol & 3) + basePhaseX(cell)) & 3;
            int phaseY = (gray((symbol >>> 2) & 3) + basePhaseY(cell)) & 3;
            int[][] pattern = DELTA[phaseX][phaseY];
            int tileX = (cell % FramePacketCodec.GRID_WIDTH) * TILE;
            int tileY = (cell / FramePacketCodec.GRID_WIDTH) * TILE;

            for (int y = 0; y < TILE; y++) {
                int sourceRow = (tileY + y) * WIDTH + tileX;
                int targetRow = yBase + (tileY + y) * yRowStride + tileX * yPixelStride;
                for (int x = 0; x < TILE; x++) {
                    int source = sourceRow + x;
                    int remainder = base.remainder[source] & 0xFF;
                    int value = (base.y[source] & 0xFF)
                            + ((remainder + 220 * pattern[y][x]) >> 8);
                    yBuffer.put(targetRow + x * yPixelStride, (byte) clamp(value));
                }
            }
        }

        copyPlane(planes[1], base.u, WIDTH / 2, HEIGHT / 2);
        copyPlane(planes[2], base.v, WIDTH / 2, HEIGHT / 2);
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
            int[] observed = new int[WIDTH * HEIGHT];
            normalized.getPixels(observed, 0, WIDTH, 0, 0, WIDTH, HEIGHT);
            int[] result = new int[FramePacketCodec.CELL_COUNT];

            for (int cell = 0; cell < cellLimit; cell++) {
                int tileX = (cell % FramePacketCodec.GRID_WIDTH) * TILE;
                int tileY = (cell / FramePacketCodec.GRID_WIDTH) * TILE;
                double xCos = 0.0, xSin = 0.0, yCos = 0.0, ySin = 0.0;

                for (int y = 0; y < TILE; y++) {
                    int row = (tileY + y) * WIDTH + tileX;
                    double cy = COS[y], sy = SIN[y];
                    for (int x = 0; x < TILE; x++) {
                        int index = row + x;
                        int delta = luma(observed[index]) - luma(base[index]);
                        double cx = COS[x], sx = SIN[x];
                        xCos += delta * cx;
                        xSin += delta * sx;
                        yCos += delta * cy;
                        ySin += delta * sy;
                    }
                }

                int phaseX = (nearestPhase(Math.atan2(-xSin, xCos))
                        - basePhaseX(cell) + 4) & 3;
                int phaseY = (nearestPhase(Math.atan2(-ySin, yCos))
                        - basePhaseY(cell) + 4) & 3;
                result[cell] = GRAY_TO_BINARY[phaseX] | (GRAY_TO_BINARY[phaseY] << 2);
            }
            return result;
        } finally {
            if (recycleNormalized) normalized.recycle();
        }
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

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        for (int i = 0; i < 4; i++) {
            float x0 = -100 + random.nextFloat() * 250;
            float y0 = BOOTSTRAP_SAFE_TOP + random.nextFloat() * 800;
            float x1 = WIDTH * random.nextFloat();
            float y1 = BOOTSTRAP_SAFE_TOP + random.nextFloat() * 800;
            float x2 = WIDTH * random.nextFloat();
            float y2 = BOOTSTRAP_SAFE_TOP + random.nextFloat() * 800;
            float x3 = WIDTH + 100 - random.nextFloat() * 250;
            float y3 = BOOTSTRAP_SAFE_TOP + random.nextFloat() * 800;
            Path ribbon = new Path();
            ribbon.moveTo(x0, y0);
            ribbon.cubicTo(x1, y1, x2, y2, x3, y3);
            paint.setStrokeWidth(10 + random.nextFloat() * 42);
            paint.setColor((random.nextBoolean() ? 0x22 : 0x15) | 0x00FFFFFF);
            paint.setColor(random.nextBoolean() ? 0x22FFFFFF : 0x187FBDD0);
            canvas.drawPath(ribbon, paint);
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

        float textSize = quote.length() > 58 ? 58.0f
                : quote.length() > 42 ? 70.0f : 86.0f;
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

    private static void copyPlane(Image.Plane plane, byte[] source, int width, int height) {
        ByteBuffer buffer = plane.getBuffer();
        int base = buffer.position();
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();
        if (pixelStride == 1) {
            ByteBuffer output = buffer.duplicate();
            for (int y = 0; y < height; y++) {
                output.position(base + y * rowStride);
                output.put(source, y * width, width);
            }
        } else {
            for (int y = 0; y < height; y++) {
                int targetRow = base + y * rowStride;
                int sourceRow = y * width;
                for (int x = 0; x < width; x++) {
                    buffer.put(targetRow + x * pixelStride, source[sourceRow + x]);
                }
            }
        }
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

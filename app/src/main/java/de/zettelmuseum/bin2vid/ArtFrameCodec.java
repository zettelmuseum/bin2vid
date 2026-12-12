package de.zettelmuseum.bin2vid;

import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.Canvas;
import android.graphics.Color;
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

/**
 * Creates a continuous abstract artwork and carries symbols in low-amplitude
 * phase variations of its fine luminance texture. No visible tile outlines are drawn.
 */
public final class ArtFrameCodec {
    private static final int WIDTH = FramePacketCodec.VIDEO_WIDTH;
    private static final int HEIGHT = FramePacketCodec.VIDEO_HEIGHT;
    private static final int TILE = FramePacketCodec.TILE_SIZE;
    private static final int TOP = FramePacketCodec.GRID_TOP;
    private static final int AMPLITUDE = 11;
    private static final int QUOTE_TOP = FramePacketCodec.DATA_GRID_HEIGHT * TILE;
    private static final int QUOTE_HEIGHT = FramePacketCodec.QUOTE_HEIGHT;
    private static final int[][][][] DELTA = new int[4][4][TILE][TILE];

    private static final double[] COS = new double[TILE];
    private static final double[] SIN = new double[TILE];
    private static final double[] PHASE_COS = { 1.0, 0.0, -1.0, 0.0 };
    private static final double[] PHASE_SIN = { 0.0, 1.0, 0.0, -1.0 };
    private static final int[] GRAY_TO_BINARY = { 0, 1, 3, 2 };

    private static Bitmap cachedBase;
    private static int[] cachedBasePixels;

    static {
        for (int i = 0; i < TILE; i++) {
            double angle = 2.0 * Math.PI * (i + 0.5) / TILE;
            COS[i] = Math.cos(angle);
            SIN[i] = Math.sin(angle);
        }
        for (int phaseX = 0; phaseX < 4; phaseX++) {
            for (int phaseY = 0; phaseY < 4; phaseY++) {
                for (int y = 0; y < TILE; y++) {
                    double vertical = COS[y] * PHASE_COS[phaseY]
                            - SIN[y] * PHASE_SIN[phaseY];
                    for (int x = 0; x < TILE; x++) {
                        double horizontal = COS[x] * PHASE_COS[phaseX]
                                - SIN[x] * PHASE_SIN[phaseX];
                        DELTA[phaseX][phaseY][y][x] =
                                (int) Math.round(AMPLITUDE * (horizontal + vertical));
                    }
                }
            }
        }
    }

    private ArtFrameCodec() { }

    /**
     * Creates the static quote artwork once. The quote lives in a dedicated
     * 120-pixel footer outside the 64-row data grid.
     */
    public static YuvBase prepareBaseYuv(String quote) {
        Bitmap bitmap = createBaseArtwork();
        drawQuote(new Canvas(bitmap), quote);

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
                        sumU += clamp(((-38 * red - 74 * green + 112 * blue + 128)
                                >> 8) + 128);
                        sumV += clamp(((112 * red - 94 * green - 18 * blue + 128)
                                >> 8) + 128);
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

    /**
     * Writes a frame directly to the encoder's YUV planes. The artwork and
     * chroma planes are precomputed once; each packet changes luma only.
     */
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

        // The data grid covers the top 960 rows; copy the quote footer
        // separately so it is present in the encoder's Y plane as well.
        copyPlaneRegion(planes[0], base.y, WIDTH, HEIGHT,
                QUOTE_TOP, FramePacketCodec.QUOTE_HEIGHT);

        ByteBuffer yBuffer = planes[0].getBuffer();
        int yBase = yBuffer.position();
        int yRowStride = planes[0].getRowStride();
        int yPixelStride = planes[0].getPixelStride();

        for (int cell = 0; cell < FramePacketCodec.RENDER_CELL_COUNT; cell++) {
            int symbol = symbols[cell] & 0x0F;
            int phaseX = (gray(symbol & 3) + basePhaseX(cell)) & 3;
            int phaseY = (gray((symbol >>> 2) & 3) + basePhaseY(cell)) & 3;
            int[][] pattern = DELTA[phaseX][phaseY];
            int tileX = (cell % FramePacketCodec.GRID_WIDTH) * TILE;
            int tileY = TOP + (cell / FramePacketCodec.GRID_WIDTH) * TILE;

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

    private static void copyPlane(Image.Plane plane, byte[] source, int width, int height)
            throws IOException {
        copyPlaneRegion(plane, source, width, height, 0, height);
    }

    private static void copyPlaneRegion(Image.Plane plane, byte[] source,
                                        int width, int sourceHeight,
                                        int startY, int regionHeight) throws IOException {
        ByteBuffer buffer = plane.getBuffer();
        int base = buffer.position();
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();
        for (int y = startY; y < startY + regionHeight && y < sourceHeight; y++) {
            int sourceRow = y * width;
            int targetRow = base + y * rowStride;
            for (int x = 0; x < width; x++) {
                buffer.put(targetRow + x * pixelStride, source[sourceRow + x]);
            }
        }
    }

    private static void drawQuote(Canvas canvas, String text) {
        String quote = text == null ? "" : text.trim();
        if (quote.isEmpty()) {
            quote = "Nutze jeden Tag, denn das Leben ist nur Jetzt";
        }
        if (quote.length() > 140) {
            quote = quote.substring(0, 140).trim();
        }

        Paint shade = new Paint(Paint.ANTI_ALIAS_FLAG);
        shade.setShader(new LinearGradient(0, QUOTE_TOP, 0, HEIGHT,
                new int[] { 0xA50D1723, 0xF20D1723 },
                null, Shader.TileMode.CLAMP));
        canvas.drawRect(0, QUOTE_TOP, WIDTH, HEIGHT, shade);

        Paint accent = new Paint(Paint.ANTI_ALIAS_FLAG);
        accent.setColor(0xB9D7B98D);
        canvas.drawRoundRect(82, QUOTE_TOP + 22, 88, HEIGHT - 22,
                3, 3, accent);

        TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        paint.setColor(0xFFF7F1E5);
        paint.setTypeface(Typeface.create("serif", Typeface.BOLD));
        paint.setShadowLayer(3.0f, 0.0f, 2.0f, 0xB0000000);

        int availableWidth = WIDTH - 220;
        float textSize = quote.length() > 90 ? 30.0f
                : quote.length() > 58 ? 36.0f : 44.0f;
        StaticLayout layout = buildQuoteLayout(quote, paint, availableWidth, textSize);
        while (layout.getHeight() > QUOTE_HEIGHT - 16 && textSize > 22.0f) {
            textSize -= 2.0f;
            layout = buildQuoteLayout(quote, paint, availableWidth, textSize);
        }

        canvas.save();
        canvas.translate(110, QUOTE_TOP + (QUOTE_HEIGHT - layout.getHeight()) / 2.0f);
        layout.draw(canvas);
        canvas.restore();
    }

    private static StaticLayout buildQuoteLayout(String quote, TextPaint paint,
                                                  int width, float textSize) {
        paint.setTextSize(textSize);
        return StaticLayout.Builder.obtain(quote, 0, quote.length(), paint, width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(false)
                .setLineSpacing(0.0f, 0.95f)
                .setMaxLines(2)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build();
    }

    public static final class YuvBase {
        private final byte[] y;
        private final byte[] remainder;
        private final byte[] u;
        private final byte[] v;

        private YuvBase(byte[] y, byte[] remainder, byte[] u, byte[] v) {
            this.y = y;
            this.remainder = remainder;
            this.u = u;
            this.v = v;
        }
    }

    /**
     * Reconstructs the four phase bits per tile by correlating against the
     * known continuous artwork. Scaling is normalized before sampling.
     */
    public static int[] sample(Bitmap source) {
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
            int[] base = basePixels();
            int[] result = new int[FramePacketCodec.CELL_COUNT];

            for (int cell = 0; cell < result.length; cell++) {
                int tileX = (cell % FramePacketCodec.GRID_WIDTH) * TILE;
                int tileY = TOP + (cell / FramePacketCodec.GRID_WIDTH) * TILE;
                double xCos = 0.0;
                double xSin = 0.0;
                double yCos = 0.0;
                double ySin = 0.0;

                for (int y = 0; y < TILE; y++) {
                    int row = (tileY + y) * WIDTH + tileX;
                    double cy = COS[y];
                    double sy = SIN[y];
                    for (int x = 0; x < TILE; x++) {
                        int index = row + x;
                        int delta = luma(observed[index]) - luma(base[index]);
                        double cx = COS[x];
                        double sx = SIN[x];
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
                int valueX = GRAY_TO_BINARY[phaseX];
                int valueY = GRAY_TO_BINARY[phaseY];
                result[cell] = valueX | (valueY << 2);
            }
            return result;
        } finally {
            if (recycleNormalized) {
                normalized.recycle();
            }
        }
    }

    private static int gray(int binary) {
        return binary ^ (binary >>> 1);
    }

    // Tile-specific fixed phase offsets make even low-entropy inputs render as varied texture.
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
        if (angle < 0) {
            angle += 2.0 * Math.PI;
        }
        int phase = (int) Math.round(angle / (Math.PI / 2.0));
        return phase & 3;
    }

    private static int luma(int colour) {
        return (77 * Color.red(colour) + 150 * Color.green(colour)
                + 29 * Color.blue(colour)) >> 8;
    }

    private static int clamp(int value) {
        return value < 0 ? 0 : (value > 255 ? 255 : value);
    }

    private static int[] basePixels() {
        synchronized (ArtFrameCodec.class) {
            if (cachedBasePixels == null) {
                cachedBase = createBaseArtwork();
                cachedBasePixels = new int[WIDTH * HEIGHT];
                cachedBase.getPixels(cachedBasePixels, 0, WIDTH, 0, 0, WIDTH, HEIGHT);
                cachedBase.recycle();
                cachedBase = null;
            }
            return cachedBasePixels;
        }
    }

    private static Bitmap createBaseArtwork() {
        Bitmap bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);

        paint.setShader(new android.graphics.LinearGradient(
                0, 0, WIDTH, HEIGHT,
                new int[] {
                        0xFF24384E, 0xFF416C77, 0xFF8F8A78, 0xFFBE9275, 0xFFE0C9A0
                },
                new float[] { 0.0f, 0.26f, 0.54f, 0.78f, 1.0f },
                Shader.TileMode.CLAMP));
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

    private static void drawGlow(Canvas canvas, Paint paint, float x, float y,
                                 float radius, int[] colours) {
        paint.setShader(new RadialGradient(x, y, radius, colours, null,
                Shader.TileMode.CLAMP));
        canvas.drawCircle(x, y, radius, paint);
        paint.setShader(null);
    }
}

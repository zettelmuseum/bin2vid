package de.zettelmuseum.bin2vid;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;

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
    }

    private ArtFrameCodec() { }

    public static Bitmap render(int[] symbols) {
        if (symbols == null || symbols.length != FramePacketCodec.CELL_COUNT) {
            throw new IllegalArgumentException("Wrong frame symbol count");
        }

        int[] base = basePixels();
        int[] pixels = Arrays.copyOf(base, base.length);

        for (int cell = 0; cell < symbols.length; cell++) {
            int symbol = symbols[cell] & 0x0F;
            int phaseX = (gray(symbol & 3) + basePhaseX(cell)) & 3;
            int phaseY = (gray((symbol >>> 2) & 3) + basePhaseY(cell)) & 3;
            double cpx = PHASE_COS[phaseX];
            double spx = PHASE_SIN[phaseX];
            double cpy = PHASE_COS[phaseY];
            double spy = PHASE_SIN[phaseY];

            int tileX = (cell % FramePacketCodec.GRID_WIDTH) * TILE;
            int tileY = TOP + (cell / FramePacketCodec.GRID_WIDTH) * TILE;

            for (int y = 0; y < TILE; y++) {
                int row = (tileY + y) * WIDTH + tileX;
                double vertical = COS[y] * cpy - SIN[y] * spy;
                for (int x = 0; x < TILE; x++) {
                    double horizontal = COS[x] * cpx - SIN[x] * spx;
                    int delta = (int) Math.round(AMPLITUDE * (horizontal + vertical));
                    int index = row + x;
                    int colour = base[index];
                    int red = clamp(Color.red(colour) + delta);
                    int green = clamp(Color.green(colour) + delta);
                    int blue = clamp(Color.blue(colour) + delta);
                    pixels[index] = Color.rgb(red, green, blue);
                }
            }
        }

        Bitmap result = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        result.setPixels(pixels, 0, WIDTH, 0, 0, WIDTH, HEIGHT);
        return result;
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

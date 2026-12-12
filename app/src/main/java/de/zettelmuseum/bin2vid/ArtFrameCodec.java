package de.zettelmuseum.bin2vid;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;

import java.util.Arrays;

/** Converts the four-bit cell raster to and from ordinary RGB video frames. */
public final class ArtFrameCodec {
    private static final int[] PALETTE = {
            0xFF18243A, 0xFF304E77, 0xFF2C7886, 0xFF37977E,
            0xFF829A59, 0xFFC09B4D, 0xFFC36D4D, 0xFFA84F65,
            0xFF634B7C, 0xFF41638C, 0xFF6191A4, 0xFF8AB7A1,
            0xFFD3CB99, 0xFFE0A174, 0xFFD77C6C, 0xFFE7E0D0
    };

    private ArtFrameCodec() { }

    public static Bitmap render(int[] symbols) {
        if (symbols == null || symbols.length != FramePacketCodec.CELL_COUNT) {
            throw new IllegalArgumentException("Wrong frame symbol count");
        }

        Bitmap bitmap = Bitmap.createBitmap(
                FramePacketCodec.VIDEO_WIDTH,
                FramePacketCodec.VIDEO_HEIGHT,
                Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        float cellWidth = (float) bitmap.getWidth() / FramePacketCodec.GRID_WIDTH;
        float cellHeight = (float) bitmap.getHeight() / FramePacketCodec.GRID_HEIGHT;

        for (int index = 0; index < symbols.length; index++) {
            int colour = PALETTE[symbols[index] & 0x0F];
            int column = index % FramePacketCodec.GRID_WIDTH;
            int row = index / FramePacketCodec.GRID_WIDTH;
            paint.setColor(colour);
            canvas.drawRect(
                    column * cellWidth,
                    row * cellHeight,
                    (column + 1) * cellWidth + 0.5f,
                    (row + 1) * cellHeight + 0.5f,
                    paint);
        }

        // Very restrained flowing lines make the mosaic read as generative art.
        // The reference strip is calibrated from the same rendered pixels.
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(5.5f);
        paint.setColor(0x18FFFFFF);
        Path path = new Path();
        path.moveTo(-40, 390);
        path.cubicTo(180, 90, 330, 650, 590, 270);
        path.cubicTo(760, 30, 900, 520, 1030, 180);
        canvas.drawPath(path, paint);

        paint.setStrokeWidth(3.0f);
        paint.setColor(0x160D1425);
        Path second = new Path();
        second.moveTo(-30, 150);
        second.cubicTo(260, 440, 470, -80, 740, 330);
        second.cubicTo(850, 500, 930, 360, 1010, 440);
        canvas.drawPath(second, paint);
        return bitmap;
    }

    /**
     * Samples the centre of each cell. The 48-cell reference strip contains
     * three copies of every palette colour and compensates for colour shifts.
     */
    public static int[] sample(Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled()
                || bitmap.getWidth() < FramePacketCodec.GRID_WIDTH * 3
                || bitmap.getHeight() < FramePacketCodec.GRID_HEIGHT * 3) {
            throw new IllegalArgumentException("Video frame is too small");
        }

        int imageWidth = bitmap.getWidth();
        int imageHeight = bitmap.getHeight();
        int[] pixelBuffer = new int[imageWidth * imageHeight];
        bitmap.getPixels(pixelBuffer, 0, imageWidth, 0, 0, imageWidth, imageHeight);

        float[][] palette = new float[16][3];
        int[] counts = new int[16];
        for (int i = 0; i < FramePacketCodec.SYNC_CELLS; i++) {
            int expected = i & 0x0F;
            float[] mean = sampleCell(pixelBuffer, imageWidth, imageHeight,
                    i % FramePacketCodec.GRID_WIDTH, i / FramePacketCodec.GRID_WIDTH);
            for (int c = 0; c < 3; c++) {
                palette[expected][c] += mean[c];
            }
            counts[expected]++;
        }
        for (int colour = 0; colour < 16; colour++) {
            for (int c = 0; c < 3; c++) {
                palette[colour][c] /= Math.max(1, counts[colour]);
            }
        }

        int[] result = new int[FramePacketCodec.CELL_COUNT];
        for (int i = 0; i < FramePacketCodec.CELL_COUNT; i++) {
            if (i < FramePacketCodec.SYNC_CELLS) {
                result[i] = i & 0x0F;
                continue;
            }
            float[] observed = sampleCell(pixelBuffer, imageWidth, imageHeight,
                    i % FramePacketCodec.GRID_WIDTH, i / FramePacketCodec.GRID_WIDTH);
            int nearest = 0;
            double best = Double.MAX_VALUE;
            for (int colour = 0; colour < 16; colour++) {
                double dr = observed[0] - palette[colour][0];
                double dg = observed[1] - palette[colour][1];
                double db = observed[2] - palette[colour][2];
                double distance = dr * dr + dg * dg + db * db;
                if (distance < best) {
                    best = distance;
                    nearest = colour;
                }
            }
            result[i] = nearest;
        }
        return result;
    }

    private static float[] sampleCell(int[] pixels, int imageWidth, int imageHeight,
                                       int column, int row) {
        float[] mean = new float[3];
        float[] positions = { 0.30f, 0.50f, 0.70f };
        for (float py : positions) {
            for (float px : positions) {
                int x = Math.min(imageWidth - 1,
                        Math.max(0, (int) ((column + px) * imageWidth
                                / FramePacketCodec.GRID_WIDTH)));
                int y = Math.min(imageHeight - 1,
                        Math.max(0, (int) ((row + py) * imageHeight
                                / FramePacketCodec.GRID_HEIGHT)));
                int colour = pixels[y * imageWidth + x];
                mean[0] += Color.red(colour);
                mean[1] += Color.green(colour);
                mean[2] += Color.blue(colour);
            }
        }
        for (int c = 0; c < 3; c++) {
            mean[c] /= 9.0f;
        }
        return mean;
    }
}

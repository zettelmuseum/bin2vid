package de.zettelmuseum.bin2vid;

import android.media.Image;
import java.io.IOException;
import java.nio.ByteBuffer;

/** JNI bridge for the per-pixel frame writer. */
final class NativeFrameWriter {
    static {
        System.loadLibrary("bin2vid");
    }

    private NativeFrameWriter() { }

    static void write(Image image, byte[] baseY, byte[] remainder,
                      byte[] baseU, byte[] baseV, int[] symbols) throws IOException {
        Image.Plane[] planes = image.getPlanes();
        if (planes.length < 3) {
            throw new IOException("Der Video-Encoder liefert keine drei YUV-Ebenen.");
        }
        Image.Plane y = planes[0];
        Image.Plane u = planes[1];
        Image.Plane v = planes[2];
        ByteBuffer yBuffer = y.getBuffer();
        ByteBuffer uBuffer = u.getBuffer();
        ByteBuffer vBuffer = v.getBuffer();
        if (!yBuffer.isDirect() || !uBuffer.isDirect() || !vBuffer.isDirect()) {
            throw new IOException("Der Video-Encoder liefert keine direkt adressierbaren YUV-Puffer.");
        }
        nativeWrite(yBuffer, yBuffer.position(), y.getRowStride(), y.getPixelStride(),
                uBuffer, uBuffer.position(), u.getRowStride(), u.getPixelStride(),
                vBuffer, vBuffer.position(), v.getRowStride(), v.getPixelStride(),
                baseY, remainder, baseU, baseV, symbols);
    }

    static void writeRaw(byte[] yuv, byte[] baseY, byte[] baseU,
                         byte[] baseV, int[] symbols) throws IOException {
        nativeWriteRaw(yuv, baseY, baseU, baseV, symbols);
    }

    private static native void nativeWriteRaw(byte[] yuv, byte[] baseY,
                                               byte[] baseU, byte[] baseV,
                                               int[] symbols);

    private static native void nativeWrite(
            ByteBuffer y, int yPosition, int yRowStride, int yPixelStride,
            ByteBuffer u, int uPosition, int uRowStride, int uPixelStride,
            ByteBuffer v, int vPosition, int vRowStride, int vPixelStride,
            byte[] baseY, byte[] remainder, byte[] baseU, byte[] baseV, int[] symbols);
}

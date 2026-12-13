package de.zettelmuseum.bin2vid;

/** JNI bridge for the complete native frame packet codec. */
final class NativeFramePacketCodec {
    static {
        System.loadLibrary("bin2vid");
    }

    private NativeFramePacketCodec() { }

    static int[] encodeFrame(int sequence, int totalFrames,
                             int originalLength, int packedLength,
                             boolean compressed, int fileCrc, byte[] packed,
                             int payloadOffset, int payloadLength,
                             int visualSeed, byte[] quoteUtf8) {
        return nativeEncodeFrame(sequence, totalFrames, originalLength, packedLength,
                compressed, fileCrc, packed, payloadOffset, payloadLength,
                visualSeed, quoteUtf8);
    }

    static byte[] decodePayload(int[] symbols, float[] confidence) {
        return nativeDecodePayload(symbols, confidence);
    }

    private static native int[] nativeEncodeFrame(
            int sequence, int totalFrames, int originalLength, int packedLength,
            boolean compressed, int fileCrc, byte[] packed,
            int payloadOffset, int payloadLength, int visualSeed, byte[] quoteUtf8);

    private static native byte[] nativeDecodePayload(int[] symbols, float[] confidence);
}

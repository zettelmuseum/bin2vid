package de.zettelmuseum.bin2vid;

/** JNI bridge for packet framing's Reed-Solomon codewords. */
final class NativeFramePacketCodec {
    static {
        System.loadLibrary("bin2vid");
    }

    private NativeFramePacketCodec() { }

    static byte[] encodeWords(byte[] payload, int wordsPerFrame) {
        return nativeEncodeWords(payload, wordsPerFrame);
    }

    static byte[] decodeWords(int[] symbols, int wordsPerFrame,
                              int dataStart, int payloadLength) {
        return nativeDecodeWords(symbols, wordsPerFrame, dataStart, payloadLength);
    }

    private static native byte[] nativeEncodeWords(byte[] payload, int wordsPerFrame);
    private static native byte[] nativeDecodeWords(int[] symbols, int wordsPerFrame,
                                                    int dataStart, int payloadLength);
}

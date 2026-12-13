package de.zettelmuseum.bin2vid;

/** JNI entry points for native quote artwork generation. */
final class NativeArtwork {
    static {
        System.loadLibrary("bin2vid");
    }

    private NativeArtwork() { }

    static byte[] prepareBase(String quote, int seed) {
        return nativePrepareBase(quote, seed, fontPath(seed));
    }

    static int[] referencePixels(String quote, int seed) {
        return nativeRenderReference(quote, seed, fontPath(seed));
    }

    static int[] bootstrapPixels() {
        return nativeRenderBootstrap(fontPath(0));
    }

    private static String fontPath(int seed) {
        return (seed & 1) == 0
                ? "/system/fonts/NotoSerif-BoldItalic.ttf"
                : "/system/fonts/Roboto-BoldItalic.ttf";
    }

    private static native byte[] nativePrepareBase(String quote, int seed, String fontPath);
    private static native int[] nativeRenderReference(String quote, int seed, String fontPath);
    private static native int[] nativeRenderBootstrap(String fontPath);
}

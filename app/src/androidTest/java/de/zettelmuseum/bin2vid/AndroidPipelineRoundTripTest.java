package de.zettelmuseum.bin2vid;

import android.content.Context;
import android.content.ContextWrapper;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.test.InstrumentationTestCase;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Random;

/**
 * Exercises the production Android MediaCodec, MediaMuxer, Bitmap, JNI writer/reader,
 * Reed-Solomon, packet assembly and file reconstruction in one real device round trip.
 */
public final class AndroidPipelineRoundTripTest extends InstrumentationTestCase {
    public void testFullCapacityBinaryVideoBinaryRoundTrip() throws Exception {
        Context targetContext = getInstrumentation().getTargetContext();
        final Context testContext = getInstrumentation().getContext();
        Context context = new ContextWrapper(targetContext) {
            @Override public android.content.ContentResolver getContentResolver() {
                return testContext.getContentResolver();
            }
        };
        Uri inputUri = uri("input");
        Uri videoUri = uri("video");
        Uri outputUri = uri("output");

        // Exactly 24 complete v4 frames: 139,152 input bytes over one second at 24 fps.
        byte[] source = new byte[FramePacketCodec.PAYLOAD_BYTES_PER_FRAME
                * FramePacketCodec.FRAME_RATE];
        new Random(0xB2D2026L).nextBytes(source);

        File input = new File(targetContext.getCacheDir(), "roundtrip-input");
        File video = new File(targetContext.getCacheDir(), "roundtrip-video");
        File output = new File(targetContext.getCacheDir(), "roundtrip-output");
        write(input, source);
        if (video.exists()) video.delete();
        if (output.exists()) output.delete();

        VideoPipeline.encode(context, inputUri, videoUri, 
                "Ein vollständiger Android-Roundtrip – jedes Pixel trägt Daten.", null);
        assertTrue("Android MediaCodec produced no MP4", video.isFile() && video.length() > 0);

        VideoPipeline.decode(context, videoUri, outputUri, null);
        assertTrue("Android decoder produced no binary file", output.isFile());
        byte[] recovered = Files.readAllBytes(output.toPath());
        assertEquals("Recovered byte count differs", source.length, recovered.length);
        assertTrue("Recovered binary differs from source", Arrays.equals(source, recovered));

        // The measured rate is based on bytes actually recovered, not nominal capacity.
        MediaExtractor probe = new MediaExtractor();
        try (android.os.ParcelFileDescriptor fd = android.os.ParcelFileDescriptor.open(
                video, android.os.ParcelFileDescriptor.MODE_READ_ONLY)) {
            probe.setDataSource(fd.getFileDescriptor());
            long durationUs = 0;
            for (int i = 0; i < probe.getTrackCount(); i++) {
                MediaFormat format = probe.getTrackFormat(i);
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    durationUs = Math.max(durationUs, format.getLong(MediaFormat.KEY_DURATION));
                }
            }
            assertTrue("MP4 duration is missing", durationUs > 0);
            double recoveredBytesPerSecond = recovered.length * 1000000.0 / durationUs;
            assertTrue("Recovered payload rate is " + recoveredBytesPerSecond + " bytes/s",
                    recoveredBytesPerSecond >= 100000.0);
        } finally {
            probe.release();
        }
    }

    private static Uri uri(String name) {
        return Uri.parse("content://de.zettelmuseum.bin2vid.roundtrip-test/" + name);
    }

    private static void write(File file, byte[] bytes) throws Exception {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
            out.flush();
        }
    }
}

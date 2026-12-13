package de.zettelmuseum.bin2vid;

import android.content.Context;
import android.content.ContextWrapper;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Random;

import static org.junit.Assert.*;

/**
 * Exercises the production FFmpeg, native packet/carrier codec and file
 * reconstruction in one exact Android binary-video-binary round trip.
 * Run this test on an ARM64 Android device; no emulator is required.
 */
@RunWith(AndroidJUnit4.class)
public final class AndroidPipelineRoundTripTest {
    @Test
    public void testFullCapacityBinaryVideoBinaryRoundTrip() throws Exception {
        android.app.Instrumentation instrumentation =
                InstrumentationRegistry.getInstrumentation();
        Context targetContext = instrumentation.getTargetContext();
        final Context testContext = instrumentation.getContext();
        Context context = new ContextWrapper(targetContext) {
            @Override public android.content.ContentResolver getContentResolver() {
                return testContext.getContentResolver();
            }
        };
        Uri inputUri = uri("input");
        Uri videoUri = uri("video");
        Uri outputUri = uri("output");

        // Exactly 60 complete v10 frames: 259,080 theoretical payload bytes in one second.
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
        assertTrue("FFmpeg produced no MP4", video.isFile() && video.length() > 0);

        VideoPipeline.decode(context, videoUri, outputUri, null);
        assertTrue("FFmpeg decoder produced no binary file", output.isFile());
        byte[] recovered = Files.readAllBytes(output.toPath());
        assertEquals("Recovered byte count differs", source.length, recovered.length);
        assertTrue("Recovered binary differs from source", Arrays.equals(source, recovered));

        MediaExtractor probe = new MediaExtractor();
        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(
                video, ParcelFileDescriptor.MODE_READ_ONLY)) {
            probe.setDataSource(fd.getFileDescriptor());
            long durationUs = 0;
            for (int i = 0; i < probe.getTrackCount(); i++) {
                MediaFormat format = probe.getTrackFormat(i);
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    durationUs = Math.max(durationUs, format.getLong(MediaFormat.KEY_DURATION));
                }
            }
            assertTrue("MP4 duration is missing", durationUs > 0);
            boolean checkedVideoTrack = false;
            for (int i = 0; i < probe.getTrackCount(); i++) {
                MediaFormat format = probe.getTrackFormat(i);
                if (format.containsKey(MediaFormat.KEY_MIME)
                        && format.getString(MediaFormat.KEY_MIME).startsWith("video/")) {
                    checkedVideoTrack = true;
                    assertEquals(1280, format.getInteger(MediaFormat.KEY_WIDTH));
                    assertEquals(720, format.getInteger(MediaFormat.KEY_HEIGHT));
                    if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        assertEquals(60, format.getInteger(MediaFormat.KEY_FRAME_RATE));
                    }
                    if (format.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
                        assertEquals(MediaFormat.COLOR_STANDARD_BT709,
                                format.getInteger(MediaFormat.KEY_COLOR_STANDARD));
                    }
                    if (format.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
                        assertEquals(MediaFormat.COLOR_RANGE_LIMITED,
                                format.getInteger(MediaFormat.KEY_COLOR_RANGE));
                    }
                }
            }
            assertTrue("MP4 video track was not found", checkedVideoTrack);
            double recoveredBytesPerSecond = recovered.length * 1000000.0 / durationUs;
            assertTrue("Recovered payload rate is " + recoveredBytesPerSecond + " bytes/s",
                    recoveredBytesPerSecond >= 150000.0);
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

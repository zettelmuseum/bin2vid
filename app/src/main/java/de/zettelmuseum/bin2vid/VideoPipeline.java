package de.zettelmuseum.bin2vid;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.SecureRandom;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/** Native FFmpeg video pipeline for the Bin2Vid frame format. */
public final class VideoPipeline {
    public interface ProgressListener {
        void onProgress(int percent, String message);
    }

    private static final int BIT_RATE = 12_000_000;
    private static final int MAX_INPUT_BYTES = 64 * 1024 * 1024;
    private static final int MAX_PACKED_BYTES = MAX_INPUT_BYTES + 1024 * 1024;

    private VideoPipeline() { }

    public static void encode(Context context, Uri inputUri, Uri outputUri,
                              ProgressListener listener) throws Exception {
        encode(context, inputUri, outputUri, "", listener);
    }

    public static void encode(Context context, Uri inputUri, Uri outputUri,
                              String quote, ProgressListener listener) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        notify(listener, 1, "Binärdatei wird gelesen …");
        byte[] original;
        try (InputStream input = resolver.openInputStream(inputUri)) {
            if (input == null) {
                throw new IOException("Die Eingabedatei kann nicht geöffnet werden.");
            }
            original = readLimited(input, MAX_INPUT_BYTES);
        }

        int fileCrc = crc32(original);
        Packed packed = compressIfUseful(original);
        String normalizedQuote = FramePacketCodec.normalizeQuote(quote);
        int visualSeed = new SecureRandom().nextInt();
        notify(listener, 4, "Einzigartige Zitatgrafik wird vorbereitet …");
        ArtFrameCodec.YuvBase baseYuv =
                ArtFrameCodec.prepareBaseYuv(normalizedQuote, visualSeed);
        int totalFrames = Math.max(1,
                (packed.bytes.length + FramePacketCodec.PAYLOAD_BYTES_PER_FRAME - 1)
                        / FramePacketCodec.PAYLOAD_BYTES_PER_FRAME);

        File temporaryMp4 = File.createTempFile("bin2vid-video-", ".mp4",
                context.getCacheDir());
        final int frameSize = FramePacketCodec.VIDEO_WIDTH
                * FramePacketCodec.VIDEO_HEIGHT * 3 / 2;
        byte[] rawFrame = new byte[frameSize];
        try (FfmpegRunner.Session ffmpeg = FfmpegRunner.startStreaming(
                context, context.getCacheDir(),
                "-hide_banner", "-loglevel", "error", "-nostats", "-y",
                "-f", "rawvideo", "-pixel_format", "yuv420p",
                "-video_size", FramePacketCodec.VIDEO_WIDTH + "x" + FramePacketCodec.VIDEO_HEIGHT,
                "-framerate", String.valueOf(FramePacketCodec.FRAME_RATE),
                "-color_range", "tv", "-colorspace", "bt709",
                "-color_primaries", "bt709", "-color_trc", "bt709",
                "-i", "pipe:0",
                "-map", "0:v:0", "-an", "-c:v", "libx264",
                "-preset", "medium", "-profile:v", "high", "-level:v", "3.2",
                "-b:v", String.valueOf(BIT_RATE), "-minrate", String.valueOf(BIT_RATE),
                "-maxrate", String.valueOf(BIT_RATE), "-bufsize", String.valueOf(BIT_RATE * 2),
                "-x264-params", "nal-hrd=cbr:force-cfr=1",
                "-r", String.valueOf(FramePacketCodec.FRAME_RATE), "-fps_mode", "cfr",
                "-g", String.valueOf(FramePacketCodec.FRAME_RATE * 2),
                "-keyint_min", String.valueOf(FramePacketCodec.FRAME_RATE * 2),
                "-sc_threshold", "0", "-threads", "4",
                "-field_order", "progressive",
                "-color_range", "tv", "-colorspace", "bt709",
                "-color_primaries", "bt709", "-color_trc", "bt709",
                "-pix_fmt", "yuv420p", "-movflags", "+faststart",
                temporaryMp4.getAbsolutePath())) {
            try (OutputStream raw = ffmpeg.stdin()) {
                for (int sequence = 0; sequence < totalFrames; sequence++) {
                    int offset = sequence * FramePacketCodec.PAYLOAD_BYTES_PER_FRAME;
                    int length = Math.min(FramePacketCodec.PAYLOAD_BYTES_PER_FRAME,
                            Math.max(0, packed.bytes.length - offset));
                    int[] symbols = FramePacketCodec.encodeFrame(
                            sequence, totalFrames, original.length, packed.bytes.length,
                            packed.compressed, fileCrc, packed.bytes, offset, length,
                            visualSeed, normalizedQuote);
                    ArtFrameCodec.writeToRaw(symbols, baseYuv, rawFrame);
                    raw.write(rawFrame);
                    int percent = 5 + (int) ((sequence + 1L) * 85L / totalFrames);
                    notify(listener, percent,
                            "Native Frames: " + (sequence + 1) + " / " + totalFrames);
                }
            }
            try { ffmpeg.stdout().close(); } catch (IOException ignored) { }
            FfmpegRunner.Result result = ffmpeg.finish();
            if (!result.isSuccess()) {
                throw new IOException("FFmpeg konnte das MP4 nicht erzeugen: " + result.output);
            }
        } catch (Exception error) {
            //noinspection ResultOfMethodCallIgnored
            temporaryMp4.delete();
            throw error;
        }

        try (InputStream videoInput = new FileInputStream(temporaryMp4);
             OutputStream destination = resolver.openOutputStream(outputUri, "wt")) {
            if (destination == null) {
                throw new IOException("Die MP4-Zieldatei kann nicht geöffnet werden.");
            }
            copy(videoInput, destination);
            destination.flush();
        } finally {
            //noinspection ResultOfMethodCallIgnored
            temporaryMp4.delete();
        }
        notify(listener, 100, "MP4 wurde erstellt.");
    }

    public static void decode(Context context, Uri inputUri, Uri outputUri,
                              ProgressListener listener) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        File temporaryVideo = File.createTempFile("bin2vid-input-", ".mp4",
                context.getCacheDir());
        File packedFile = null;
        File recoveredFile = null;
        RandomAccessStore store = null;
        try {
            notify(listener, 1, "MP4 wird in den privaten Cache kopiert …");
            try (InputStream input = resolver.openInputStream(inputUri);
                 OutputStream output = new FileOutputStream(temporaryVideo)) {
                if (input == null) throw new IOException("Die MP4-Datei kann nicht geöffnet werden.");
                copy(input, output);
            }

            notify(listener, 3, "FFmpeg dekodiert die Videospur …");
            final int frameSize = FramePacketCodec.VIDEO_WIDTH
                    * FramePacketCodec.VIDEO_HEIGHT;
            byte[] grayFrame = new byte[frameSize];
            float[] confidence = new float[
                    FramePacketCodec.CELL_COUNT * FramePacketCodec.SYMBOL_BITS];
            int decodedFrames = 0;
            try (FfmpegRunner.Session ffmpeg = FfmpegRunner.startStreaming(
                    context, context.getCacheDir(),
                    "-hide_banner", "-loglevel", "error", "-nostats", "-i",
                    temporaryVideo.getAbsolutePath(),
                    "-map", "0:v:0",
                    "-vf scale=in_range=tv:out_range=pc:out_color_matrix=bt709",
                    "-fps_mode", "passthrough",
                    "-f", "rawvideo", "-pix_fmt", "gray", "pipe:1")) {
                try { ffmpeg.stdin().close(); } catch (IOException ignored) { }
                InputStream frames = ffmpeg.stdout();
                while (readFrame(frames, grayFrame) >= 0) {
                    decodedFrames++;
                    try {
                        int[] bootstrap = ArtFrameCodec.sampleBootstrapGray(grayFrame);
                        FramePacketCodec.DecodedHeader header =
                                FramePacketCodec.decodeHeader(bootstrap);
                        int[] symbols = ArtFrameCodec.sampleGray(
                                grayFrame, header.quote, header.visualSeed, confidence);
                        FramePacketCodec.DecodedFrame frame =
                                FramePacketCodec.decodeFrame(symbols, confidence);
                        if (store == null) {
                            store = new RandomAccessStore(context, frame);
                        } else {
                            store.verifyMetadata(frame);
                        }
                        if (store.add(frame)) {
                            int percent = 5 + (int) (90L * store.recoveredCount
                                    / store.totalFrames);
                            notify(listener, percent, "Datenblöcke: "
                                    + store.recoveredCount + " / " + store.totalFrames);
                        }
                    } catch (Exception ignored) {
                        // Frames outside the correction budget are skipped.
                    }
                    if (store != null && store.isComplete()) break;
                    if (decodedFrames > 200_000) {
                        throw new IOException("Das Video enthält zu viele Frames.");
                    }
                }
                if (store == null || !store.isComplete()) {
                    FfmpegRunner.Result result = ffmpeg.finish();
                    if (!result.isSuccess()) {
                        throw new IOException("FFmpeg konnte das Video nicht dekodieren: "
                                + result.output);
                    }
                }
            }

            if (store == null || !store.isComplete()) {
                int found = store == null ? 0 : store.recoveredCount;
                int needed = store == null ? 0 : store.totalFrames;
                throw new IOException("Unvollständiges Video: " + found + " von "
                        + needed + " Datenblöcken wiederhergestellt. "
                        + "Möglicherweise wurde das Video beschnitten oder zu stark verändert.");
            }

            notify(listener, 96, "Prüfsumme und Originaldatei werden geprüft …");
            packedFile = store.finishToFile();
            recoveredFile = unpackAndVerify(context, packedFile, store);
            try (InputStream fileInput = new FileInputStream(recoveredFile);
                 OutputStream destination = resolver.openOutputStream(outputUri, "w")) {
                if (destination == null) {
                    throw new IOException("Die Binär-Zieldatei kann nicht geöffnet werden.");
                }
                copy(fileInput, destination);
                destination.flush();
            }
            notify(listener, 100, "Binärdatei erfolgreich wiederhergestellt.");
        } finally {
            if (store != null) store.close();
            if (packedFile != null) {
                //noinspection ResultOfMethodCallIgnored
                packedFile.delete();
            }
            if (recoveredFile != null) {
                //noinspection ResultOfMethodCallIgnored
                recoveredFile.delete();
            }
            //noinspection ResultOfMethodCallIgnored
            temporaryVideo.delete();
        }
    }

    private static int readFrame(InputStream input, byte[] frame) throws IOException {
        int offset = 0;
        while (offset < frame.length) {
            int count = input.read(frame, offset, frame.length - offset);
            if (count < 0) {
                if (offset == 0) return -1;
                throw new IOException("FFmpeg lieferte einen unvollständigen Videoframe.");
            }
            if (count == 0) continue;
            offset += count;
        }
        return offset;
    }

    private static byte[] readLimited(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[32 * 1024];
        int total = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            total += count;
            if (total > limit) {
                throw new IOException("Datei zu groß. In dieser Version sind maximal "
                        + (limit / (1024 * 1024)) + " MiB vorgesehen.");
            }
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    private static Packed compressIfUseful(byte[] original) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (DeflaterOutputStream deflater = new DeflaterOutputStream(
                output, new Deflater(Deflater.BEST_SPEED))) {
            deflater.write(original);
        }
        byte[] compressed = output.toByteArray();
        if (compressed.length + 32 < original.length) {
            return new Packed(compressed, true);
        }
        return new Packed(original, false);
    }

    private static File unpackAndVerify(Context context, File packedFile,
                                        RandomAccessStore store) throws IOException {
        File result = File.createTempFile("bin2vid-restored-", ".bin", context.getCacheDir());
        CRC32 crc = new CRC32();
        long length = 0;

        try (InputStream fileInput = new FileInputStream(packedFile);
             InputStream payloadInput = store.compressed
                     ? new InflaterInputStream(fileInput) : fileInput;
             OutputStream output = new FileOutputStream(result)) {
            byte[] buffer = new byte[32 * 1024];
            int count;
            while ((count = payloadInput.read(buffer)) != -1) {
                length += count;
                if (length > store.originalLength || length > MAX_INPUT_BYTES) {
                    throw new IOException("Die entpackte Datei überschreitet die erwartete Größe.");
                }
                crc.update(buffer, 0, count);
                output.write(buffer, 0, count);
            }
        } catch (IOException error) {
            //noinspection ResultOfMethodCallIgnored
            result.delete();
            throw error;
        }

        if (length != store.originalLength || (int) crc.getValue() != store.fileCrc) {
            //noinspection ResultOfMethodCallIgnored
            result.delete();
            throw new IOException("Die Prüfsumme stimmt nicht. Die Originaldatei wurde nicht ausgegeben.");
        }
        return result;
    }

    private static void copy(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[32 * 1024];
        int count;
        while ((count = input.read(buffer)) != -1) {
            output.write(buffer, 0, count);
        }
    }

    private static int crc32(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data);
        return (int) crc.getValue();
    }

    private static void notify(ProgressListener listener, int percent, String message) {
        if (listener != null) {
            listener.onProgress(Math.max(0, Math.min(100, percent)), message);
        }
    }

    private static final class Packed {
        final byte[] bytes;
        final boolean compressed;

        Packed(byte[] bytes, boolean compressed) {
            this.bytes = bytes;
            this.compressed = compressed;
        }
    }

    private static final class RandomAccessStore {
        final int totalFrames;
        final int originalLength;
        final int packedLength;
        final boolean compressed;
        final int fileCrc;
        final int visualSeed;
        final String quote;
        final int payloadCapacity;
        final int formatVersion;
        final boolean[] received;
        final File file;
        final java.io.RandomAccessFile randomAccess;
        int recoveredCount;

        RandomAccessStore(Context context, FramePacketCodec.DecodedFrame frame)
                throws IOException {
            this.totalFrames = frame.totalFrames;
            this.originalLength = frame.originalLength;
            this.packedLength = frame.packedLength;
            this.compressed = frame.compressed;
            this.fileCrc = frame.fileCrc;
            this.visualSeed = frame.visualSeed;
            this.quote = frame.quote;
            this.payloadCapacity = frame.payloadCapacity;
            this.formatVersion = frame.formatVersion;

            if (originalLength > MAX_INPUT_BYTES || packedLength > MAX_PACKED_BYTES) {
                throw new IOException("Die im Video angegebene Datei ist zu groß.");
            }
            int expectedFrames = Math.max(1,
                    (packedLength + payloadCapacity - 1) / payloadCapacity);
            if (totalFrames != expectedFrames || totalFrames > 200_000) {
                throw new IOException("Ungültige Anzahl von Datenframes.");
            }

            this.received = new boolean[totalFrames];
            this.file = File.createTempFile("bin2vid-packed-", ".tmp",
                    context.getCacheDir());
            this.randomAccess = new java.io.RandomAccessFile(file, "rw");
            this.randomAccess.setLength(packedLength);
        }

        void verifyMetadata(FramePacketCodec.DecodedFrame frame) throws IOException {
            if (frame.totalFrames != totalFrames
                    || frame.originalLength != originalLength
                    || frame.packedLength != packedLength
                    || frame.compressed != compressed
                    || frame.fileCrc != fileCrc
                    || frame.visualSeed != visualSeed
                    || !frame.quote.equals(quote)
                    || frame.payloadCapacity != payloadCapacity
                    || frame.formatVersion != formatVersion) {
                throw new IOException("Die Videoframes gehören nicht zur selben Bin2Vid-Datei.");
            }
        }

        boolean add(FramePacketCodec.DecodedFrame frame) throws IOException {
            verifyMetadata(frame);
            int expectedLength = Math.min(payloadCapacity,
                    Math.max(0, packedLength - frame.sequence * payloadCapacity));
            if (frame.payload.length != expectedLength) {
                throw new IOException("Ungültige Datenblockgröße.");
            }
            if (received[frame.sequence]) {
                return false;
            }
            long offset = (long) frame.sequence * payloadCapacity;
            randomAccess.seek(offset);
            randomAccess.write(frame.payload);
            received[frame.sequence] = true;
            recoveredCount++;
            return true;
        }

        boolean isComplete() {
            return recoveredCount == totalFrames;
        }

        File finishToFile() throws IOException {
            randomAccess.getFD().sync();
            randomAccess.close();
            return file;
        }

        void close() {
            try { randomAccess.close(); } catch (Exception ignored) { }
        }
    }
}

package de.zettelmuseum.bin2vid;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.graphics.Rect;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.security.SecureRandom;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/** Android MediaCodec/MediaMuxer bridge for the Bin2Vid frame format. */
public final class VideoPipeline {
    public interface ProgressListener {
        void onProgress(int percent, String message);
    }

    private static final String MIME = "video/avc";
    private static final int BIT_RATE = 16_000_000;
    private static final int MAX_INPUT_BYTES = 64 * 1024 * 1024;
    private static final int MAX_PACKED_BYTES = MAX_INPUT_BYTES + 1024 * 1024;
    private static final int TIMEOUT_US = 10_000;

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
                "-i", "pipe:0",
                "-an", "-c:v", "libx264", "-preset", "ultrafast",
                "-b:v", String.valueOf(BIT_RATE), "-maxrate", String.valueOf(BIT_RATE),
                "-bufsize", String.valueOf(BIT_RATE * 2),
                "-g", String.valueOf(FramePacketCodec.FRAME_RATE * 2),
                "-keyint_min", String.valueOf(FramePacketCodec.FRAME_RATE),
                "-sc_threshold", "0", "-threads", "4",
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
            int decodedFrames = 0;
            try (FfmpegRunner.Session ffmpeg = FfmpegRunner.startStreaming(
                    context, context.getCacheDir(),
                    "-hide_banner", "-loglevel", "error", "-nostats", "-i",
                    temporaryVideo.getAbsolutePath(),
                    "-map", "0:v:0",
                    "-vf", "scale=" + FramePacketCodec.VIDEO_WIDTH + ":"
                            + FramePacketCodec.VIDEO_HEIGHT + ":flags=lanczos",
                    "-vsync", "0", "-f", "rawvideo", "-pix_fmt", "gray", "pipe:1")) {
                try { ffmpeg.stdin().close(); } catch (IOException ignored) { }
                InputStream frames = ffmpeg.stdout();
                while (readFrame(frames, grayFrame) >= 0) {
                    decodedFrames++;
                    try {
                        int[] bootstrap = ArtFrameCodec.sampleBootstrapGray(grayFrame);
                        FramePacketCodec.DecodedHeader header =
                                FramePacketCodec.decodeHeader(bootstrap);
                        int[] symbols = ArtFrameCodec.sampleGray(
                                grayFrame, header.quote, header.visualSeed);
                        FramePacketCodec.DecodedFrame frame =
                                FramePacketCodec.decodeFrame(symbols);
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

    private static int awaitInputBuffer(MediaCodec encoder, MediaMuxer muxer,
                                        MediaCodec.BufferInfo info, MuxerState state)
            throws IOException {
        long started = System.currentTimeMillis();
        while (true) {
            int index = encoder.dequeueInputBuffer(TIMEOUT_US);
            if (index >= 0) {
                return index;
            }
            drainAvailable(encoder, muxer, info, state);
            if (System.currentTimeMillis() - started > 60_000L) {
                throw new IOException("Zeitüberschreitung beim Video-Encoder.");
            }
        }
    }

    private static void startMuxerIfNeeded(MediaCodec encoder, MediaMuxer muxer,
                                           MuxerState state) throws IOException {
        if (state.started) {
            throw new IOException("Unerwarteter Wechsel des Encoder-Formats.");
        }
        state.trackIndex = muxer.addTrack(encoder.getOutputFormat());
        muxer.start();
        state.started = true;
    }

    private static void drainAvailable(MediaCodec encoder, MediaMuxer muxer,
                                       MediaCodec.BufferInfo info, MuxerState state)
            throws IOException {
        while (true) {
            int result = encoder.dequeueOutputBuffer(info, 0);
            if (result == MediaCodec.INFO_TRY_AGAIN_LATER) {
                break;
            } else if (result == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                startMuxerIfNeeded(encoder, muxer, state);
            } else if (result >= 0) {
                ByteBuffer encoded = encoder.getOutputBuffer(result);
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    info.size = 0;
                }
                if (encoded != null && info.size > 0) {
                    if (!state.started) {
                        throw new IOException("Der Encoder lieferte Daten vor dem MP4-Format.");
                    }
                    encoded.position(info.offset);
                    encoded.limit(info.offset + info.size);
                    muxer.writeSampleData(state.trackIndex, encoded, info);
                }
                encoder.releaseOutputBuffer(result, false);
            }
        }
    }

    private static final class MuxerState {
        boolean started;
        int trackIndex = -1;
    }

    private static Bitmap imageToBitmap(Image image) throws IOException {
        if (image.getFormat() != android.graphics.ImageFormat.YUV_420_888) {
            throw new IOException("Nicht unterstütztes Decoder-Bildformat: " + image.getFormat());
        }
        Image.Plane[] planes = image.getPlanes();
        if (planes.length < 3) {
            throw new IOException("Der Decoder liefert keine drei YUV-Ebenen.");
        }
        Rect crop = image.getCropRect();
        int width = crop.width();
        int height = crop.height();
        if (width <= 0 || height <= 0) {
            throw new IOException("Leeres Decoder-Bild.");
        }

        ByteBuffer yBuffer = planes[0].getBuffer();
        ByteBuffer uBuffer = planes[1].getBuffer();
        ByteBuffer vBuffer = planes[2].getBuffer();
        int yBase = yBuffer.position();
        int uBase = uBuffer.position();
        int vBase = vBuffer.position();
        int[] pixels = new int[width * height];

        for (int y = 0; y < height; y++) {
            int sourceY = crop.top + y;
            for (int x = 0; x < width; x++) {
                int sourceX = crop.left + x;
                int yi = yBase + sourceY * planes[0].getRowStride()
                        + sourceX * planes[0].getPixelStride();
                int ui = uBase + (sourceY / 2) * planes[1].getRowStride()
                        + (sourceX / 2) * planes[1].getPixelStride();
                int vi = vBase + (sourceY / 2) * planes[2].getRowStride()
                        + (sourceX / 2) * planes[2].getPixelStride();
                int yy = yBuffer.get(yi) & 0xFF;
                int uu = uBuffer.get(ui) & 0xFF;
                int vv = vBuffer.get(vi) & 0xFF;

                int c = Math.max(0, yy - 16);
                int d = uu - 128;
                int e = vv - 128;
                int red = clamp((298 * c + 409 * e + 128) >> 8);
                int green = clamp((298 * c - 100 * d - 208 * e + 128) >> 8);
                int blue = clamp((298 * c + 516 * d + 128) >> 8);
                pixels[y * width + x] = 0xFF000000
                        | (red << 16) | (green << 8) | blue;
            }
        }

        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height);
        Arrays.fill(pixels, 0);
        return bitmap;
    }

    private static int clamp(int value) {
        return value < 0 ? 0 : (value > 255 ? 255 : value);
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

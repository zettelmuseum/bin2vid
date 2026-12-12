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
    private static final int BIT_RATE = 6_000_000;
    private static final int MAX_INPUT_BYTES = 64 * 1024 * 1024;
    private static final int MAX_PACKED_BYTES = MAX_INPUT_BYTES + 1024 * 1024;
    private static final int TIMEOUT_US = 10_000;

    private VideoPipeline() { }

    public static void encode(Context context, Uri inputUri, Uri outputUri,
                              ProgressListener listener) throws Exception {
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
        int totalFrames = Math.max(1,
                (packed.bytes.length + FramePacketCodec.PAYLOAD_BYTES_PER_FRAME - 1)
                        / FramePacketCodec.PAYLOAD_BYTES_PER_FRAME);
        notify(listener, 4, packed.compressed
                ? "Datei komprimiert; MP4 wird erzeugt …"
                : "Datei ist bereits kompakt; MP4 wird erzeugt …");

        File temporaryMp4 = File.createTempFile("bin2vid-video-", ".mp4",
                context.getCacheDir());
        MediaCodec encoder = null;
        MediaMuxer muxer = null;
        MuxerState muxerState = new MuxerState();
        try {
            encoder = MediaCodec.createEncoderByType(MIME);
            MediaFormat format = MediaFormat.createVideoFormat(
                    MIME, FramePacketCodec.VIDEO_WIDTH, FramePacketCodec.VIDEO_HEIGHT);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, FramePacketCodec.FRAME_RATE);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();

            muxer = new MediaMuxer(temporaryMp4.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);

            MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
            long inputFrameIndex = 0;

            for (int sequence = 0; sequence < totalFrames; sequence++) {
                int offset = sequence * FramePacketCodec.PAYLOAD_BYTES_PER_FRAME;
                int length = Math.min(FramePacketCodec.PAYLOAD_BYTES_PER_FRAME,
                        Math.max(0, packed.bytes.length - offset));
                int[] symbols = FramePacketCodec.encodeFrame(
                        sequence, totalFrames, original.length, packed.bytes.length,
                        packed.compressed, fileCrc, packed.bytes, offset, length);
                Bitmap bitmap = ArtFrameCodec.render(symbols);

                for (int copy = 0; copy < FramePacketCodec.UNIQUE_FRAME_COPIES; copy++) {
                    int inputIndex = awaitInputBuffer(encoder, muxer, bufferInfo, muxerState);
                    Image image = encoder.getInputImage(inputIndex);
                    if (image == null) {
                        throw new IOException("Der Video-Encoder stellt kein YUV-Eingabebild bereit.");
                    }
                    try {
                        bitmapToYuv(bitmap, image);
                    } finally {
                        image.close();
                    }

                    long pts = inputFrameIndex * 1_000_000L / FramePacketCodec.FRAME_RATE;
                    encoder.queueInputBuffer(inputIndex, 0,
                            FramePacketCodec.VIDEO_WIDTH * FramePacketCodec.VIDEO_HEIGHT * 3 / 2,
                            pts, 0);
                    inputFrameIndex++;

                    drainAvailable(encoder, muxer, bufferInfo, muxerState);
                }

                bitmap.recycle();
                int percent = 5 + (int) ((sequence + 1L) * 90L / totalFrames);
                notify(listener, percent,
                        "MP4-Frames: " + (sequence + 1) + " / " + totalFrames);
            }

            int inputIndex = awaitInputBuffer(encoder, muxer, bufferInfo, muxerState);
            long eosPts = inputFrameIndex * 1_000_000L / FramePacketCodec.FRAME_RATE;
            encoder.queueInputBuffer(inputIndex, 0, 0, eosPts,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);

            boolean outputDone = false;
            while (!outputDone) {
                int result = encoder.dequeueOutputBuffer(bufferInfo, TIMEOUT_US);
                if (result == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    continue;
                } else if (result == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    startMuxerIfNeeded(encoder, muxer, muxerState);
                } else if (result >= 0) {
                    ByteBuffer encoded = encoder.getOutputBuffer(result);
                    if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        bufferInfo.size = 0;
                    }
                    if (encoded != null && bufferInfo.size > 0) {
                        if (!muxerState.started) {
                            throw new IOException("Der Encoder lieferte Daten vor dem MP4-Format.");
                        }
                        encoded.position(bufferInfo.offset);
                        encoded.limit(bufferInfo.offset + bufferInfo.size);
                        muxer.writeSampleData(muxerState.trackIndex, encoded, bufferInfo);
                    }
                    outputDone = (bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    encoder.releaseOutputBuffer(result, false);
                }
            }

            if (!muxerState.started) {
                throw new IOException("Es wurden keine MP4-Videodaten erzeugt.");
            }
            notify(listener, 94, "MP4 wird in den Zielordner kopiert …");
        } catch (Exception error) {
            //noinspection ResultOfMethodCallIgnored
            temporaryMp4.delete();
            throw error;
        } finally {
            if (encoder != null) {
                try { encoder.stop(); } catch (Exception ignored) { }
                encoder.release();
            }
            if (muxer != null) {
                try {
                    if (muxerState.started) {
                        muxer.stop();
                    }
                } catch (Exception ignored) { }
                muxer.release();
            }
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
        ParcelFileDescriptor input = resolver.openFileDescriptor(inputUri, "r");
        if (input == null) {
            throw new IOException("Die MP4-Datei kann nicht geöffnet werden.");
        }

        MediaExtractor extractor = new MediaExtractor();
        MediaCodec decoder = null;
        File packedFile = null;
        File recoveredFile = null;
        RandomAccessStore store = null;

        try {
            extractor.setDataSource(input.getFileDescriptor());
            int videoTrack = -1;
            MediaFormat videoFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat candidate = extractor.getTrackFormat(i);
                String mime = candidate.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    videoTrack = i;
                    videoFormat = candidate;
                    break;
                }
            }
            if (videoTrack < 0 || videoFormat == null) {
                throw new IOException("Die Datei enthält keine Videospur.");
            }

            extractor.selectTrack(videoTrack);
            String mime = videoFormat.getString(MediaFormat.KEY_MIME);
            decoder = MediaCodec.createDecoderByType(mime);
            videoFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            decoder.configure(videoFormat, null, null, 0);
            decoder.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;
            int decodedFrames = 0;
            int recoveredFrames = 0;

            notify(listener, 2, "MP4 wird analysiert …");

            while (!outputDone) {
                if (!inputDone) {
                    int inputIndex = decoder.dequeueInputBuffer(TIMEOUT_US);
                    if (inputIndex >= 0) {
                        ByteBuffer inputBuffer = decoder.getInputBuffer(inputIndex);
                        if (inputBuffer == null) {
                            throw new IOException("Decoder-Eingabepuffer ist nicht verfügbar.");
                        }
                        inputBuffer.clear();
                        int sampleSize = extractor.readSampleData(inputBuffer, 0);
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inputIndex, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            long sampleTime = extractor.getSampleTime();
                            int flags = extractor.getSampleFlags();
                            decoder.queueInputBuffer(inputIndex, 0, sampleSize,
                                    sampleTime, flags);
                            extractor.advance();
                        }
                    }
                }

                int outputIndex = decoder.dequeueOutputBuffer(info, TIMEOUT_US);
                if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER
                        || outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
                        || outputIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                    continue;
                }
                if (outputIndex >= 0) {
                    if (info.size > 0) {
                        Image image = decoder.getOutputImage(outputIndex);
                        if (image != null) {
                            Bitmap bitmap = null;
                            try {
                                bitmap = imageToBitmap(image);
                                int[] symbols = ArtFrameCodec.sample(bitmap);
                                FramePacketCodec.DecodedFrame frame =
                                        FramePacketCodec.decodeFrame(symbols);
                                if (store == null) {
                                    store = new RandomAccessStore(context, frame);
                                } else {
                                    store.verifyMetadata(frame);
                                }
                                if (store.add(frame)) {
                                    recoveredFrames++;
                                    int percent = 5 + (int) (90L * recoveredFrames
                                            / store.totalFrames);
                                    notify(listener, percent,
                                            "Datenblöcke: " + recoveredFrames + " / "
                                                    + store.totalFrames);
                                }
                            } catch (Exception ignored) {
                                // A frame that exceeds the correction budget is skipped.
                                // Its duplicate or a later intact frame may still recover it.
                            } finally {
                                if (bitmap != null) {
                                    bitmap.recycle();
                                }
                                image.close();
                            }
                        }
                    }
                    decodedFrames++;
                    outputDone = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    decoder.releaseOutputBuffer(outputIndex, false);
                    if (store != null && store.isComplete()) {
                        outputDone = true;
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
            if (decoder != null) {
                try { decoder.stop(); } catch (Exception ignored) { }
                decoder.release();
            }
            extractor.release();
            input.close();
            if (store != null) {
                store.close();
            }
            if (packedFile != null) {
                //noinspection ResultOfMethodCallIgnored
                packedFile.delete();
            }
            if (recoveredFile != null) {
                //noinspection ResultOfMethodCallIgnored
                recoveredFile.delete();
            }
        }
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

    private static void bitmapToYuv(Bitmap bitmap, Image image) throws IOException {
        if (image.getFormat() != android.graphics.ImageFormat.YUV_420_888) {
            throw new IOException("Nicht unterstütztes Encoder-Bildformat: " + image.getFormat());
        }
        int width = image.getWidth();
        int height = image.getHeight();
        if ((width & 1) != 0 || (height & 1) != 0) {
            throw new IOException("Der Encoder verlangt gerade Bildabmessungen.");
        }

        Image.Plane[] planes = image.getPlanes();
        if (planes.length < 3) {
            throw new IOException("Der Encoder liefert keine drei YUV-Ebenen.");
        }
        int sourceWidth = bitmap.getWidth();
        int sourceHeight = bitmap.getHeight();
        int[] sourcePixels = new int[sourceWidth * sourceHeight];
        bitmap.getPixels(sourcePixels, 0, sourceWidth, 0, 0, sourceWidth, sourceHeight);

        for (int y = 0; y < height; y++) {
            int sourceY = Math.min(bitmap.getHeight() - 1,
                    y * bitmap.getHeight() / height);
            for (int x = 0; x < width; x++) {
                int sourceX = Math.min(bitmap.getWidth() - 1,
                        x * bitmap.getWidth() / width);
                int pixel = sourcePixels[sourceY * sourceWidth + sourceX];
                int red = (pixel >> 16) & 0xFF;
                int green = (pixel >> 8) & 0xFF;
                int blue = pixel & 0xFF;
                int yy = clamp(((66 * red + 129 * green + 25 * blue + 128) >> 8) + 16);
                putPlane(planes[0], x, y, yy);
            }
        }

        for (int y = 0; y < height; y += 2) {
            for (int x = 0; x < width; x += 2) {
                int sumU = 0;
                int sumV = 0;
                for (int dy = 0; dy < 2; dy++) {
                    for (int dx = 0; dx < 2; dx++) {
                        int sx = Math.min(bitmap.getWidth() - 1,
                                (x + dx) * bitmap.getWidth() / width);
                        int sy = Math.min(bitmap.getHeight() - 1,
                                (y + dy) * bitmap.getHeight() / height);
                        int pixel = sourcePixels[sy * sourceWidth + sx];
                        int red = (pixel >> 16) & 0xFF;
                        int green = (pixel >> 8) & 0xFF;
                        int blue = pixel & 0xFF;
                        sumU += clamp(((-38 * red - 74 * green + 112 * blue + 128)
                                >> 8) + 128);
                        sumV += clamp(((112 * red - 94 * green - 18 * blue + 128)
                                >> 8) + 128);
                    }
                }
                putPlane(planes[1], x / 2, y / 2, (sumU + 2) / 4);
                putPlane(planes[2], x / 2, y / 2, (sumV + 2) / 4);
            }
        }
    }

    private static void putPlane(Image.Plane plane, int x, int y, int value) {
        ByteBuffer buffer = plane.getBuffer();
        int index = buffer.position() + y * plane.getRowStride()
                + x * plane.getPixelStride();
        buffer.put(index, (byte) value);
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

            if (originalLength > MAX_INPUT_BYTES || packedLength > MAX_PACKED_BYTES) {
                throw new IOException("Die im Video angegebene Datei ist zu groß.");
            }
            int expectedFrames = Math.max(1,
                    (packedLength + FramePacketCodec.PAYLOAD_BYTES_PER_FRAME - 1)
                            / FramePacketCodec.PAYLOAD_BYTES_PER_FRAME);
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
                    || frame.fileCrc != fileCrc) {
                throw new IOException("Die Videoframes gehören nicht zur selben Bin2Vid-Datei.");
            }
        }

        boolean add(FramePacketCodec.DecodedFrame frame) throws IOException {
            verifyMetadata(frame);
            int expectedLength = Math.min(FramePacketCodec.PAYLOAD_BYTES_PER_FRAME,
                    Math.max(0, packedLength - frame.sequence
                            * FramePacketCodec.PAYLOAD_BYTES_PER_FRAME));
            if (frame.payload.length != expectedLength) {
                throw new IOException("Ungültige Datenblockgröße.");
            }
            if (received[frame.sequence]) {
                return false;
            }
            long offset = (long) frame.sequence * FramePacketCodec.PAYLOAD_BYTES_PER_FRAME;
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

package de.zettelmuseum.bin2vid;

import com.google.zxing.common.reedsolomon.GenericGF;
import com.google.zxing.common.reedsolomon.ReedSolomonDecoder;
import com.google.zxing.common.reedsolomon.ReedSolomonEncoder;
import com.google.zxing.common.reedsolomon.ReedSolomonException;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.zip.CRC32;

/**
 * The on-frame packet format. It is intentionally independent of Android so
 * that the most important parts can be tested on the JVM.
 */
public final class FramePacketCodec {
    public static final int GRID_WIDTH = 48;
    public static final int GRID_HEIGHT = 27;
    public static final int CELL_COUNT = GRID_WIDTH * GRID_HEIGHT;
    public static final int SYNC_CELLS = GRID_WIDTH;
    public static final int HEADER_BYTES = 36;
    public static final int HEADER_SYMBOLS = HEADER_BYTES * 2;
    public static final int DATA_BYTES_PER_WORD = 223;
    public static final int PARITY_BYTES = 32;
    public static final int CODEWORD_BYTES = DATA_BYTES_PER_WORD + PARITY_BYTES;
    public static final int CODEWORD_SYMBOLS = CODEWORD_BYTES * 2;
    public static final int WORDS_PER_FRAME = 2;
    public static final int PAYLOAD_BYTES_PER_FRAME = DATA_BYTES_PER_WORD * WORDS_PER_FRAME;
    public static final int CODE_START = SYNC_CELLS + HEADER_SYMBOLS;
    public static final int UNIQUE_FRAME_COPIES = 2;
    public static final int VIDEO_WIDTH = 960;
    public static final int VIDEO_HEIGHT = 540;
    public static final int FRAME_RATE = 24;
    public static final int FLAG_COMPRESSED = 1;

    private static final byte[] MAGIC = new byte[] { 'B', '2', 'V', '1' };
    private static final GenericGF FIELD = GenericGF.QR_CODE_FIELD_256;

    private FramePacketCodec() { }

    public static int[] encodeFrame(
            int sequence,
            int totalFrames,
            int originalLength,
            int packedLength,
            boolean compressed,
            int fileCrc,
            byte[] packed,
            int payloadOffset,
            int payloadLength) {

        if (sequence < 0 || totalFrames < 1 || sequence >= totalFrames) {
            throw new IllegalArgumentException("Invalid frame sequence");
        }
        if (payloadLength < 0 || payloadLength > PAYLOAD_BYTES_PER_FRAME) {
            throw new IllegalArgumentException("Invalid frame payload length");
        }
        if (payloadOffset < 0 || payloadOffset + payloadLength > packed.length) {
            throw new IllegalArgumentException("Payload range is outside the input");
        }

        byte[] chunk = new byte[payloadLength];
        System.arraycopy(packed, payloadOffset, chunk, 0, payloadLength);

        byte[] header = new byte[HEADER_BYTES];
        System.arraycopy(MAGIC, 0, header, 0, MAGIC.length);
        header[4] = 1;
        header[5] = (byte) (compressed ? FLAG_COMPRESSED : 0);
        putInt(header, 6, sequence);
        putInt(header, 10, totalFrames);
        putInt(header, 14, originalLength);
        putInt(header, 18, packedLength);
        putInt(header, 22, fileCrc);
        putInt(header, 26, crc32(chunk));
        putInt(header, 30, crc32(header, 0, 30));
        putShort(header, 34, payloadLength);

        int[] symbols = new int[CELL_COUNT];
        for (int i = 0; i < CELL_COUNT; i++) {
            symbols[i] = (i * 13 + (i / GRID_WIDTH) * 7 + sequence * 3) & 0x0F;
        }

        // A 16-colour reference strip, repeated three times, calibrates every frame.
        for (int i = 0; i < SYNC_CELLS; i++) {
            symbols[i] = i & 0x0F;
        }

        int[] headerNibbles = bytesToNibbles(header);
        System.arraycopy(headerNibbles, 0, symbols, SYNC_CELLS, headerNibbles.length);

        ReedSolomonEncoder encoder = new ReedSolomonEncoder(FIELD);
        int[][] words = new int[WORDS_PER_FRAME][CODEWORD_BYTES];

        for (int word = 0; word < WORDS_PER_FRAME; word++) {
            int[] codeword = new int[CODEWORD_BYTES];
            int start = word * DATA_BYTES_PER_WORD;
            for (int i = 0; i < DATA_BYTES_PER_WORD; i++) {
                int source = start + i;
                codeword[i] = source < chunk.length ? chunk[source] & 0xFF : 0;
            }
            encoder.encode(codeword, PARITY_BYTES);
            words[word] = codeword;
        }

        int[] nibbles0 = bytesToNibbles(toBytes(words[0]));
        int[] nibbles1 = bytesToNibbles(toBytes(words[1]));
        for (int i = 0; i < CODEWORD_SYMBOLS; i++) {
            int position = CODE_START + i * WORDS_PER_FRAME;
            symbols[position] = nibbles0[i];
            symbols[position + 1] = nibbles1[i];
        }
        return symbols;
    }

    public static DecodedFrame decodeFrame(int[] symbols) throws ReedSolomonException {
        if (symbols == null || symbols.length != CELL_COUNT) {
            throw new IllegalArgumentException("Wrong frame symbol count");
        }

        byte[] header = nibblesToBytes(symbols, SYNC_CELLS, HEADER_BYTES);
        for (int i = 0; i < MAGIC.length; i++) {
            if (header[i] != MAGIC[i]) {
                throw new IllegalArgumentException("Bin2Vid marker not found");
            }
        }
        if ((header[4] & 0xFF) != 1) {
            throw new IllegalArgumentException("Unsupported Bin2Vid frame version");
        }
        int expectedHeaderCrc = getInt(header, 30);
        if (expectedHeaderCrc != crc32(header, 0, 30)) {
            throw new IllegalArgumentException("Frame header checksum failed");
        }

        int flags = header[5] & 0xFF;
        int sequence = getInt(header, 6);
        int totalFrames = getInt(header, 10);
        int originalLength = getInt(header, 14);
        int packedLength = getInt(header, 18);
        int fileCrc = getInt(header, 22);
        int chunkCrc = getInt(header, 26);
        int payloadLength = getUnsignedShort(header, 34);

        if (sequence < 0 || totalFrames < 1 || sequence >= totalFrames
                || originalLength < 0 || packedLength < 0
                || payloadLength > PAYLOAD_BYTES_PER_FRAME) {
            throw new IllegalArgumentException("Invalid frame metadata");
        }

        byte[] chunk = new byte[PAYLOAD_BYTES_PER_FRAME];
        ReedSolomonDecoder decoder = new ReedSolomonDecoder(FIELD);

        for (int word = 0; word < WORDS_PER_FRAME; word++) {
            int[] wordNibbles = new int[CODEWORD_SYMBOLS];
            for (int i = 0; i < CODEWORD_SYMBOLS; i++) {
                wordNibbles[i] = symbols[CODE_START + i * WORDS_PER_FRAME + word] & 0x0F;
            }
            byte[] wordBytes = nibblesToBytes(wordNibbles);
            int[] received = new int[CODEWORD_BYTES];
            for (int i = 0; i < CODEWORD_BYTES; i++) {
                received[i] = wordBytes[i] & 0xFF;
            }
            decoder.decode(received, PARITY_BYTES);
            for (int i = 0; i < DATA_BYTES_PER_WORD; i++) {
                chunk[word * DATA_BYTES_PER_WORD + i] = (byte) received[i];
            }
        }

        byte[] payload = Arrays.copyOf(chunk, payloadLength);
        if (crc32(payload) != chunkCrc) {
            throw new IllegalArgumentException("Frame payload checksum failed");
        }

        return new DecodedFrame(sequence, totalFrames, originalLength, packedLength,
                (flags & FLAG_COMPRESSED) != 0, fileCrc, payload);
    }

    public static int codewordCellPosition(int word, int nibbleIndex) {
        if (word < 0 || word >= WORDS_PER_FRAME
                || nibbleIndex < 0 || nibbleIndex >= CODEWORD_SYMBOLS) {
            throw new IllegalArgumentException("Codeword position out of range");
        }
        return CODE_START + nibbleIndex * WORDS_PER_FRAME + word;
    }

    private static int[] bytesToNibbles(byte[] bytes) {
        int[] result = new int[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            result[i * 2] = (bytes[i] >>> 4) & 0x0F;
            result[i * 2 + 1] = bytes[i] & 0x0F;
        }
        return result;
    }

    private static byte[] nibblesToBytes(int[] symbols, int offset, int byteLength) {
        byte[] result = new byte[byteLength];
        for (int i = 0; i < byteLength; i++) {
            int high = symbols[offset + i * 2] & 0x0F;
            int low = symbols[offset + i * 2 + 1] & 0x0F;
            result[i] = (byte) ((high << 4) | low);
        }
        return result;
    }

    private static byte[] nibblesToBytes(int[] nibbles) {
        return nibblesToBytes(nibbles, 0, nibbles.length / 2);
    }

    private static byte[] toBytes(int[] values) {
        byte[] result = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            result[i] = (byte) values[i];
        }
        return result;
    }

    private static void putInt(byte[] target, int offset, int value) {
        ByteBuffer.wrap(target).order(ByteOrder.BIG_ENDIAN).putInt(offset, value);
    }

    private static int getInt(byte[] source, int offset) {
        return ByteBuffer.wrap(source).order(ByteOrder.BIG_ENDIAN).getInt(offset);
    }

    private static void putShort(byte[] target, int offset, int value) {
        ByteBuffer.wrap(target).order(ByteOrder.BIG_ENDIAN).putShort(offset, (short) value);
    }

    private static int getUnsignedShort(byte[] source, int offset) {
        return ByteBuffer.wrap(source).order(ByteOrder.BIG_ENDIAN).getShort(offset) & 0xFFFF;
    }

    public static int crc32(byte[] data) {
        return crc32(data, 0, data.length);
    }

    private static int crc32(byte[] data, int offset, int length) {
        CRC32 crc = new CRC32();
        crc.update(data, offset, length);
        return (int) crc.getValue();
    }

    public static final class DecodedFrame {
        public final int sequence;
        public final int totalFrames;
        public final int originalLength;
        public final int packedLength;
        public final boolean compressed;
        public final int fileCrc;
        public final byte[] payload;

        DecodedFrame(int sequence, int totalFrames, int originalLength, int packedLength,
                     boolean compressed, int fileCrc, byte[] payload) {
            this.sequence = sequence;
            this.totalFrames = totalFrames;
            this.originalLength = originalLength;
            this.packedLength = packedLength;
            this.compressed = compressed;
            this.fileCrc = fileCrc;
            this.payload = payload;
        }
    }
}

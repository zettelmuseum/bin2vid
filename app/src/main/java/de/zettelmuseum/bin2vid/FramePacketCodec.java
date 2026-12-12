package de.zettelmuseum.bin2vid;

import com.google.zxing.common.reedsolomon.GenericGF;
import com.google.zxing.common.reedsolomon.ReedSolomonDecoder;
import com.google.zxing.common.reedsolomon.ReedSolomonEncoder;
import com.google.zxing.common.reedsolomon.ReedSolomonException;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.zip.CRC32;

/** Bit-level packet framing and Reed-Solomon error correction. */
public final class FramePacketCodec {
    public static final int GRID_WIDTH = 128;
    public static final int GRID_HEIGHT = 72;
    public static final int CELL_COUNT = GRID_WIDTH * GRID_HEIGHT;

    // Each 15x15 image patch carries a four-bit phase symbol.
    public static final int HEADER_BYTES = 36;
    public static final int HEADER_SYMBOLS = HEADER_BYTES * 2;
    public static final int HEADER_REPETITIONS = 3;
    public static final int PILOT_CELLS = 64;
    public static final int DATA_START = PILOT_CELLS
            + HEADER_SYMBOLS * HEADER_REPETITIONS;

    public static final int DATA_BYTES_PER_WORD = 223;
    public static final int PARITY_BYTES = 32;
    public static final int CODEWORD_BYTES = DATA_BYTES_PER_WORD + PARITY_BYTES;
    public static final int WORDS_PER_FRAME = 15;
    public static final int LEGACY_WORDS_PER_FRAME = 17;
    public static final int CODEWORD_SYMBOLS = CODEWORD_BYTES * 2;
    public static final int PAYLOAD_BYTES_PER_FRAME = DATA_BYTES_PER_WORD * WORDS_PER_FRAME;
    public static final int LEGACY_PAYLOAD_BYTES_PER_FRAME =
            DATA_BYTES_PER_WORD * LEGACY_WORDS_PER_FRAME;
    public static final int UNIQUE_FRAME_COPIES = 1;

    public static final int VIDEO_WIDTH = 1920;
    public static final int VIDEO_HEIGHT = 1080;
    public static final int FRAME_RATE = 24;
    public static final int TILE_SIZE = 15;
    public static final int GRID_TOP = 0;
    public static final int DATA_GRID_HEIGHT = 64;
    public static final int RENDER_CELL_COUNT = GRID_WIDTH * DATA_GRID_HEIGHT;
    public static final int QUOTE_HEIGHT = VIDEO_HEIGHT - DATA_GRID_HEIGHT * TILE_SIZE;

    private static final byte[] MAGIC = new byte[] { 'B', '2', 'V', '2' };
    private static final GenericGF FIELD = GenericGF.QR_CODE_FIELD_256;

    static {
        int needed = DATA_START + WORDS_PER_FRAME * CODEWORD_SYMBOLS;
        if (needed > RENDER_CELL_COUNT) {
            throw new ExceptionInInitializerError("Frame layout exceeds the tile grid");
        }
    }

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
        header[4] = 3;
        header[5] = (byte) (compressed ? 1 : 0);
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
            symbols[i] = pilotSymbol(i + sequence * 17);
        }

        int[] headerNibbles = bytesToNibbles(header);
        for (int copy = 0; copy < HEADER_REPETITIONS; copy++) {
            System.arraycopy(headerNibbles, 0, symbols,
                    PILOT_CELLS + copy * HEADER_SYMBOLS, HEADER_SYMBOLS);
        }

        ReedSolomonEncoder encoder = new ReedSolomonEncoder(FIELD);
        int[][] encodedWords = new int[WORDS_PER_FRAME][CODEWORD_BYTES];

        for (int word = 0; word < WORDS_PER_FRAME; word++) {
            int[] codeword = new int[CODEWORD_BYTES];
            int start = word * DATA_BYTES_PER_WORD;
            for (int i = 0; i < DATA_BYTES_PER_WORD; i++) {
                int source = start + i;
                codeword[i] = source < chunk.length ? chunk[source] & 0xFF : 0;
            }
            encoder.encode(codeword, PARITY_BYTES);
            encodedWords[word] = codeword;
        }

        // Interleave symbols from all codewords to distribute spatial damage.
        for (int nibble = 0; nibble < CODEWORD_SYMBOLS; nibble++) {
            int[] wordNibbles = new int[WORDS_PER_FRAME];
            for (int word = 0; word < WORDS_PER_FRAME; word++) {
                int value = encodedWords[word][nibble / 2];
                wordNibbles[word] = ((nibble & 1) == 0)
                        ? ((value >>> 4) & 0x0F) : (value & 0x0F);
            }
            for (int word = 0; word < WORDS_PER_FRAME; word++) {
                symbols[DATA_START + nibble * WORDS_PER_FRAME + word] = wordNibbles[word];
            }
        }
        return symbols;
    }

    public static DecodedFrame decodeFrame(int[] symbols) throws ReedSolomonException {
        if (symbols == null || symbols.length != CELL_COUNT) {
            throw new IllegalArgumentException("Wrong frame symbol count");
        }

        byte[] header = new byte[HEADER_BYTES];
        for (int nibble = 0; nibble < HEADER_SYMBOLS; nibble++) {
            int majority = 0;
            for (int bit = 0; bit < 4; bit++) {
                int ones = 0;
                for (int copy = 0; copy < HEADER_REPETITIONS; copy++) {
                    ones += (symbols[PILOT_CELLS + copy * HEADER_SYMBOLS + nibble] >>> bit) & 1;
                }
                if (ones >= 2) {
                    majority |= (1 << bit);
                }
            }
            int byteIndex = nibble / 2;
            if ((nibble & 1) == 0) {
                header[byteIndex] = (byte) ((majority & 0x0F) << 4);
            } else {
                header[byteIndex] |= (byte) (majority & 0x0F);
            }
        }

        for (int i = 0; i < MAGIC.length; i++) {
            if (header[i] != MAGIC[i]) {
                throw new IllegalArgumentException("Bin2Vid marker not found");
            }
        }
        int version = header[4] & 0xFF;
        if (version != 2 && version != 3) {
            throw new IllegalArgumentException("Unsupported Bin2Vid frame version");
        }
        if (getInt(header, 30) != crc32(header, 0, 30)) {
            throw new IllegalArgumentException("Frame header checksum failed");
        }

        int wordsPerFrame = version == 2 ? LEGACY_WORDS_PER_FRAME : WORDS_PER_FRAME;
        int payloadCapacity = DATA_BYTES_PER_WORD * wordsPerFrame;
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
                || payloadLength > payloadCapacity) {
            throw new IllegalArgumentException("Invalid frame metadata");
        }

        int[][] receivedWords = new int[wordsPerFrame][CODEWORD_BYTES];
        for (int nibble = 0; nibble < CODEWORD_SYMBOLS; nibble++) {
            for (int word = 0; word < wordsPerFrame; word++) {
                int value = symbols[DATA_START + nibble * wordsPerFrame + word] & 0x0F;
                int byteIndex = nibble / 2;
                if ((nibble & 1) == 0) {
                    receivedWords[word][byteIndex] = value << 4;
                } else {
                    receivedWords[word][byteIndex] |= value;
                }
            }
        }

        ReedSolomonDecoder decoder = new ReedSolomonDecoder(FIELD);
        byte[] chunk = new byte[payloadCapacity];
        for (int word = 0; word < wordsPerFrame; word++) {
            decoder.decode(receivedWords[word], PARITY_BYTES);
            for (int i = 0; i < DATA_BYTES_PER_WORD; i++) {
                chunk[word * DATA_BYTES_PER_WORD + i] = (byte) receivedWords[word][i];
            }
        }

        byte[] payload = Arrays.copyOf(chunk, payloadLength);
        if (crc32(payload) != chunkCrc) {
            throw new IllegalArgumentException("Frame payload checksum failed");
        }

        return new DecodedFrame(sequence, totalFrames, originalLength, packedLength,
                (flags & 1) != 0, fileCrc, payload, payloadCapacity, version);
    }

    public static int codewordCellPosition(int word, int nibbleIndex) {
        if (word < 0 || word >= WORDS_PER_FRAME
                || nibbleIndex < 0 || nibbleIndex >= CODEWORD_SYMBOLS) {
            throw new IllegalArgumentException("Codeword position out of range");
        }
        return DATA_START + nibbleIndex * WORDS_PER_FRAME + word;
    }

    public static int pilotSymbol(int index) {
        int value = index * 1103515245 + 12345;
        return (value >>> 28) & 0x0F;
    }

    private static int[] bytesToNibbles(byte[] bytes) {
        int[] result = new int[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            result[i * 2] = (bytes[i] >>> 4) & 0x0F;
            result[i * 2 + 1] = bytes[i] & 0x0F;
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
        public final int payloadCapacity;
        public final int formatVersion;

        DecodedFrame(int sequence, int totalFrames, int originalLength, int packedLength,
                     boolean compressed, int fileCrc, byte[] payload,
                     int payloadCapacity, int formatVersion) {
            this.sequence = sequence;
            this.totalFrames = totalFrames;
            this.originalLength = originalLength;
            this.packedLength = packedLength;
            this.compressed = compressed;
            this.fileCrc = fileCrc;
            this.payload = payload;
            this.payloadCapacity = payloadCapacity;
            this.formatVersion = formatVersion;
        }
    }
}

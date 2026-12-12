package de.zettelmuseum.bin2vid;

import com.google.zxing.common.reedsolomon.GenericGF;
import com.google.zxing.common.reedsolomon.ReedSolomonDecoder;
import com.google.zxing.common.reedsolomon.ReedSolomonEncoder;
import com.google.zxing.common.reedsolomon.ReedSolomonException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32;

public final class FramePacketCodec {
    public static final int GRID_WIDTH = 160;
    public static final int GRID_HEIGHT = 90;
    public static final int CELL_COUNT = GRID_WIDTH * GRID_HEIGHT;
    public static final int HEADER_BYTES = 113;
    public static final int LEGACY_HEADER_BYTES = 36;
    public static final int HEADER_SYMBOLS = HEADER_BYTES * 2;
    public static final int LEGACY_HEADER_SYMBOLS = LEGACY_HEADER_BYTES * 2;
    public static final int HEADER_REPETITIONS = 3;
    public static final int PILOT_CELLS = 64;
    public static final int LEGACY_DATA_START =
            PILOT_CELLS + LEGACY_HEADER_SYMBOLS * HEADER_REPETITIONS;
    public static final int DATA_START =
            PILOT_CELLS + HEADER_SYMBOLS * HEADER_REPETITIONS;
    public static final int DATA_BYTES_PER_WORD = 223;
    public static final int PARITY_BYTES = 32;
    public static final int CODEWORD_BYTES = DATA_BYTES_PER_WORD + PARITY_BYTES;
    public static final int WORDS_PER_FRAME = 26;
    public static final int V3_WORDS_PER_FRAME = 15;
    public static final int V2_WORDS_PER_FRAME = 17;
    public static final int CODEWORD_SYMBOLS = CODEWORD_BYTES * 2;
    public static final int PAYLOAD_BYTES_PER_FRAME = DATA_BYTES_PER_WORD * WORDS_PER_FRAME;
    public static final int V3_PAYLOAD_BYTES_PER_FRAME =
            DATA_BYTES_PER_WORD * V3_WORDS_PER_FRAME;
    public static final int V2_PAYLOAD_BYTES_PER_FRAME =
            DATA_BYTES_PER_WORD * V2_WORDS_PER_FRAME;
    public static final int UNIQUE_FRAME_COPIES = 1;
    public static final int VIDEO_WIDTH = 1920;
    public static final int VIDEO_HEIGHT = 1080;
    public static final int FRAME_RATE = 24;
    public static final int TILE_SIZE = 12;
    public static final int GRID_TOP = 0;
    public static final int MAX_QUOTE_BYTES = 72;
    public static final int BOOTSTRAP_CELLS = DATA_START;

    private static final byte[] MAGIC = new byte[] { 'B', '2', 'V', '2' };
    private static final GenericGF FIELD = GenericGF.QR_CODE_FIELD_256;

    static {
        if (DATA_START + WORDS_PER_FRAME * CODEWORD_SYMBOLS > CELL_COUNT) {
            throw new ExceptionInInitializerError("Frame layout exceeds the tile grid");
        }
    }

    private FramePacketCodec() { }

    public static String normalizeQuote(String quote) {
        String value = quote == null ? "" : quote.trim();
        if (value.isEmpty()) value = "Nutze jeden Tag, denn das Leben ist nur Jetzt";
        StringBuilder result = new StringBuilder();
        int bytes = 0;
        for (int offset = 0; offset < value.length();) {
            int cp = value.codePointAt(offset);
            String part = new String(Character.toChars(cp));
            int length = part.getBytes(StandardCharsets.UTF_8).length;
            if (bytes + length > MAX_QUOTE_BYTES) break;
            result.append(part);
            bytes += length;
            offset += Character.charCount(cp);
        }
        return result.toString();
    }

    public static int[] encodeFrame(
            int sequence, int totalFrames, int originalLength, int packedLength,
            boolean compressed, int fileCrc, byte[] packed,
            int payloadOffset, int payloadLength) {
        return encodeFrame(sequence, totalFrames, originalLength, packedLength,
                compressed, fileCrc, packed, payloadOffset, payloadLength, 0, "");
    }

    public static int[] encodeFrame(
            int sequence, int totalFrames, int originalLength, int packedLength,
            boolean compressed, int fileCrc, byte[] packed,
            int payloadOffset, int payloadLength, int visualSeed, String quote) {
        if (sequence < 0 || totalFrames < 1 || sequence >= totalFrames) {
            throw new IllegalArgumentException("Invalid frame sequence");
        }
        if (payloadLength < 0 || payloadLength > PAYLOAD_BYTES_PER_FRAME) {
            throw new IllegalArgumentException("Invalid frame payload length");
        }
        if (payloadOffset < 0 || payloadOffset + payloadLength > packed.length) {
            throw new IllegalArgumentException("Payload range is outside the input");
        }

        byte[] chunk = Arrays.copyOfRange(packed, payloadOffset, payloadOffset + payloadLength);
        byte[] quoteBytes = normalizeQuote(quote).getBytes(StandardCharsets.UTF_8);
        byte[] header = new byte[HEADER_BYTES];
        System.arraycopy(MAGIC, 0, header, 0, MAGIC.length);
        header[4] = 4;
        header[5] = (byte) (compressed ? 1 : 0);
        putInt(header, 6, sequence);
        putInt(header, 10, totalFrames);
        putInt(header, 14, originalLength);
        putInt(header, 18, packedLength);
        putInt(header, 22, fileCrc);
        putInt(header, 26, crc32(chunk));
        putShort(header, 34, payloadLength);
        putInt(header, 36, visualSeed);
        header[40] = (byte) quoteBytes.length;
        System.arraycopy(quoteBytes, 0, header, 41, quoteBytes.length);
        putInt(header, 30, headerCrc(header));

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
        for (int nibble = 0; nibble < CODEWORD_SYMBOLS; nibble++) {
            int byteIndex = nibble / 2;
            boolean highNibble = (nibble & 1) == 0;
            int destination = DATA_START + nibble * WORDS_PER_FRAME;
            for (int word = 0; word < WORDS_PER_FRAME; word++) {
                int value = encodedWords[word][byteIndex];
                symbols[destination + word] = highNibble
                        ? ((value >>> 4) & 0x0F) : (value & 0x0F);
            }
        }
        return symbols;
    }

    public static DecodedHeader decodeHeader(int[] symbols) {
        if (symbols == null || symbols.length != CELL_COUNT) {
            throw new IllegalArgumentException("Wrong frame symbol count");
        }

        byte[] current = decodeHeaderBytes(symbols, HEADER_BYTES);
        if ((current[4] & 0xFF) == 4 && getInt(current, 30) == headerCrc(current)) {
            return parseHeader(current, 4);
        }

        byte[] legacy = decodeHeaderBytes(symbols, LEGACY_HEADER_BYTES);
        int legacyVersion = legacy[4] & 0xFF;
        if ((legacyVersion == 2 || legacyVersion == 3)
                && getInt(legacy, 30) == crc32(legacy, 0, 30)) {
            return parseHeader(legacy, legacyVersion);
        }
        throw new IllegalArgumentException("Frame header checksum failed");
    }

    private static byte[] decodeHeaderBytes(int[] symbols, int headerBytes) {
        int headerSymbols = headerBytes * 2;
        byte[] header = new byte[headerBytes];
        for (int nibble = 0; nibble < headerBytes * 2; nibble++) {
            int majority = 0;
            for (int bit = 0; bit < 4; bit++) {
                int ones = 0;
                for (int copy = 0; copy < HEADER_REPETITIONS; copy++) {
                    int index = PILOT_CELLS + copy * headerSymbols + nibble;
                    ones += (symbols[index] >>> bit) & 1;
                }
                if (ones >= 2) majority |= 1 << bit;
            }
            int byteIndex = nibble / 2;
            if ((nibble & 1) == 0) header[byteIndex] = (byte) (majority << 4);
            else header[byteIndex] |= (byte) majority;
        }
        return header;
    }

    private static DecodedHeader parseHeader(byte[] header, int version) {
        for (int i = 0; i < MAGIC.length; i++) {
            if (header[i] != MAGIC[i]) {
                throw new IllegalArgumentException("Bin2Vid marker not found");
            }
        }
        int words = version == 4 ? WORDS_PER_FRAME
                : version == 3 ? V3_WORDS_PER_FRAME : V2_WORDS_PER_FRAME;
        int dataStart = version == 4 ? DATA_START : LEGACY_DATA_START;
        String quote = "";
        int visualSeed = 0;
        if (version == 4) {
            int quoteLength = header[40] & 0xFF;
            if (quoteLength > MAX_QUOTE_BYTES) {
                throw new IllegalArgumentException("Invalid quote length in frame header");
            }
            quote = new String(header, 41, quoteLength, StandardCharsets.UTF_8);
            visualSeed = getInt(header, 36);
        }

        int flags = header[5] & 0xFF;
        int sequence = getInt(header, 6);
        int totalFrames = getInt(header, 10);
        int originalLength = getInt(header, 14);
        int packedLength = getInt(header, 18);
        int fileCrc = getInt(header, 22);
        int chunkCrc = getInt(header, 26);
        int payloadLength = getUnsignedShort(header, 34);
        int payloadCapacity = DATA_BYTES_PER_WORD * words;
        if (sequence < 0 || totalFrames < 1 || sequence >= totalFrames
                || originalLength < 0 || packedLength < 0
                || payloadLength > payloadCapacity) {
            throw new IllegalArgumentException("Invalid frame metadata");
        }
        return new DecodedHeader(sequence, totalFrames, originalLength, packedLength,
                (flags & 1) != 0, fileCrc, chunkCrc, payloadLength, payloadCapacity,
                version, visualSeed, quote, dataStart, words);
    }

    public static DecodedFrame decodeFrame(int[] symbols) throws ReedSolomonException {
        DecodedHeader header = decodeHeader(symbols);
        int[][] receivedWords = new int[header.wordsPerFrame][CODEWORD_BYTES];
        for (int nibble = 0; nibble < CODEWORD_SYMBOLS; nibble++) {
            for (int word = 0; word < header.wordsPerFrame; word++) {
                int value = symbols[header.dataStart
                        + nibble * header.wordsPerFrame + word] & 0x0F;
                int byteIndex = nibble / 2;
                if ((nibble & 1) == 0) receivedWords[word][byteIndex] = value << 4;
                else receivedWords[word][byteIndex] |= value;
            }
        }
        ReedSolomonDecoder decoder = new ReedSolomonDecoder(FIELD);
        byte[] chunk = new byte[header.payloadCapacity];
        for (int word = 0; word < header.wordsPerFrame; word++) {
            decoder.decode(receivedWords[word], PARITY_BYTES);
            for (int i = 0; i < DATA_BYTES_PER_WORD; i++) {
                chunk[word * DATA_BYTES_PER_WORD + i] = (byte) receivedWords[word][i];
            }
        }
        byte[] payload = Arrays.copyOf(chunk, header.payloadLength);
        if (crc32(payload) != header.chunkCrc) {
            throw new IllegalArgumentException("Frame payload checksum failed");
        }
        return new DecodedFrame(header, payload);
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

    private static byte[] readFirstCopy(int[] symbols, int byteCount) {
        byte[] result = new byte[byteCount];
        for (int i = 0; i < byteCount * 2; i++) {
            int value = symbols[PILOT_CELLS + i] & 0x0F;
            if ((i & 1) == 0) result[i / 2] = (byte) (value << 4);
            else result[i / 2] |= (byte) value;
        }
        return result;
    }

    private static int[] bytesToNibbles(byte[] bytes) {
        int[] result = new int[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            result[i * 2] = (bytes[i] >>> 4) & 0x0F;
            result[i * 2 + 1] = bytes[i] & 0x0F;
        }
        return result;
    }

    private static int headerCrc(byte[] header) {
        CRC32 crc = new CRC32();
        crc.update(header, 0, 30);
        crc.update(header, 34, header.length - 34);
        return (int) crc.getValue();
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

    public static class DecodedHeader {
        public final int sequence, totalFrames, originalLength, packedLength;
        public final boolean compressed;
        public final int fileCrc, chunkCrc, payloadLength, payloadCapacity, formatVersion;
        public final int visualSeed, dataStart, wordsPerFrame;
        public final String quote;

        DecodedHeader(int sequence, int totalFrames, int originalLength, int packedLength,
                      boolean compressed, int fileCrc, int chunkCrc, int payloadLength,
                      int payloadCapacity, int formatVersion, int visualSeed, String quote,
                      int dataStart, int wordsPerFrame) {
            this.sequence = sequence;
            this.totalFrames = totalFrames;
            this.originalLength = originalLength;
            this.packedLength = packedLength;
            this.compressed = compressed;
            this.fileCrc = fileCrc;
            this.chunkCrc = chunkCrc;
            this.payloadLength = payloadLength;
            this.payloadCapacity = payloadCapacity;
            this.formatVersion = formatVersion;
            this.visualSeed = visualSeed;
            this.quote = quote;
            this.dataStart = dataStart;
            this.wordsPerFrame = wordsPerFrame;
        }
    }

    public static final class DecodedFrame extends DecodedHeader {
        public final byte[] payload;
        DecodedFrame(DecodedHeader header, byte[] payload) {
            super(header.sequence, header.totalFrames, header.originalLength,
                    header.packedLength, header.compressed, header.fileCrc,
                    header.chunkCrc, header.payloadLength, header.payloadCapacity,
                    header.formatVersion, header.visualSeed, header.quote,
                    header.dataStart, header.wordsPerFrame);
            this.payload = payload;
        }
    }
}

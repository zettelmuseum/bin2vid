package de.zettelmuseum.bin2vid;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;

public final class FramePacketCodec {
    public static final int GRID_WIDTH = 192;
    public static final int GRID_HEIGHT = 108;
    public static final int CELL_COUNT = GRID_WIDTH * GRID_HEIGHT;
    public static final int HEADER_BYTES = 113;
    public static final int HEADER_SYMBOLS = HEADER_BYTES * 2;
    public static final int HEADER_REPETITIONS = 9;
    public static final int PILOT_CELLS = 64;
    public static final int DATA_START =
            PILOT_CELLS + HEADER_SYMBOLS * HEADER_REPETITIONS;
    public static final int DATA_BYTES_PER_WORD = 191;
    public static final int PARITY_BYTES = 64;
    public static final int CODEWORD_BYTES = DATA_BYTES_PER_WORD + PARITY_BYTES;
    public static final int WORDS_PER_FRAME = 35;
    public static final int CODEWORD_SYMBOLS = CODEWORD_BYTES * 2;
    public static final int PAYLOAD_BYTES_PER_FRAME = DATA_BYTES_PER_WORD * WORDS_PER_FRAME;
    public static final int UNIQUE_FRAME_COPIES = 1;
    public static final int VIDEO_WIDTH = 1920;
    public static final int VIDEO_HEIGHT = 1080;
    public static final int FRAME_RATE = 24;
    public static final int TILE_SIZE = 10;
    public static final int GRID_TOP = 0;
    public static final int MAX_QUOTE_BYTES = 72;
    public static final int BOOTSTRAP_CELLS = CELL_COUNT;

    private static final byte[] MAGIC = new byte[] { 'B', '2', 'V', '2' };
    private static final int[] CELL_ORDER = buildCellOrder();

    private static int[] buildCellOrder() {
        int[] order = new int[CELL_COUNT];
        for (int i = 0; i < CELL_COUNT; i++) order[i] = i;
        int state = 0x7F4A7C15;
        for (int i = CELL_COUNT - 1; i > 0; i--) {
            state ^= state << 13;
            state ^= state >>> 17;
            state ^= state << 5;
            long unsigned = state & 0xFFFFFFFFL;
            int j = (int) (unsigned % (i + 1L));
            int temporary = order[i];
            order[i] = order[j];
            order[j] = temporary;
        }
        return order;
    }

    private static int cellPosition(int logicalIndex) {
        if (logicalIndex < 0 || logicalIndex >= CELL_COUNT) {
            throw new IllegalArgumentException("Packet logical cell index out of range");
        }
        return CELL_ORDER[logicalIndex];
    }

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
        if (packed == null || sequence < 0 || totalFrames < 1 || sequence >= totalFrames) {
            throw new IllegalArgumentException("Invalid frame metadata");
        }
        if (payloadLength < 0 || payloadLength > PAYLOAD_BYTES_PER_FRAME
                || payloadOffset < 0 || payloadOffset > packed.length
                || payloadLength > packed.length - payloadOffset) {
            throw new IllegalArgumentException("Payload range is outside the input");
        }
        String normalizedQuote = normalizeQuote(quote);
        byte[] quoteBytes = normalizedQuote.getBytes(StandardCharsets.UTF_8);
        return NativeFramePacketCodec.encodeFrame(sequence, totalFrames,
                originalLength, packedLength, compressed, fileCrc, packed,
                payloadOffset, payloadLength, visualSeed, quoteBytes);
    }

    public static DecodedHeader decodeHeader(int[] symbols) {
        if (symbols == null || symbols.length != CELL_COUNT) {
            throw new IllegalArgumentException("Wrong frame symbol count");
        }
        byte[] current = decodeHeaderBytes(symbols, HEADER_BYTES);
        if ((current[4] & 0xFF) == 7 && getInt(current, 30) == headerCrc(current)) {
            return parseHeader(current);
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
                    int index = cellPosition(PILOT_CELLS + copy * headerSymbols + nibble);
                    ones += (symbols[index] >>> bit) & 1;
                }
                if (ones >= HEADER_REPETITIONS / 2 + 1) majority |= 1 << bit;
            }
            int byteIndex = nibble / 2;
            if ((nibble & 1) == 0) header[byteIndex] = (byte) (majority << 4);
            else header[byteIndex] |= (byte) majority;
        }
        return header;
    }

    private static DecodedHeader parseHeader(byte[] header) {
        for (int i = 0; i < MAGIC.length; i++) {
            if (header[i] != MAGIC[i]) {
                throw new IllegalArgumentException("Bin2Vid marker not found");
            }
        }
        int quoteLength = header[40] & 0xFF;
        if (quoteLength > MAX_QUOTE_BYTES) {
            throw new IllegalArgumentException("Invalid quote length in frame header");
        }
        String quote = new String(header, 41, quoteLength, StandardCharsets.UTF_8);
        int visualSeed = getInt(header, 36);
        int flags = header[5] & 0xFF;
        int sequence = getInt(header, 6);
        int totalFrames = getInt(header, 10);
        int originalLength = getInt(header, 14);
        int packedLength = getInt(header, 18);
        int fileCrc = getInt(header, 22);
        int chunkCrc = getInt(header, 26);
        int payloadLength = getUnsignedShort(header, 34);
        int payloadCapacity = PAYLOAD_BYTES_PER_FRAME;
        if (sequence < 0 || totalFrames < 1 || sequence >= totalFrames
                || originalLength < 0 || packedLength < 0
                || payloadLength > payloadCapacity) {
            throw new IllegalArgumentException("Invalid frame metadata");
        }
        return new DecodedHeader(sequence, totalFrames, originalLength, packedLength,
                (flags & 1) != 0, fileCrc, chunkCrc, payloadLength, payloadCapacity,
                7, visualSeed, quote, DATA_START, WORDS_PER_FRAME);
    }

    public static DecodedFrame decodeFrame(int[] symbols) {
        DecodedHeader header = decodeHeader(symbols);
        byte[] payload = NativeFramePacketCodec.decodePayload(symbols);
        return new DecodedFrame(header, payload);
    }

    public static int headerCellPosition(int copy, int symbolIndex) {
        if (copy < 0 || copy >= HEADER_REPETITIONS
                || symbolIndex < 0 || symbolIndex >= HEADER_SYMBOLS) {
            throw new IllegalArgumentException("Header position out of range");
        }
        return cellPosition(PILOT_CELLS + copy * HEADER_SYMBOLS + symbolIndex);
    }

    public static int codewordCellPosition(int word, int nibbleIndex) {
        if (word < 0 || word >= WORDS_PER_FRAME
                || nibbleIndex < 0 || nibbleIndex >= CODEWORD_SYMBOLS) {
            throw new IllegalArgumentException("Codeword position out of range");
        }
        return cellPosition(DATA_START + nibbleIndex * WORDS_PER_FRAME + word);
    }

    public static int pilotSymbol(int index) {
        int value = index * 1103515245 + 12345;
        return (value >>> 28) & 0x0F;
    }

    private static byte[] readFirstCopy(int[] symbols, int byteCount) {
        byte[] result = new byte[byteCount];
        for (int i = 0; i < byteCount * 2; i++) {
            int value = symbols[cellPosition(PILOT_CELLS + i)] & 0x0F;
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

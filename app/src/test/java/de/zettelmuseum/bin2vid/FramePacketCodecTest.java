package de.zettelmuseum.bin2vid;

import com.google.zxing.common.reedsolomon.ReedSolomonException;
import com.google.zxing.common.reedsolomon.GenericGF;
import com.google.zxing.common.reedsolomon.ReedSolomonEncoder;

import org.junit.Test;

import java.util.Arrays;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;
import java.util.zip.CRC32;

import static org.junit.Assert.*;

public class FramePacketCodecTest {
    @Test
    public void frameRoundTripsAllCodewords() throws Exception {
        byte[] source = new byte[FramePacketCodec.PAYLOAD_BYTES_PER_FRAME];
        new Random(7391L).nextBytes(source);
        int[] symbols = FramePacketCodec.encodeFrame(0, 1, source.length, source.length,
                false, crc(source), source, 0, source.length);

        FramePacketCodec.DecodedFrame decoded = FramePacketCodec.decodeFrame(symbols);
        assertEquals(0, decoded.sequence);
        assertEquals(1, decoded.totalFrames);
        assertEquals(3, decoded.formatVersion);
        assertEquals(FramePacketCodec.PAYLOAD_BYTES_PER_FRAME, decoded.payloadCapacity);
        assertArrayEquals(source, decoded.payload);
    }

    @Test
    public void reedSolomonRepairsSixteenDamagedBytesInEveryCodeword() throws Exception {
        byte[] source = new byte[FramePacketCodec.PAYLOAD_BYTES_PER_FRAME];
        new Random(88221L).nextBytes(source);
        int[] symbols = FramePacketCodec.encodeFrame(0, 1, source.length, source.length,
                false, crc(source), source, 0, source.length);

        for (int word = 0; word < FramePacketCodec.WORDS_PER_FRAME; word++) {
            for (int error = 0; error < 16; error++) {
                int cell = FramePacketCodec.codewordCellPosition(word, error * 2);
                symbols[cell] = (symbols[cell] + 5) & 0x0F;
            }
        }

        FramePacketCodec.DecodedFrame decoded = FramePacketCodec.decodeFrame(symbols);
        assertArrayEquals(source, decoded.payload);
    }

    @Test
    public void partialFinalFrameKeepsExactLength() throws Exception {
        byte[] source = new byte[57];
        new Random(4L).nextBytes(source);
        int[] symbols = FramePacketCodec.encodeFrame(0, 1, 57, 57,
                false, crc(source), source, 0, source.length);

        FramePacketCodec.DecodedFrame decoded = FramePacketCodec.decodeFrame(symbols);
        assertEquals(57, decoded.payload.length);
        assertArrayEquals(source, decoded.payload);
    }

    @Test
    public void headerRecoversOneDamagedCopy() throws Exception {
        byte[] source = new byte[] { 11, 22, 33, 44, 55 };
        int[] symbols = FramePacketCodec.encodeFrame(0, 1, source.length, source.length,
                false, crc(source), source, 0, source.length);
        symbols[FramePacketCodec.PILOT_CELLS + 8] ^= 7;

        FramePacketCodec.DecodedFrame decoded = FramePacketCodec.decodeFrame(symbols);
        assertArrayEquals(source, decoded.payload);
    }

    @Test
    public void badHeaderIsRejected() {
        byte[] source = new byte[] { 1, 2, 3 };
        int[] symbols = FramePacketCodec.encodeFrame(0, 1, 3, 3,
                false, crc(source), source, 0, source.length);
        for (int copy = 0; copy < FramePacketCodec.HEADER_REPETITIONS; copy++) {
            symbols[FramePacketCodec.PILOT_CELLS + copy * FramePacketCodec.HEADER_SYMBOLS + 8] ^= 1;
        }
        try {
            FramePacketCodec.decodeFrame(symbols);
            fail("Expected invalid header");
        } catch (Exception expected) {
            assertNotNull(expected.getMessage());
        }
    }

    @Test
    public void oldVersionTwoFramesRemainReadable() throws Exception {
        byte[] source = new byte[FramePacketCodec.LEGACY_PAYLOAD_BYTES_PER_FRAME];
        new Random(1927L).nextBytes(source);
        int[] symbols = legacyV2Frame(source);

        FramePacketCodec.DecodedFrame decoded = FramePacketCodec.decodeFrame(symbols);
        assertEquals(2, decoded.formatVersion);
        assertEquals(FramePacketCodec.LEGACY_PAYLOAD_BYTES_PER_FRAME, decoded.payloadCapacity);
        assertArrayEquals(source, decoded.payload);
    }

    @Test
    public void quoteFooterLeavesEnoughCellsForAllVersionThreeWords() {
        assertTrue(FramePacketCodec.DATA_START
                + FramePacketCodec.WORDS_PER_FRAME * FramePacketCodec.CODEWORD_SYMBOLS
                <= FramePacketCodec.RENDER_CELL_COUNT);
        assertEquals(120, FramePacketCodec.QUOTE_HEIGHT);
    }

    private static int[] legacyV2Frame(byte[] source) {
        int[] symbols = new int[FramePacketCodec.CELL_COUNT];
        for (int i = 0; i < symbols.length; i++) {
            symbols[i] = FramePacketCodec.pilotSymbol(i);
        }

        byte[] header = new byte[FramePacketCodec.HEADER_BYTES];
        header[0] = 'B';
        header[1] = '2';
        header[2] = 'V';
        header[3] = '2';
        header[4] = 2;
        header[5] = 0;
        ByteBuffer fields = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN);
        fields.putInt(6, 0);
        fields.putInt(10, 1);
        fields.putInt(14, source.length);
        fields.putInt(18, source.length);
        fields.putInt(22, crc(source));
        fields.putInt(26, crc(source));
        fields.putInt(30, crc(Arrays.copyOfRange(header, 0, 30)));
        fields.putShort(34, (short) source.length);

        for (int i = 0; i < header.length; i++) {
            int high = (header[i] >>> 4) & 0x0F;
            int low = header[i] & 0x0F;
            for (int copy = 0; copy < FramePacketCodec.HEADER_REPETITIONS; copy++) {
                int start = FramePacketCodec.PILOT_CELLS
                        + copy * FramePacketCodec.HEADER_SYMBOLS;
                symbols[start + i * 2] = high;
                symbols[start + i * 2 + 1] = low;
            }
        }

        ReedSolomonEncoder encoder = new ReedSolomonEncoder(GenericGF.QR_CODE_FIELD_256);
        int words = FramePacketCodec.LEGACY_WORDS_PER_FRAME;
        int[][] encoded = new int[words][FramePacketCodec.CODEWORD_BYTES];
        for (int word = 0; word < words; word++) {
            for (int i = 0; i < FramePacketCodec.DATA_BYTES_PER_WORD; i++) {
                encoded[word][i] = source[word * FramePacketCodec.DATA_BYTES_PER_WORD + i] & 0xFF;
            }
            encoder.encode(encoded[word], FramePacketCodec.PARITY_BYTES);
        }
        for (int nibble = 0; nibble < FramePacketCodec.CODEWORD_SYMBOLS; nibble++) {
            for (int word = 0; word < words; word++) {
                int value = encoded[word][nibble / 2];
                symbols[FramePacketCodec.DATA_START + nibble * words + word] =
                        (nibble & 1) == 0 ? ((value >>> 4) & 0x0F) : (value & 0x0F);
            }
        }
        return symbols;
    }

    private static int crc(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data);
        return (int) crc.getValue();
    }
}

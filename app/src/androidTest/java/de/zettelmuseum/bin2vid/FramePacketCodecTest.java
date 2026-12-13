package de.zettelmuseum.bin2vid;

import com.google.zxing.common.reedsolomon.GenericGF;
import com.google.zxing.common.reedsolomon.ReedSolomonEncoder;

import java.util.Arrays;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;
import java.util.zip.CRC32;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class FramePacketCodecTest {
    @Test
    public void testFrameRoundTripsAllCodewords() throws Exception {
        byte[] source = new byte[FramePacketCodec.PAYLOAD_BYTES_PER_FRAME];
        new Random(7391L).nextBytes(source);
        int[] symbols = FramePacketCodec.encodeFrame(0, 1, source.length, source.length,
                false, crc(source), source, 0, source.length);

        FramePacketCodec.DecodedFrame decoded = FramePacketCodec.decodeFrame(symbols);
        assertEquals(0, decoded.sequence);
        assertEquals(1, decoded.totalFrames);
        assertEquals(10, decoded.formatVersion);
        assertEquals(FramePacketCodec.PAYLOAD_BYTES_PER_FRAME, decoded.payloadCapacity);
        assertTrue(Arrays.equals(source, decoded.payload));
    }

    @Test
    public void testNativeReedSolomonMatchesZXingReference() {
        byte[] source = new byte[FramePacketCodec.PAYLOAD_BYTES_PER_FRAME];
        new Random(912731L).nextBytes(source);
        int[] symbols = FramePacketCodec.encodeFrame(0, 1, source.length,
                source.length, false, crc(source), source, 0, source.length);
        ReedSolomonEncoder referenceEncoder =
                new ReedSolomonEncoder(GenericGF.QR_CODE_FIELD_256);
        for (int word = 0; word < FramePacketCodec.WORDS_PER_FRAME; word++) {
            int[] reference = new int[FramePacketCodec.CODEWORD_BYTES];
            for (int i = 0; i < FramePacketCodec.DATA_BYTES_PER_WORD; i++) {
                int offset = word * FramePacketCodec.DATA_BYTES_PER_WORD + i;
                reference[i] = offset < source.length ? source[offset] & 0xFF : 0;
            }
            referenceEncoder.encode(reference, FramePacketCodec.PARITY_BYTES);
            for (int nibble = 0; nibble < FramePacketCodec.CODEWORD_SYMBOLS; nibble++) {
                int expected = 0;
                for (int channel = 0; channel < FramePacketCodec.SYMBOL_BITS; channel++) {
                    int bitIndex = channel * FramePacketCodec.CODEWORD_SYMBOLS + nibble;
                    expected <<= 1;
                    if (bitIndex < FramePacketCodec.CODEWORD_BYTES * 8) {
                        expected |= (reference[bitIndex / 8] >>> (7 - bitIndex % 8)) & 1;
                    }
                }
                int symbol = symbols[FramePacketCodec.codewordCellPosition(word, nibble)];
                assertEquals(expected, symbol);
            }
        }
    }

    @Test
    public void testReedSolomonRepairsEightyEightDamagedBytesInEveryCodeword() throws Exception {
        byte[] source = new byte[FramePacketCodec.PAYLOAD_BYTES_PER_FRAME];
        new Random(88221L).nextBytes(source);
        int[] symbols = FramePacketCodec.encodeFrame(0, 1, source.length, source.length,
                false, crc(source), source, 0, source.length);

        for (int word = 0; word < FramePacketCodec.WORDS_PER_FRAME; word++) {
            for (int error = 0; error < 88; error++) {
                int bitIndex = error * 8;
                int symbolIndex = bitIndex % FramePacketCodec.CODEWORD_SYMBOLS;
                int symbolBit = FramePacketCodec.SYMBOL_BITS - 1
                        - bitIndex / FramePacketCodec.CODEWORD_SYMBOLS;
                int cell = FramePacketCodec.codewordCellPosition(word, symbolIndex);
                symbols[cell] ^= 1 << symbolBit;
            }
        }

        FramePacketCodec.DecodedFrame decoded = FramePacketCodec.decodeFrame(symbols);
        assertTrue(Arrays.equals(source, decoded.payload));
    }

    @Test
    public void testPartialFinalFrameKeepsExactLength() throws Exception {
        byte[] source = new byte[57];
        new Random(4L).nextBytes(source);
        int[] symbols = FramePacketCodec.encodeFrame(0, 1, 57, 57,
                false, crc(source), source, 0, source.length);

        FramePacketCodec.DecodedFrame decoded = FramePacketCodec.decodeFrame(symbols);
        assertEquals(57, decoded.payload.length);
        assertTrue(Arrays.equals(source, decoded.payload));
    }

    @Test
    public void testHeaderRecoversOneDamagedCopy() throws Exception {
        byte[] source = new byte[] { 11, 22, 33, 44, 55 };
        int[] symbols = FramePacketCodec.encodeFrame(0, 1, source.length, source.length,
                false, crc(source), source, 0, source.length);
        for (int copy = 0; copy < 1; copy++) {
            for (int n = 0; n < FramePacketCodec.HEADER_SYMBOLS; n++) {
                int cell = FramePacketCodec.headerCellPosition(copy, n);
                symbols[cell] ^= (1 << FramePacketCodec.SYMBOL_BITS) - 1;
            }
        }

        FramePacketCodec.DecodedFrame decoded = FramePacketCodec.decodeFrame(symbols);
        assertTrue(Arrays.equals(source, decoded.payload));
    }

    @Test
    public void testBadHeaderIsRejected() {
        byte[] source = new byte[] { 1, 2, 3 };
        int[] symbols = FramePacketCodec.encodeFrame(0, 1, 3, 3,
                false, crc(source), source, 0, source.length);
        for (int copy = 0; copy < FramePacketCodec.HEADER_REPETITIONS; copy++) {
            symbols[FramePacketCodec.headerCellPosition(copy, 8)] ^= (1 << FramePacketCodec.SYMBOL_BITS) - 1;
        }
        try {
            FramePacketCodec.decodeFrame(symbols);
            fail("Expected invalid header");
        } catch (Exception expected) {
            assertNotNull(expected.getMessage());
        }
    }

    private static int crc(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data);
        return (int) crc.getValue();
    }
}

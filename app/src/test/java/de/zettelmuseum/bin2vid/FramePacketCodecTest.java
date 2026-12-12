package de.zettelmuseum.bin2vid;

import com.google.zxing.common.reedsolomon.ReedSolomonException;

import org.junit.Test;

import java.util.Arrays;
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

    private static int crc(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data);
        return (int) crc.getValue();
    }
}

package io.github.kituin.ChatImageCode.protocol;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Random;
import java.util.UUID;
import java.util.zip.CRC32;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static io.github.kituin.ChatImageCode.protocol.Frame.*;
import static org.junit.jupiter.api.Assertions.*;

class ChunkCompressionTest {
    private static final UUID ID = UUID.randomUUID();

    @Test
    void oneTransferCanMixIndependentlyEncodedChunks() {
        int available = codecs();
        assertEquals(GZIP, available & GZIP);
        if (Boolean.getBoolean("chatimage.test.zstd")) assertEquals(ZSTD, available & ZSTD);
        byte[] file = new byte[3 * MIN_CHUNK];
        new Random(42).nextBytes(file);
        Arrays.fill(file, MIN_CHUNK, 2 * MIN_CHUNK, (byte) 1);
        Arrays.fill(file, 2 * MIN_CHUNK, file.length, (byte) 2);
        byte[] restored = new byte[file.length];
        int[] expected = {RAW, GZIP, (available & ZSTD) == 0 ? GZIP : ZSTD};
        for (int i = 0; i < expected.length; i++) {
            int offset = i * MIN_CHUNK;
            byte[] part = Arrays.copyOfRange(file, offset, offset + MIN_CHUNK);
            Frame frame = decode(data(ID, i, part, i == 1 ? GZIP : available).encode());
            assertEquals(expected[i], frame.codec);
            assertEquals(i, frame.index);
            System.arraycopy(frame.unpack(available), 0, restored, offset, MIN_CHUNK);
        }
        assertArrayEquals(file, restored);
    }

    @Test
    void codecSelectionAndByteExactTransfers() {
        byte[] plain = new byte[MAX_CHUNK];
        byte[] noise = new byte[MAX_CHUNK];
        new Random(23).nextBytes(noise);
        boolean zstd = (codecs() & ZSTD) != 0;
        for (int capabilities : new int[]{RAW, GZIP, ZSTD, GZIP | ZSTD}) {
            int preferred = zstd && (capabilities & ZSTD) != 0 ? ZSTD : capabilities & GZIP;
            roundTrip(preferred, plain, capabilities);
            roundTrip(RAW, noise, capabilities);
            roundTrip(RAW, new byte[1023], capabilities);
            roundTrip(preferred, new byte[1024], capabilities);
        }
        for (int size : new int[]{1024, 4096, 16384, MAX_CHUNK}) {
            byte[] raw = Arrays.copyOf(noise, size);
            Arrays.fill(raw, size / 2, size, (byte) 0x31);
            roundTrip(GZIP, raw, GZIP);
            if (zstd) roundTrip(ZSTD, raw, ZSTD);
        }
    }

    @Test
    void gzipInteroperatesWithJavaStreamsAndOptionalHeaderFields() throws IOException {
        byte[] raw = new byte[MAX_CHUNK];
        Arrays.fill(raw, (byte) 0xf7);
        Frame outgoing = data(ID, 0, raw, GZIP);
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(outgoing.payload))) {
            byte[] restored = new byte[raw.length];
            int offset = 0;
            while (offset < restored.length) {
                int count = in.read(restored, offset, restored.length - offset);
                assertTrue(count > 0);
                offset += count;
            }
            assertEquals(-1, in.read());
            assertArrayEquals(raw, restored);
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) {
            gzip.write(raw);
        }
        byte[] gzip = bytes.toByteArray();
        assertArrayEquals(raw, received(GZIP, gzip, raw.length).unpack(GZIP));
        // FHCRC, FEXTRA, FNAME and FCOMMENT, followed by the original DEFLATE stream.
        ByteBuffer withHeader = ByteBuffer.allocate(gzip.length + 10).order(ByteOrder.LITTLE_ENDIAN);
        withHeader.put(gzip, 0, 10).put(3, (byte) 30);
        withHeader.putShort((short) 2).putShort((short) 3).put(new byte[]{'a', 0, 'b', 0});
        CRC32 crc = new CRC32();
        crc.update(withHeader.array(), 0, withHeader.position());
        withHeader.putShort((short) crc.getValue()).put(gzip, 10, gzip.length - 10);
        assertArrayEquals(raw, received(GZIP, withHeader.array(), raw.length).unpack(GZIP));
        withHeader.array()[18] ^= 1;
        invalid(GZIP, withHeader.array(), raw.length);
    }

    @Test
    void compressedMembersAreBoundedAndMustConsumeEveryByte() {
        for (int codec : new int[]{GZIP, ZSTD}) {
            if ((codecs() & codec) == 0) continue;
            Frame frame = data(ID, 1, new byte[MAX_CHUNK], codec);
            assertEquals(codec, frame.codec);
            assertEquals(UNSUPPORTED_CODEC, assertThrows(Invalid.class, () -> frame.unpack(RAW)).code);
            byte[] member = frame.payload;
            for (int length = 1; length < member.length; length++) {
                invalid(codec, Arrays.copyOf(member, length), MAX_CHUNK);
            }
            invalid(codec, member, MAX_CHUNK - 1);
            invalid(codec, Arrays.copyOf(member, member.length + 1), MAX_CHUNK);
            byte[] joined = ByteBuffer.allocate(2 * member.length).put(member).put(member).array();
            invalid(codec, joined, MAX_CHUNK);
            byte[] corrupt = member.clone();
            corrupt[member.length - (codec == GZIP ? 8 : 1)] ^= 1;
            invalid(codec, corrupt, MAX_CHUNK);
        }
    }

    @Test
    void gzipRejectsOversizedInflationEvenWithForgedTrailer() {
        byte[] member = data(ID, 0, new byte[MAX_CHUNK], GZIP).payload;
        ByteBuffer.wrap(member).order(ByteOrder.LITTLE_ENDIAN).putInt(member.length - 4, 1024);
        invalid(GZIP, member, 1024);
        member[3] = (byte) 0xe0;
        invalid(GZIP, member, 1024);
        member[3] = (byte) 4;
        member[10] = member[11] = -1;
        invalid(GZIP, member, 1024);
    }

    @Test
    void rejectsZstdDictionariesLargeWindowsAndTrailingFramesBeforeNativeCalls() {
        // Window 128 KiB, no declared size, last block is 1024 repeated zeroes.
        byte[] zstd = {40, (byte) 181, 47, (byte) 253, 0, 56, 3, 32, 0, 0};
        ZstdProvider.checkFrame(zstd, 1024);
        if ((codecs() & ZSTD) == 0) {
            Frame frame = received(ZSTD, zstd, 1024);
            assertEquals(UNSUPPORTED_CODEC, assertThrows(Invalid.class, () -> frame.unpack(ZSTD)).code);
        } else {
            assertArrayEquals(new byte[1024], received(ZSTD, zstd, 1024).unpack(ZSTD));
        }
        zstd[5] = 57;
        assertThrows(Invalid.class, () -> ZstdProvider.checkFrame(zstd, 1024));
        zstd[5] = 56;
        zstd[4] = 1;
        assertThrows(Invalid.class, () -> ZstdProvider.checkFrame(zstd, 1024));
        zstd[4] = 32;
        assertThrows(Invalid.class, () -> ZstdProvider.checkFrame(zstd, 1024));
        zstd[4] = 0;
        assertThrows(Invalid.class, () -> ZstdProvider.checkFrame(Arrays.copyOf(zstd, 11), 1024));
    }

    @Test
    void zstdRleBlockFitsBothWindowAndOutputBeforeNativeCalls() {
        // Two blocks, each expanding a single byte to 1152 bytes. The window byte
        // 0x01 encodes 1024 + 128 bytes, while 0x00 allows only 1024.
        byte[] member = {40, (byte) 181, 47, (byte) 253, 0, 1, 2, 36, 0, 0, 3, 36, 0, 0};
        ZstdProvider.checkFrame(member, 2304);
        if ((codecs() & ZSTD) != 0) assertArrayEquals(new byte[2304], received(ZSTD, member, 2304).unpack(ZSTD));
        assertThrows(Invalid.class, () -> ZstdProvider.checkFrame(member, 2303));
        member[5] = 0;
        assertThrows(Invalid.class, () -> ZstdProvider.checkFrame(member, 2304));
    }

    private static Frame received(int codec, byte[] wire, int rawLen) {
        Frame frame = new Frame(DATA, ID);
        frame.rawLen = rawLen;
        frame.codec = codec;
        frame.payload = wire;
        return decode(frame.encode());
    }

    private static void invalid(int codec, byte[] wire, int rawLen) {
        Frame frame = received(codec, wire, rawLen);
        assertEquals(INTEGRITY_FAILED, assertThrows(Invalid.class, () -> frame.unpack(codec)).code);
    }

    private static void roundTrip(int expectedCodec, byte[] raw, int features) {
        Frame frame = decode(data(ID, 7, raw, features).encode());
        assertEquals(expectedCodec, frame.codec);
        assertEquals(raw.length, frame.rawLen);
        if (expectedCodec != RAW) {
            assertTrue(frame.payload.length <= raw.length - Math.max(64, (raw.length + 19) / 20));
        }
        assertArrayEquals(raw, frame.unpack(features));
    }
}

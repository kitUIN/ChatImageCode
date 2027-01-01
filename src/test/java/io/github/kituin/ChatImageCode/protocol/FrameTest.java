package io.github.kituin.ChatImageCode.protocol;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.UUID;

import static io.github.kituin.ChatImageCode.protocol.Frame.*;
import static org.junit.jupiter.api.Assertions.*;

class FrameTest {
    private static final UUID ID = UUID.fromString("00112233-4455-4677-8899-aabbccddeeff");
    private static final String ZERO_HEX = "00000000000000000000000000000000";
    private static final String ID_HEX = "00112233445546778899aabbccddeeff";
    private static final int TEN_MIB = 10 * 1024 * 1024;

    @Test
    void publishedVectors() {
        byte[] a = hex("02 01 " + ZERO_HEX + " 00 03 80 80 80 05 80 c0 01 08");
        byte[] b = hex("02 20 " + ID_HEX + " 01 00 01 01 7f");
        byte[] c = hex("02 21 " + ID_HEX + " 02");
        assertEquals(28, a.length);
        assertEquals(23, b.length);
        assertEquals(19, c.length);
        assertArrayEquals(a, hello(GZIP | ZSTD, TEN_MIB, MAX_CHUNK, 8).encode());
        assertArrayEquals(b, data(ID, 1, new byte[]{127}, RAW).encode());
        Frame ack = new Frame(ACK, ID);
        ack.next = 2;
        assertArrayEquals(c, ack.encode());
        for (byte[] vector : new byte[][]{a, b, c}) {
            assertArrayEquals(vector, decode(vector).encode());
            assertEquals(decode(vector).id, peekId(vector));
        }
        assertNull(peekId(new byte[17]));
    }

    @Test
    void exactFieldOrderAndWidthsForControlFrames() {
        String id = "02", hash = ZERO_HEX + ZERO_HEX;
        String token = ID_HEX + ID_HEX;
        String refBytes = "ff112233445546778899aabbccddeeff08";
        String ref = "ci://ff112233445546778899aabbccddeeff.webp";
        String[] vectors = {
                id + "02" + ZERO_HEX + "0001 80808005 80c001 08",
                id + "10" + ID_HEX + "8001 02" + hash,
                id + "11" + ID_HEX + "8020 00",
                id + "11" + ID_HEX + "8020 03" + token,
                id + "12" + ID_HEX + refBytes + "8001" + hash + "808001",
                id + "13" + ID_HEX + refBytes,
                id + "14" + ID_HEX + refBytes + "8001" + hash + "8020 00",
                id + "15" + ID_HEX + token + "8001 02" + hash + "8020",
                id + "16" + ID_HEX + refBytes + hash + "8020 03",
                id + "22" + ID_HEX,
                id + "23" + ID_HEX + "03 00 8001 ff1f",
                id + "24" + ID_HEX,
                id + "30" + ID_HEX + "02",
                id + "31" + ID_HEX + "04 ffffffff07",
                id + "31" + ZERO_HEX + "01 00"
        };
        for (String s : vectors) {
            byte[] original = hex(s);
            Frame decoded = decode(original);
            assertArrayEquals(original, decoded.encode());
            if (decoded.ref != null) assertEquals(ref, decoded.ref);
            if (decoded.hash != null) assertArrayEquals(new byte[32], decoded.hash);
            if (decoded.token != null) assertArrayEquals(hex(token), decoded.token);
            if (decoded.size > 0) assertEquals(128, decoded.size);
            if (decoded.chunkSize > 0) assertEquals(MIN_CHUNK, decoded.chunkSize);
            if (decoded.type == STORED) assertEquals(16384, decoded.ttlSeconds);
            if (decoded.type == NACK) assertArrayEquals(new int[]{0, 128, 4095}, decoded.missing);
            if (decoded.type == ERROR && decoded.code == BUSY) assertEquals(Integer.MAX_VALUE, decoded.retryAfterMs);
            for (int n = 0; n < original.length; n++) {
                if (decoded.type == ACCEPT && decoded.token != null && n == original.length - 32) continue;
                byte[] truncated = Arrays.copyOf(original, n);
                assertThrows(Invalid.class, () -> decode(truncated));
            }
            assertThrows(Invalid.class, () -> decode(Arrays.copyOf(original, original.length + 1)));
        }
    }

    @Test
    void negotiationMasksUnknownFeaturesAndCannotRaiseLimits() {
        Frame offer = hello(0xeb, TEN_MIB, MIN_CHUNK, 8);
        Frame server = hello(0xf5, MAX_FILE, MAX_CHUNK, 1);
        Frame accepted = decode(offer.encode()).welcome(server);
        accepted.checkWelcome(offer);
        assertEquals(WELCOME, accepted.type);
        assertEquals(GZIP, accepted.features);
        assertEquals(TEN_MIB, accepted.maxFile);
        assertEquals(MIN_CHUNK, accepted.maxChunk);
        assertEquals(1, accepted.window);
        accepted.window = 9;
        assertThrows(Invalid.class, () -> accepted.checkWelcome(offer));
        accepted.window = 1;
        accepted.features = REUSE;
        assertThrows(Invalid.class, () -> accepted.checkWelcome(offer));
        accepted.features = 0x80;
        assertThrows(Invalid.class, accepted::encode);
        offer.minor = 1;
        assertEquals(UNSUPPORTED_VERSION, assertThrows(Invalid.class, () -> offer.welcome(server)).code);
        assertThrows(Invalid.class, () -> hello(0, 0, MAX_CHUNK, 8));
        assertThrows(Invalid.class, () -> hello(0, MAX_FILE + 1, MAX_CHUNK, 8));
        assertThrows(Invalid.class, () -> hello(0, 1, MIN_CHUNK - 1, 8));
        assertThrows(Invalid.class, () -> hello(0, 1, MAX_CHUNK + 1, 8));
        assertThrows(Invalid.class, () -> hello(0, 1, MIN_CHUNK, 0));
        assertThrows(Invalid.class, () -> hello(0, 1, MIN_CHUNK, MAX_WINDOW + 1));
    }

    @Test
    void fileLimitsAreIndependentOnlyWhenBothPeersOptIn() {
        Frame offer = hello(DIRECTIONAL_LIMITS, 5 << 20, MAX_CHUNK, 8);
        Frame server = hello(DIRECTIONAL_LIMITS, TEN_MIB, MIN_CHUNK, 4);
        Frame accepted = decode(offer.welcome(server).encode());
        accepted.checkWelcome(offer);
        assertEquals(TEN_MIB, accepted.maxFile);
        assertEquals(5 << 20, offer.maxFile);
        assertEquals(5 << 20, server.welcome(offer).maxFile);
        server.features = RAW;
        assertEquals(5 << 20, offer.welcome(server).maxFile);
        accepted.features = RAW;
        assertThrows(Invalid.class, () -> accepted.checkWelcome(offer));
        offer.features = RAW;
        accepted.features = DIRECTIONAL_LIMITS;
        assertThrows(Invalid.class, () -> accepted.checkWelcome(offer));
    }

    @Test
    void checksIdDirectionAndOptionalToken() {
        for (int type : new int[]{HELLO, PUT, GET, RESUME_PUT, RESUME_GET, RECEIVED}) {
            Frame frame = new Frame(type, ID);
            frame.checkDirection(true);
            assertThrows(Invalid.class, () -> frame.checkDirection(false));
        }
        for (int type : new int[]{WELCOME, ACCEPT, STORED, META}) {
            Frame frame = new Frame(type, ID);
            frame.checkDirection(false);
            assertThrows(Invalid.class, () -> frame.checkDirection(true));
        }
        for (int type : new int[]{DATA, ACK, FIN, NACK, ERROR, CANCEL}) {
            Frame frame = new Frame(type, ID);
            frame.checkDirection(true);
            frame.checkDirection(false);
        }
        Frame accept = new Frame(ACCEPT, ID);
        accept.chunkSize = MAX_CHUNK;
        accept.checkFeatures(GZIP);
        assertThrows(Invalid.class, () -> accept.checkFeatures(RESUME));
        accept.token = new byte[32];
        accept.checkFeatures(RESUME);
        assertThrows(Invalid.class, () -> accept.checkFeatures(0));
        assertEquals(RESUME_REJECTED, assertThrows(Invalid.class,
                () -> new Frame(RESUME_GET, ID).checkFeatures(GZIP)).code);
        assertThrows(Invalid.class, () -> new Frame(FIN, ZERO).encode());
        assertThrows(Invalid.class, () -> decode(hex("0201" + ID_HEX + "00008001802008")));
        assertThrows(Invalid.class, () -> decode(hex("0220" + ZERO_HEX + "000001017f")));
    }

    @Test
    void nonzeroStartRequiresResumeNegotiation() {
        assertThrows(Invalid.class, () -> decode(hex("0211" + ID_HEX + "8020 01")));
        Frame resumed = decode(hex("0214" + ID_HEX + ID_HEX + "01 8020" + ZERO_HEX + ZERO_HEX + "8020 01"));
        resumed.checkFeatures(RESUME);
        assertThrows(Invalid.class, () -> resumed.checkFeatures(GZIP | ZSTD | REUSE));
    }

    @Test
    void rejectsMalformedLengthsVarintsAndOutOfRangeFields() {
        for (String s : new String[]{
                "0122" + ID_HEX, "02ff" + ID_HEX, "0222" + ID_HEX + "00",
                "0221" + ID_HEX + "8000", "0221" + ID_HEX + "8120",
                "0223" + ID_HEX + "00", "0223" + ID_HEX + "020303", "0223" + ID_HEX + "020302",
                "0231" + ID_HEX + "04ffffffff08", "0231" + ID_HEX + "04808080808000",
                "0231" + ID_HEX + "0000", "0230" + ID_HEX + "03",
                "0220" + ID_HEX + "0000 00 00", "0220" + ID_HEX + "0000 02 01 ff",
                "0220" + ID_HEX + "0000 01 ffffffff07", "0220" + ID_HEX + "0000 01 01 7f00",
                "0220" + ID_HEX + "0003 02 01 7f", "0220" + ID_HEX + "0001 01 01 7f",
                "0220" + ID_HEX + "0002 81c001 01 7f", "0220" + ID_HEX + "8020 00 01 01 7f",
                "0213" + ID_HEX + ID_HEX + "09"}) {
            assertThrows(Invalid.class, () -> decode(hex(s)), s);
        }
        assertThrows(Invalid.class, () -> decode(new byte[MAX_FRAME + 1]));
        assertThrows(Invalid.class, () -> decode(null));
        assertThrows(Invalid.class, () -> data(ID, MAX_CHUNKS, new byte[1], RAW));
        assertThrows(Invalid.class, () -> data(ID, 0, new byte[MAX_CHUNK + 1], RAW));
        assertThrows(Invalid.class, () -> data(ID, 0, new byte[0], RAW));
    }

    @Test
    void canonicalReferenceAndKnownExtensionsOnly() {
        int i = 1;
        for (String extension : "png jpg jpeg gif bmp ico jfif webp".split(" ")) {
            String ref = ref(ID, i);
            assertEquals("ci://" + ID_HEX + "." + extension, ref);
            assertEquals(i, ext(extension));
            assertEquals(i, ext(ref));
            i++;
        }
        assertEquals(2, ext("file.JPG"));
        assertThrows(Invalid.class, () -> ext("svg"));
        for (String invalid : new String[]{"file:///a.png", "ci://" + ID_HEX + ".PNG", "ci://" + ID_HEX + ".svg"}) {
            Frame request = new Frame(GET, ID);
            request.ref = invalid;
            assertThrows(Invalid.class, request::encode);
        }
    }

    @Test
    void chunkBoundariesAndPublishedRawBudgets() {
        int[] sizes = {1, 24575, 24576, 24577, 49152};
        assertArrayEquals(new int[]{1, 1, 1, 2, 2}, Arrays.stream(sizes).map(n -> chunks(n, MAX_CHUNK)).toArray());
        assertEquals(MAX_CHUNKS, chunks(MAX_FILE, MIN_CHUNK));
        assertThrows(Invalid.class, () -> chunks(0, MIN_CHUNK));
        assertThrows(Invalid.class, () -> chunks(MAX_FILE + 1, MIN_CHUNK));
        assertThrows(Invalid.class, () -> chunks(1, 0));
        assertEquals(102528, rawBudget(100 * 1024));
        assertEquals(1049694, rawBudget(1024 * 1024));
        assertEquals(10497161, rawBudget(TEN_MIB));
    }

    @Test
    void transferCanRejectOutOfWindowDataBeforePayloadAllocation() {
        byte[] wire = data(ID, 7, new byte[MAX_CHUNK], RAW).encode();
        Invalid failure = assertThrows(Invalid.class, () -> decode(wire, header -> {
            assertEquals(ID, header.id);
            assertEquals(7, header.index);
            assertEquals(MAX_CHUNK, header.rawLen);
            assertNull(header.payload);
            throw new Invalid(LIMIT_EXCEEDED);
        }));
        assertEquals(LIMIT_EXCEEDED, failure.code);
    }

    private static int rawBudget(int size) {
        int bytes = 0;
        for (int i = 0; i < chunks(size, MAX_CHUNK); i++) {
            int length = Math.min(MAX_CHUNK, size - i * MAX_CHUNK);
            byte[] encoded = data(ID, i, new byte[length], RAW).encode();
            assertTrue(encoded.length <= MAX_FRAME);
            bytes += encoded.length;
        }
        return bytes;
    }

    private static byte[] hex(String value) {
        String s = value.replace(" ", "");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i += 2) out.write(Integer.parseInt(s.substring(i, i + 2), 16));
        return out.toByteArray();
    }
}

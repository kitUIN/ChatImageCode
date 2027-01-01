package io.github.kituin.ChatImageCode;

import io.github.kituin.ChatImageCode.enums.ChatImageType;
import io.github.kituin.ChatImageCode.exception.FileTooLargeException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import static io.github.kituin.ChatImageCode.ChatImageCodeInstance.CLIENT_ADAPTER;
import static io.github.kituin.ChatImageCode.ChatImageFrame.FrameError.*;
import static org.junit.jupiter.api.Assertions.*;

class WebPDecoderTest implements IClientAdapter {
    // Tiny libwebp fixtures: solid red, alternating half-blue/transparent, and lossy blue with two ALPH encodings.
    private static final byte[] RED = webp("UklGRhwAAABXRUJQVlA4TA8AAAAvA8AAAAcQ/Y/+ByKi/wEA");
    private static final byte[] BLUE = webp("UklGRhwAAABXRUJQVlA4TBAAAAAvAUAAEA8QMf8DGIyM6H8A");
    private static final byte[] RAW_ALPHA = webp("UklGRmIAAABXRUJQVlA4WAoAAAAQAAAAAwAAAQAAQUxQSAkAAAAAIgCA/yIAgP8A"
            + "VlA4IDIAAADQAQCdASoEAAIAAMASJaACdLoB+AADsAD+98Rf/5l58tC+Whf8y8/+5APZAPZAP37gAA==");
    private static final byte[] COMPRESSED_ALPHA = webp("UklGRmoAAABXRUJQVlA4WAoAAAAQAAAADwAADwAAQUxQSBIAAAAB"
            + "HyAQIFNahFkREYGNhkf0PwBWUDggMgAAANABAJ0BKhAAEAAAwBIloAJ0ugH4AAOwAP73xF//mXny0L5aF/zLz/7kA9kA9kA/fuAA");

    private final List<int[]> pixels = new ArrayList<>();
    private final List<Object> released = new ArrayList<>();
    private IClientAdapter previous;
    private int failAt;

    @BeforeEach
    void install() {
        previous = CLIENT_ADAPTER;
        CLIENT_ADAPTER = this;
    }

    @AfterEach
    void restore() {
        CLIENT_ADAPTER = previous;
    }

    @Test
    void recognizesWebpLinksWithParametersAndExplicitCicode() {
        String url = "https://cdn.example.org/path/image.WeBp?sig=a%2Bb==&v=5#view";
        ParseOptions links = new ParseOptions(false, true), explicit = new ParseOptions(false, false);
        assertEquals(url, MessageParser.scan(url, links).get(0).getDescriptor().getUrl());
        assertTrue(MessageParser.scan(url, explicit).isEmpty());
        assertEquals(url, MessageParser.scan("[[CICode,url=" + url + "]]", explicit).get(0).getDescriptor().getUrl());
        assertTrue(MessageParser.scan("https://example.org/a.webp.exe https://example.org/a.webp/more", links).isEmpty());
    }

    @Test
    void decodesLosslessAndLossyWithRawAndCompressedAlpha() throws IOException {
        assertEquals(ChatImageType.WEBP, FileImageHandler.getPicType(BLUE));
        assertEquals(16, FileImageHandler.decode(BLUE).estimatedBytes());
        assertArrayEquals(new int[] {0x800000ff, 0, 0x800000ff, 0}, pixels.get(0));
        for (byte[] image : Arrays.asList(RAW_ALPHA, COMPRESSED_ALPHA)) {
            ChatImageFrame<?> texture = FileImageHandler.decode(image);
            assertTrue(texture.checkLoad());
            int[] argb = pixels.get(pixels.size() - 1);
            for (int y = 0; y < texture.getOriginalHeight(); y++) {
                int offset = y * texture.getOriginalWidth();
                assertEquals(34, argb[offset] >>> 24);
                assertEquals(0, argb[offset + 1] >>> 24);
                assertEquals(128, argb[offset + 2] >>> 24);
                assertEquals(255, argb[offset + 3] >>> 24);
                assertTrue((argb[offset + 3] & 255) > 175);
            }
        }
    }

    @Test
    void compositesPartialFramesAndPlaysExactDelays() throws IOException {
        ChatImageFrame<?> animation = FileImageHandler.decode(animation(4, 4, 3));
        assertEquals(3 * 4 * 4 * 4, animation.estimatedBytes());
        assertEquals(0xffff0000, pixels.get(0)[10]);
        assertEquals(0xff7f0080, pixels.get(1)[10]); // Half blue over red at (2, 2).
        assertEquals(0xffff0000, pixels.get(1)[11]); // Transparent over red.
        assertEquals(0, pixels.get(2)[10]); // Previous frame disposed.
        assertEquals(0xffff0000, pixels.get(2)[2]); // Outside both patches.
        assertEquals(0x800000ff, pixels.get(2)[0]); // Replace, do not blend.
        assertEquals(0, pixels.get(2)[1]);
        for (double rate : new double[]{0.5, 1.0, 2.0}) {
            animation.setIndex(0);
            for (int ms = 0; ms <= 402; ms++) {
                animation.gifLoop(rate, Math.round(ms * 1_000_000L / rate));
                assertEquals(ms % 201 < 7 ? 0 : ms % 201 < 50 ? 1 : 2, animation.getIndex());
            }
        }
        animation.release();
        assertEquals(Arrays.asList(1, 2, 3), released);
    }

    @Test
    void appliesLimitsToTheFullCanvasBeforeTextureUpload() {
        for (byte[] image : Arrays.asList(animation(16385, 4, 1), animation(4100, 4100, 1),
                animation(4096, 4096, 3), animation(4, 4, 257))) {
            assertThrows(FileTooLargeException.class, () -> FileImageHandler.decode(image));
        }
        assertTrue(pixels.isEmpty());
    }

    @Test
    void rejectsCorruptionAndRecoversAfterInterruptedUpload() throws IOException {
        byte[] wave = RED.clone();
        wave[9] = 'A';
        assertNotEquals(ChatImageType.WEBP, FileImageHandler.getPicType(wave));
        assertEquals(IMAGE_TYPE_NOT_SUPPORT, FileImageHandler.decode(wave).getError());
        byte[] badChunk = RED.clone();
        badChunk[19] = -1;
        byte[] mismatch = animation(4, 4, 2);
        mismatch[44 + 8 + 6] = 1; // Declared width disagrees with the VP8L header.
        for (byte[] corrupt : Arrays.asList(Arrays.copyOf(RED, 20), badChunk, mismatch, animation(3, 3, 1))) {
            assertThrows(IOException.class, () -> FileImageHandler.decode(corrupt));
        }
        assertTrue(pixels.isEmpty());
        failAt = 2;
        assertEquals(FILE_LOAD_ERROR, FileImageHandler.decode(animation(4, 4, 3)).getError());
        assertEquals(Arrays.asList(1), released);
        failAt = 0;
        assertTrue(FileImageHandler.decode(RED).checkLoad());
    }

    private static byte[] webp(String encoded) {
        return Base64.getDecoder().decode(encoded);
    }

    private static void u24(ByteBuffer out, int value) {
        out.putShort((short) value).put((byte) (value >>> 16));
    }

    private static byte[] animation(int width, int height, int count) {
        ByteBuffer out = ByteBuffer.allocate(44 + 48 * count).order(ByteOrder.LITTLE_ENDIAN);
        out.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(out.capacity() - 8);
        out.put("WEBPVP8X".getBytes(StandardCharsets.US_ASCII)).putInt(10).putInt(0x12);
        u24(out, width - 1);
        u24(out, height - 1);
        out.put("ANIM".getBytes(StandardCharsets.US_ASCII)).putInt(6).putInt(0).putShort((short) 0);
        for (int i = 0; i < count; i++) {
            out.put("ANMF".getBytes(StandardCharsets.US_ASCII)).putInt(40);
            u24(out, i == 1 ? 1 : 0);
            u24(out, i == 1 ? 1 : 0);
            u24(out, i == 0 ? 3 : 1);
            u24(out, i == 0 ? 3 : 1);
            u24(out, i == 0 ? 7 : i == 1 ? 43 : 151);
            out.put((byte) (i == 1 ? 1 : 2));
            out.put(i == 0 ? RED : BLUE, 12, 24);
        }
        return out.array();
    }

    @Override public <T> ChatImageFrame.TextureReader<T> loadTexture(InputStream input) {
        throw new AssertionError("Expected direct pixel upload");
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> ChatImageFrame.TextureReader<T> loadTexture(BufferedImage image) throws IOException {
        if (pixels.size() + 1 == failAt) throw new IOException("Interrupted upload");
        int w = image.getWidth(), h = image.getHeight();
        pixels.add(image.getRGB(0, 0, w, h, null, 0, w));
        return new ChatImageFrame.TextureReader<>((T) Integer.valueOf(pixels.size()), w, h);
    }

    @Override public void releaseTexture(Object id) { released.add(id); }
    @Override public int getTimeOut() { return 5; }
    @Override public void checkCachePath() {}
    @Override public int getMaxFileSize() { return 1024; }
    @Override public <T> T getProcessMessage(int process) { return null; }
}

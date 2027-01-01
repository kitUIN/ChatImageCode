package io.github.kituin.ChatImageCode;

import io.github.kituin.ChatImageCode.exception.FileTooLargeException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static io.github.kituin.ChatImageCode.ChatImageCodeInstance.CLIENT_ADAPTER;
import static io.github.kituin.ChatImageCode.ChatImageFrame.FrameError.*;
import static org.junit.jupiter.api.Assertions.*;

class ImageDecoderTest {
    private final TestAdapter adapter = new TestAdapter();
    private IClientAdapter previous;

    @BeforeEach
    void install() {
        previous = CLIENT_ADAPTER;
        CLIENT_ADAPTER = adapter;
    }

    @AfterEach
    void restore() {
        CLIENT_ADAPTER = previous;
    }

    @Test
    void skipsPngRoundTripAndScalesThinImagesWithoutRoundingToZero() throws IOException {
        ChatImageFrame<?> image = FileImageHandler.decode(png(4096, 2));
        assertEquals(1, adapter.uploads);
        assertTrue(image.loadImage(125, 125));
        assertEquals(125, image.getWidth());
        assertEquals(1, image.getHeight());
        assertEquals(4096L * 2 * 4, image.estimatedBytes());
        image.limitSize(8192, 8192);
        assertEquals(4096, image.getWidth());
        assertEquals(2, image.getHeight());
    }

    @Test
    void usesCurrentFrameForBothTextureAndViewSize() {
        ChatImageFrame<Integer> image = new ChatImageFrame<>(pixels(30, 20));
        image.append(new ChatImageFrame<>(pixels(10, 40)));
        image.setIndex(1);
        assertTrue(image.loadImage(20, 20));
        assertEquals(2, image.getId().intValue());
        assertEquals(5, image.getWidth());
        assertEquals(20, image.getHeight());
    }

    @Test
    void followsEachSourceDelayRegardlessOfRenderRateAndSkipsLongPauses() throws IOException {
        for (int fps : new int[]{30, 60, 144}) {
            ChatImageFrame<?> image = FileImageHandler.decode(gif(30, 10));
            for (int i = 0; i <= fps * 2; i++) {
                long now = i * 1_000_000_000L / fps;
                image.gifLoop(1.0, now);
                int expected = now % 400_000_000L < 300_000_000L ? 0 : 1;
                assertEquals(expected, image.getIndex());
            }
            image.gifLoop(1.0, 86_400_300_000_000L);
            assertEquals(1, image.getIndex());
        }
    }

    @Test
    void higherRatesShortenEveryFrameIncludingZeroDelayFallback() throws IOException {
        ChatImageFrame<?> image = FileImageHandler.decode(gif(0, 10));
        image.gifLoop(2.0, 0);
        image.gifLoop(2.0, 49_000_000);
        assertEquals(0, image.getIndex());
        image.gifLoop(2.0, 50_000_000);
        assertEquals(1, image.getIndex());
        image.gifLoop(0.5, 249_000_000);
        assertEquals(1, image.getIndex());
        image.gifLoop(0.5, 250_000_000);
        assertEquals(0, image.getIndex());
    }

    @Test
    void rateScalesTheOriginalDelaysAtBothEndsOfTheSlider() throws IOException {
        for (double rate : new double[]{0.1, 0.5, 1.0, 1.5, 2.0, 4.0}) {
            ChatImageFrame<?> image = FileImageHandler.decode(gif(30, 15));
            long first = Math.round(300_000_000 / rate);
            long second = Math.round(150_000_000 / rate);
            image.gifLoop(rate, 0);
            image.gifLoop(rate, first - 1);
            assertEquals(0, image.getIndex());
            image.gifLoop(rate, first);
            assertEquals(1, image.getIndex());
            image.gifLoop(rate, (first + second) * 1_000_000);
            assertEquals(0, image.getIndex());
        }
    }

    @Test
    void releasesAllTexturesExactlyOnceThroughOriginalAdapter() throws IOException {
        ChatImageFrame<?> image = FileImageHandler.decode(gif(30, 10, 20));
        assertEquals(12, image.estimatedBytes());
        image.setIndex(2);
        CLIENT_ADAPTER = null;
        image.release();
        image.release();
        assertEquals(Arrays.asList(1, 2, 3), adapter.released);
        assertEquals(0, image.estimatedBytes());
        assertNull(image.getId());
        assertFalse(image.loadImage(100, 100));
    }

    @Test
    void failedUploadReleasesAlreadyRegisteredFrames() throws IOException {
        adapter.failAt = 2;
        ChatImageFrame<?> image = FileImageHandler.decode(gif(10, 20, 30));
        assertEquals(FILE_LOAD_ERROR, image.getError());
        assertFalse(image.checkLoad());
        assertEquals(Arrays.asList(1), adapter.released);
        assertEquals(2, adapter.uploads);
    }

    @Test
    void rejectsOversizeImagesAndAnimationsBeforeUploading() throws IOException {
        byte[] wide = png(16_385, 1);
        assertThrows(FileTooLargeException.class, () -> FileImageHandler.decode(wide));
        byte[] hugeCanvas = gif(10);
        ByteBuffer.wrap(hugeCanvas).order(ByteOrder.LITTLE_ENDIAN).putShort(6, (short) 5000).putShort(8, (short) 5000);
        assertThrows(FileTooLargeException.class, () -> FileImageHandler.decode(hugeCanvas));
        byte[] tooManyFrames = gif(new int[257]);
        assertThrows(FileTooLargeException.class, () -> FileImageHandler.decode(tooManyFrames));
        assertEquals(0, adapter.uploads);
    }

    @Test
    void rejectsTruncatedHeadersAndReportsUnsupportedFormats() throws IOException {
        assertThrows(IOException.class, () -> FileImageHandler.decode(null));
        for (int length = 0; length < 4; length++) {
            byte[] bytes = new byte[length];
            assertNotNull(FileImageHandler.getPicType(bytes));
            assertThrows(IOException.class, () -> FileImageHandler.decode(bytes));
        }
        assertThrows(IOException.class, () -> FileImageHandler.decode(new byte[]{0, 0, 1, 0}));
        assertThrows(IOException.class, () -> FileImageHandler.decode(new byte[]{'G', 'I', 'F', '8'}));
        assertEquals(IMAGE_TYPE_NOT_SUPPORT, FileImageHandler.decode(new byte[]{'R', 'I', 'F', 'F'}).getError());
        assertEquals(0, adapter.uploads);
    }

    @Test
    void closesCallerStreamOnFailure() {
        class BrokenStream extends InputStream {
            boolean closed;
            @Override public int read() throws IOException { throw new IOException("Interrupted"); }
            @Override public void close() { closed = true; }
        }
        BrokenStream stream = new BrokenStream();
        try {
            FileImageHandler.loadGif(stream, "broken-stream.gif");
            assertTrue(stream.closed);
            assertEquals(0, adapter.uploads);
        } finally {
            ClientStorage.clear();
        }
    }

    @Test
    void decodesOnlyTheFirstIconEntryAndChecksItsBounds() throws IOException {
        byte[] data = png(3, 2);
        ByteBuffer icon = ByteBuffer.allocate(38 + data.length).order(ByteOrder.LITTLE_ENDIAN);
        icon.putShort(2, (short) 1).putShort(4, (short) 2);
        icon.putInt(14, data.length).putInt(18, 38);
        icon.position(38);
        icon.put(data);
        assertEquals(24, FileImageHandler.decode(icon.array()).estimatedBytes());
        icon.putInt(14, Integer.MAX_VALUE);
        assertThrows(IOException.class, () -> FileImageHandler.decode(icon.array()));
        assertEquals(1, adapter.uploads);
    }

    private static BufferedImage pixels(int width, int height) {
        return new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
    }

    private static byte[] png(int width, int height) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(pixels(width, height), "png", output);
        return output.toByteArray();
    }

    /** A 1x1 GIF with a two-color global palette. Frame delays are in hundredths of a second. */
    static byte[] gif(int... delays) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        output.write(new byte[]{'G', 'I', 'F', '8', '9', 'a', 1, 0, 1, 0, -128, 0, 0, 0, 0, 0, -1, -1, -1});
        for (int delay : delays) {
            output.write(new byte[]{0x21, -7, 4, 0, (byte) delay, (byte) (delay >> 8), 0, 0});
            output.write(new byte[]{0x2c, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 0x44, 1, 0});
        }
        output.write(0x3b);
        return output.toByteArray();
    }

    private static final class TestAdapter implements IClientAdapter {
        int uploads;
        int failAt;
        final List<Object> released = new ArrayList<>();

        @Override
        public <T> ChatImageFrame.TextureReader<T> loadTexture(InputStream input) {
            throw new AssertionError("Should upload decoded pixels directly");
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> ChatImageFrame.TextureReader<T> loadTexture(BufferedImage image) throws IOException {
            if (++uploads == failAt) throw new IOException("Upload failed");
            return new ChatImageFrame.TextureReader<>((T) Integer.valueOf(uploads), image.getWidth(), image.getHeight());
        }

        @Override public void releaseTexture(Object id) { released.add(id); }
        @Override public boolean supportsTextureRelease() { return true; }
        @Override public int getTimeOut() { return 5; }
        @Override public void checkCachePath() {}
        @Override public int getMaxFileSize() { return 1024; }
        @Override public <T> T getProcessMessage(int process) { return null; }
    }
}

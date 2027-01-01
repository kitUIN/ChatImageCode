package io.github.kituin.ChatImageCode;

import com.madgag.gif.fmsware.GifDecoder;
import io.github.kituin.ChatImageCode.enums.ChatImageType;
import io.github.kituin.ChatImageCode.exception.FileTooLargeException;
import net.sf.image4j.codec.ico.ICODecoder;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Iterator;

import static io.github.kituin.ChatImageCode.ChatImageFrame.FrameError.*;

public class FileImageHandler {
    private static final int MAX_DIMENSION = 16_384;
    private static final int MAX_PIXELS = 16 * 1024 * 1024;
    private static final int MAX_ANIMATION_PIXELS = 32 * 1024 * 1024;
    private static final int MAX_ANIMATION_FRAMES = 256;

    public static String bytesToHex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(Character.forDigit((value >>> 4) & 15, 16));
            result.append(Character.forDigit(value & 15, 16));
        }
        return result.toString();
    }

    /** PNG historically selects the ImageIO path, including JPEG and BMP. */
    public static ChatImageType getPicType(byte[] bytes) {
        if (bytes == null || bytes.length < 4) return ChatImageType.PNG;
        switch (ByteBuffer.wrap(bytes).getInt()) {
            case 0x47494638: return ChatImageType.GIF;
            case 0x00000100: return ChatImageType.ICO;
            case 0x52494646:
                return bytes.length >= 12 && ByteBuffer.wrap(bytes).getInt(8) == 0x57454250
                        ? ChatImageType.WEBP : ChatImageType.PNG;
            default: return ChatImageType.PNG;
        }
    }

    public static void loadGif(InputStream input, String url) {
        loadFile(input, url);
    }

    public static void loadGif(byte[] bytes, String url) {
        loadFile(bytes, url);
    }

    /** Takes ownership of the stream and closes it before scheduling decoding. */
    public static void loadFile(InputStream input, String url) {
        byte[] bytes;
        try (InputStream source = input) {
            if (source == null) throw new IOException("Missing image stream");
            bytes = ImageLimits.read(source);
        } catch (FileTooLargeException ex) {
            ClientStorage.AddImageError(url, FILE_TOO_LARGE);
            return;
        } catch (IOException ex) {
            ClientStorage.AddImageError(url, FILE_LOAD_ERROR);
            return;
        }
        loadFile(bytes, url);
    }

    public static void loadFile(String url) {
        try {
            loadFile(Files.newInputStream(Paths.get(url)), url);
        } catch (IOException | InvalidPathException | SecurityException ex) {
            ClientStorage.AddImageError(url, FILE_LOAD_ERROR);
        }
    }

    public static void loadFile(byte[] input, String url) {
        ClientStorage.loadBytes(url, input);
    }

    /** Called once per cache load. Only the caller publishes the result. */
    static ChatImageFrame<?> decode(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length < 4) throw new IOException("Truncated image header");
        try {
            switch (getPicType(bytes)) {
                case GIF:
                    return decodeGif(bytes);
                case WEBP:
                    return WebPDecoder.decode(bytes);
                case ICO:
                    return new ChatImageFrame<>(readIcon(bytes));
                default:
                    BufferedImage image = readImage(new ByteArrayInputStream(bytes));
                    return image == null ? new ChatImageFrame<>(IMAGE_TYPE_NOT_SUPPORT) : new ChatImageFrame<>(image);
            }
        } catch (RuntimeException ex) {
            // Some third-party readers report malformed input with unchecked exceptions.
            throw new IOException("Image decode failed", ex);
        }
    }

    static void checkDimensions(int width, int height) throws IOException {
        if (width <= 0 || height <= 0) throw new IOException("Invalid image dimensions");
        if (width > MAX_DIMENSION || height > MAX_DIMENSION || (long) width * height > MAX_PIXELS) {
            throw new FileTooLargeException("Image exceeds the pixel limit");
        }
    }

    static void checkAnimationLimits(int width, int height, int frames) throws FileTooLargeException {
        if (frames > MAX_ANIMATION_FRAMES || (long) width * height * frames > MAX_ANIMATION_PIXELS) {
            throw new FileTooLargeException("Animation exceeds the frame or pixel limit");
        }
    }

    private static BufferedImage readImage(InputStream source) throws IOException {
        try (ImageInputStream input = new MemoryCacheImageInputStream(source)) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return null;
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                checkDimensions(reader.getWidth(0), reader.getHeight(0));
                return reader.read(0);
            } finally {
                reader.dispose();
            }
        }
    }

    /** Only the first icon is displayed. Never let image4j eagerly allocate every variant. */
    private static BufferedImage readIcon(byte[] bytes) throws IOException {
        final int headerSize = 6;
        final int entrySize = 16;
        final int singleHeaderSize = headerSize + entrySize;
        if (bytes.length < singleHeaderSize) throw new IOException("Truncated icon directory");
        ByteBuffer icon = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int count = icon.getShort(4) & 0xffff;
        int size = icon.getInt(14);
        int offset = icon.getInt(18);
        if (count == 0 || offset < headerSize + entrySize * count || size < 8 || offset > bytes.length - size) {
            throw new IOException("Invalid icon directory");
        }

        int format = icon.getInt(offset);
        if (format == 0x474E5089) {
            return readImage(new ByteArrayInputStream(bytes, offset, size));
        }
        if (format != 40 || size < 40) throw new IOException("Unsupported icon bitmap");
        // BITMAPINFOHEADER includes both the color bitmap and its transparency mask.
        checkDimensions(icon.getInt(offset + 4), icon.getInt(offset + 8) / 2);
        byte[] header = Arrays.copyOf(bytes, singleHeaderSize);
        ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).putShort(4, (short) 1).putInt(18, singleHeaderSize);
        try (InputStream first = new SequenceInputStream(new ByteArrayInputStream(header),
                new ByteArrayInputStream(bytes, offset, size))) {
            return ICODecoder.read(first).get(0);
        }
    }

    private static ChatImageFrame<?> decodeGif(byte[] bytes) throws IOException {
        BoundedGifDecoder decoder = new BoundedGifDecoder();
        int status = decoder.read(new ByteArrayInputStream(bytes));
        if (decoder.failure != null) throw decoder.failure;
        if (status != GifDecoder.STATUS_OK || decoder.getFrameCount() == 0) {
            throw new IOException("Invalid or empty GIF");
        }

        ChatImageFrame<Object> first = null;
        boolean complete = false;
        try {
            for (int i = 0; i < decoder.getFrameCount(); i++) {
                ChatImageFrame<Object> frame = new ChatImageFrame<>(decoder.getFrame(i), decoder.getDelay(i));
                if (frame.getId() == null) return frame;
                if (first == null) first = frame;
                else first.append(frame);
            }
            complete = true;
            return first;
        } finally {
            if (!complete && first != null) first.release();
        }
    }

    private static final class BoundedGifDecoder extends GifDecoder {
        private IOException failure;

        @Override
        protected void decodeImageData() {
            // The decoder now knows the subimage size, but has not allocated its pixels
            // or the full composited canvas that it retains for every frame.
            try {
                checkDimensions(width, height);
                checkDimensions(iw, ih);
                checkAnimationLimits(width, height, frameCount + 1);
                if (ix < 0 || iy < 0 || ix + iw > width || iy + ih > height) {
                    throw new IOException("GIF frame exceeds its canvas");
                }
            } catch (IOException ex) {
                failure = ex;
                status = STATUS_FORMAT_ERROR;
                return;
            }
            super.decodeImageData();
        }
    }
}

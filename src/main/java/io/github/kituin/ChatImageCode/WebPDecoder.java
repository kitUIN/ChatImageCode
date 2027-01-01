package io.github.kituin.ChatImageCode;

import com.twelvemonkeys.imageio.plugins.webp.WebPImageReaderSpi;

import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.awt.image.WritableRaster;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static io.github.kituin.ChatImageCode.FileImageHandler.checkAnimationLimits;
import static io.github.kituin.ChatImageCode.FileImageHandler.checkDimensions;

/** TwelveMonkeys decodes the pixels but does not expose the ANMF timing and composition fields. */
final class WebPDecoder {
    private final ByteBuffer data;

    private WebPDecoder(byte[] bytes) {
        data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    static ChatImageFrame<?> decode(byte[] bytes) throws IOException {
        // Do not rely on ImageIO's global provider registry or the game's context class loader.
        try (ImageInputStream input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            ImageReader reader = new WebPImageReaderSpi().createReaderInstance();
            try {
                reader.setInput(input, false, true);
                return new WebPDecoder(bytes).read(reader);
            } finally {
                reader.dispose();
            }
        }
    }

    private ChatImageFrame<?> read(ImageReader reader) throws IOException {
        require(data.getInt(4) == data.limit() - 8 && data.limit() >= 20);
        int start = 12;
        if ("VP8X".equals(tag(start))) {
            require(chunkEnd(start, data.limit()) == 30);
            int width = u24(24) + 1, height = u24(27) + 1;
            checkDimensions(width, height);
            if ((data.get(20) & 2) != 0) return animation(reader, width, height);
            start = 30;
        }
        int width = reader.getWidth(0), height = reader.getHeight(0);
        checkDimensions(width, height);
        int alpha = checkImage(start, data.limit(), width, height);
        return new ChatImageFrame<>(pixels(reader, 0, alpha));
    }

    private ChatImageFrame<?> animation(ImageReader reader, int width, int height) throws IOException {
        List<Frame> frames = new ArrayList<>();
        Color background = null;
        for (int pos = 30, end; pos < data.limit(); pos = end + (end & 1)) {
            end = chunkEnd(pos, data.limit());
            int p = pos + 8;
            switch (tag(pos)) {
                case "ANIM":
                    require(background == null && end - p == 6);
                    background = new Color(data.getInt(p), true);
                    break;
                case "ANMF":
                    require(background != null && end - p >= 16);
                    checkAnimationLimits(width, height, frames.size() + 1);
                    Frame frame = new Frame(p);
                    checkDimensions(frame.width, frame.height);
                    require(frame.x + frame.width <= width && frame.y + frame.height <= height);
                    frame.alpha = checkImage(p + 16, end, frame.width, frame.height);
                    frames.add(frame);
                    break;
            }
        }
        require(!frames.isEmpty());

        BufferedImage canvas = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = canvas.createGraphics();
        ChatImageFrame<Object> first = null;
        boolean complete = false;
        try {
            graphics.setBackground(background);
            graphics.clearRect(0, 0, width, height);
            for (int i = 0; i < frames.size(); i++) {
                Frame frame = frames.get(i);
                graphics.setComposite(frame.replace ? AlphaComposite.Src : AlphaComposite.SrcOver);
                graphics.drawImage(pixels(reader, i, frame.alpha), frame.x, frame.y, null);
                ChatImageFrame<Object> texture = new ChatImageFrame<>(canvas, frame.delay);
                if (texture.getId() == null) return texture;
                if (first == null) first = texture;
                else first.append(texture);
                if (frame.dispose) graphics.clearRect(frame.x, frame.y, frame.width, frame.height);
            }
            complete = true;
            return first;
        } finally {
            graphics.dispose();
            if (!complete && first != null) first.release();
        }
    }

    private final class Frame {
        final int x, y, width, height, delay;
        final boolean replace, dispose;
        int alpha;

        Frame(int p) {
            x = 2 * u24(p);
            y = 2 * u24(p + 3);
            width = 1 + u24(p + 6);
            height = 1 + u24(p + 9);
            delay = u24(p + 12);
            replace = (data.get(p + 15) & 2) != 0;
            dispose = (data.get(p + 15) & 1) != 0;
        }
    }

    /** Check the nested bitstream size too, before the codec allocates pixels from its own header. */
    private int checkImage(int start, int limit, int width, int height) throws IOException {
        boolean found = false;
        int alpha = 0;
        for (int pos = start, end; pos < limit; pos = end + (end & 1)) {
            end = chunkEnd(pos, limit);
            int p = pos + 8;
            switch (tag(pos)) {
                case "VP8 ":
                    require(!found && end - p > 10 && u24(p + 3) == 0x2a019d && (data.get(p) & 1) == 0);
                    require((data.getShort(p + 6) & 0x3fff) == width && (data.getShort(p + 8) & 0x3fff) == height);
                    found = true;
                    break;
                case "VP8L":
                    require(!found && alpha == 0 && end - p > 5 && data.get(p) == 0x2f);
                    int bits = data.getInt(p + 1);
                    require((bits & 0x3fff) + 1 == width && ((bits >>> 14) & 0x3fff) + 1 == height);
                    found = true;
                    break;
                case "ALPH":
                    require(!found && alpha == 0 && end - p > 1);
                    int compression = data.get(p) & 3;
                    require(compression == 1 || (compression == 0 && end - p == 1 + width * height));
                    alpha = p;
                    break;
            }
        }
        require(found);
        return alpha;
    }

    private BufferedImage pixels(ImageReader reader, int index, int alpha) throws IOException {
        BufferedImage image = reader.read(index);
        // TwelveMonkeys 3.15.3 fills uncompressed ALPH planes with opaque pixels.
        if (alpha == 0 || (data.get(alpha) & 3) != 0) return image;
        WritableRaster raster = image.getAlphaRaster();
        require(raster != null);
        int filter = (data.get(alpha) >>> 2) & 3;
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                int predictor = 0;
                if (filter != 0) {
                    int left = x == 0 ? 0 : raster.getSample(x - 1, y, 0);
                    int above = y == 0 ? 0 : raster.getSample(x, y - 1, 0);
                    if (x == 0) predictor = above;
                    else if (y == 0 || filter == 1) predictor = left;
                    else if (filter == 2) predictor = above;
                    else predictor = Math.max(0, Math.min(255, left + above - raster.getSample(x - 1, y - 1, 0)));
                }
                raster.setSample(x, y, 0, (predictor + data.get(++alpha)) & 255);
            }
        }
        return image;
    }

    private int chunkEnd(int pos, int limit) throws IOException {
        require(limit - pos >= 8);
        int size = data.getInt(pos + 4);
        require(size >= 0 && size <= limit - pos - 8 - (size & 1));
        return pos + 8 + size;
    }

    private int u24(int pos) {
        return (data.getShort(pos) & 65535) | ((data.get(pos + 2) & 255) << 16);
    }

    private String tag(int pos) {
        return new String(data.array(), pos, 4, StandardCharsets.US_ASCII);
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("Invalid WebP container");
    }
}

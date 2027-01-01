package io.github.kituin.ChatImageCode.protocol;

import java.lang.reflect.Method;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import static io.github.kituin.ChatImageCode.protocol.Frame.*;

/** Optional zstd-jni integration. A missing or unloadable native library disables the bit. */
final class ZstdProvider {
    static final ZstdProvider INSTANCE = load();
    private final Method compress;
    private final Method decompress;

    private ZstdProvider() throws ReflectiveOperationException {
        Class<?> zstd = Class.forName("com.github.luben.zstd.Zstd");
        compress = zstd.getMethod("compressByteArray", byte[].class, int.class, int.class,
                byte[].class, int.class, int.class, int.class, boolean.class);
        decompress = zstd.getMethod("decompressByteArray", byte[].class, int.class, int.class,
                byte[].class, int.class, int.class);
    }

    private static ZstdProvider load() {
        try {
            ZstdProvider provider = new ZstdProvider();
            byte[] sample = new byte[1024];
            Arrays.fill(sample, (byte) 0x5a);
            byte[] buffer = new byte[sample.length];
            int count = provider.compress(sample, buffer);
            if (count > 0 && count < sample.length
                    && Arrays.equals(sample, provider.unpack(Arrays.copyOf(buffer, count), sample.length))) {
                return provider;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            // Optional. Never advertise a library without a successful round trip.
        }
        return null;
    }

    int compress(byte[] raw, byte[] out) {
        try {
            long count = (long) compress.invoke(null, out, 0, out.length, raw, 0, raw.length, 1, true);
            return count > 0 && count < raw.length ? (int) count : 0;
        } catch (ReflectiveOperationException failed) {
            return 0;
        }
    }

    byte[] unpack(byte[] input, int rawLen) {
        checkFrame(input, rawLen);
        byte[] out = new byte[rawLen];
        try {
            long count = (long) decompress.invoke(null, out, 0, rawLen, input, 0, input.length);
            if (count != rawLen) throw new Invalid(INTEGRITY_FAILED);
            return out;
        } catch (ReflectiveOperationException | LinkageError invalid) {
            throw new Invalid(INTEGRITY_FAILED);
        }
    }

    /**
     * The native one-shot decoder can consume several concatenated frames. Inspect
     * the frame and block headers first, including the window before native code runs.
     */
    static void checkFrame(byte[] input, int rawLen) {
        ByteBuffer in = ByteBuffer.wrap(input).order(ByteOrder.LITTLE_ENDIAN);
        try {
            if (in.getInt() != 0xfd2fb528) throw new Invalid(INTEGRITY_FAILED);
            int descriptor = in.get() & 255;
            // No reserved/unused bits or dictionary ID. A single segment's window
            // equals its declared content size. Otherwise 0x38 denotes 128 KiB.
            if ((descriptor & 0x1b) != 0) throw new Invalid(INTEGRITY_FAILED);
            boolean single = (descriptor & 32) != 0;
            int window = rawLen;
            if (!single) {
                int descriptorByte = in.get() & 255;
                if (descriptorByte > 0x38) throw new Invalid(INTEGRITY_FAILED);
                int base = 1024 << (descriptorByte >>> 3);
                window = base + (base >>> 3) * (descriptorByte & 7);
            }
            long contentSize;
            switch (descriptor >>> 6) {
                case 0: contentSize = single ? in.get() & 255 : rawLen; break;
                case 1: contentSize = (in.getShort() & 65535) + 256; break;
                case 2: contentSize = in.getInt(); break;
                default: contentSize = in.getLong(); break;
            }
            if (contentSize != rawLen) throw new Invalid(INTEGRITY_FAILED);

            boolean last;
            int remainingRaw = rawLen;
            do {
                int header = (in.getShort() & 65535) | ((in.get() & 255) << 16);
                last = (header & 1) != 0;
                int type = (header >>> 1) & 3;
                // One-shot native decoders may accept a block larger than the frame window.
                // An RLE block's declared size is its expanded length, despite using one byte.
                int declared = header >>> 3;
                if (type == 3 || declared > window) throw new Invalid(INTEGRITY_FAILED);
                if (type != 2) remainingRaw -= declared;
                int length = type == 1 ? 1 : declared;
                if (remainingRaw < 0 || length > in.remaining()) throw new Invalid(INTEGRITY_FAILED);
                in.position(in.position() + length);
            } while (!last);
            // The native decoder verifies the optional content checksum.
            if (in.remaining() != ((descriptor & 4) == 0 ? 0 : 4)) throw new Invalid(INTEGRITY_FAILED);
        } catch (BufferUnderflowException invalid) {
            throw new Invalid(INTEGRITY_FAILED);
        }
    }
}

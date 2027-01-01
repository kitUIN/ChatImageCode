package io.github.kituin.ChatImageCode.protocol;

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import static io.github.kituin.ChatImageCode.protocol.Frame.*;

/** Bounded, independent compression members. Only called by attachment workers. */
final class ChunkCompression {
    private static final byte[] GZIP_HEADER = {31, (byte) 139, 8, 0, 0, 0, 0, 0, 4, (byte) 255};
    private static final int GZIP_FEATURE = checkGzip() ? GZIP : 0;

    private ChunkCompression() {
    }

    static int available() {
        return GZIP_FEATURE | (ZstdProvider.INSTANCE == null ? 0 : ZSTD);
    }

    private static boolean checkGzip() {
        try {
            byte[] sample = new byte[1024];
            Arrays.fill(sample, (byte) 0x5a);
            byte[] output = new byte[sample.length];
            int count = gzip(sample, output);
            return count > 0 && count < sample.length
                    && Arrays.equals(sample, gunzip(Arrays.copyOf(output, count), sample.length));
        } catch (RuntimeException | LinkageError unavailable) {
            return false;
        }
    }

    static void compress(Frame frame, int features) {
        byte[] raw = frame.payload;
        if (raw.length < 1024 || (features & (GZIP | ZSTD)) == 0) return;
        boolean zstd = (features & ZSTD) != 0 && ZstdProvider.INSTANCE != null;
        if (!zstd && (features & GZIP_FEATURE) == 0) return;
        byte[] compressed = new byte[raw.length];
        int size;
        try {
            size = zstd ? ZstdProvider.INSTANCE.compress(raw, compressed) : gzip(raw, compressed);
        } catch (RuntimeException | LinkageError failed) {
            return;
        }
        if (size > 0 && raw.length - size >= Math.max(64, (raw.length + 19) / 20)) {
            frame.codec = zstd ? ZSTD : GZIP;
            frame.payload = Arrays.copyOf(compressed, size);
        }
    }

    static byte[] unpack(int codec, byte[] payload, int rawLen) {
        if (codec == RAW) return payload;
        if (codec == GZIP && GZIP_FEATURE != 0) return gunzip(payload, rawLen);
        if (codec == ZSTD && ZstdProvider.INSTANCE != null) return ZstdProvider.INSTANCE.unpack(payload, rawLen);
        throw new Invalid(UNSUPPORTED_CODEC);
    }

    private static int gzip(byte[] raw, byte[] output) {
        ByteBuffer member = ByteBuffer.wrap(output).order(ByteOrder.LITTLE_ENDIAN);
        member.put(GZIP_HEADER);
        Deflater deflater = new Deflater(Deflater.BEST_SPEED, true);
        try {
            deflater.setInput(raw);
            deflater.finish();
            int count = deflater.deflate(output, member.position(), member.remaining() - 8);
            if (!deflater.finished()) return 0;
            member.position(member.position() + count);
        } finally {
            deflater.end();
        }
        member.putInt(crc(raw, raw.length)).putInt(raw.length);
        return member.position();
    }

    // GZIPInputStream transparently accepts concatenated members. Locate and verify
    // the trailer ourselves so that only one member consumes the entire payload.
    private static byte[] gunzip(byte[] input, int rawLen) {
        ByteBuffer in = ByteBuffer.wrap(input).order(ByteOrder.LITTLE_ENDIAN);
        Inflater inflater = new Inflater(true);
        try {
            if (in.getShort() != (short) 0x8b1f || in.get() != 8) throw new Invalid(INTEGRITY_FAILED);
            int flags = in.get() & 255;
            if ((flags & 0xe0) != 0 || in.remaining() < 14) throw new Invalid(INTEGRITY_FAILED);
            in.position(10);
            if ((flags & 4) != 0) {
                int extra = in.getShort() & 65535;
                if (extra > in.remaining()) throw new Invalid(INTEGRITY_FAILED);
                in.position(in.position() + extra);
            }
            if ((flags & 8) != 0) skipString(in);
            if ((flags & 16) != 0) skipString(in);
            if ((flags & 2) != 0 && (short) crc(input, in.position()) != in.getShort()) {
                throw new Invalid(INTEGRITY_FAILED);
            }
            if (in.remaining() <= 8 || in.getInt(input.length - 4) != rawLen) throw new Invalid(INTEGRITY_FAILED);
            inflater.setInput(input, in.position(), in.remaining());
            byte[] raw = new byte[rawLen];
            if (inflater.inflate(raw) != rawLen || !inflater.finished() || inflater.getRemaining() != 8
                    || crc(raw, rawLen) != in.getInt(input.length - 8)) {
                throw new Invalid(INTEGRITY_FAILED);
            }
            return raw;
        } catch (DataFormatException | BufferUnderflowException invalid) {
            throw new Invalid(INTEGRITY_FAILED);
        } finally {
            inflater.end();
        }
    }

    private static void skipString(ByteBuffer in) {
        while (in.get() != 0) {
            // Gzip file name and comment are NUL-terminated.
        }
    }

    private static int crc(byte[] bytes, int length) {
        CRC32 crc = new CRC32();
        crc.update(bytes, 0, length);
        return (int) crc.getValue();
    }
}

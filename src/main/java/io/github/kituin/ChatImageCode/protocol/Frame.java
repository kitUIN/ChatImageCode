package io.github.kituin.ChatImageCode.protocol;

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * One V2 custom payload, without a loader discriminator or a length prefix.
 * Fields are local to the frame. Only the fields for its type go on the wire.
 */
public final class Frame {
    public static final int VERSION = 2;
    public static final int HELLO = 0x01, WELCOME = 0x02;
    public static final int PUT = 0x10, ACCEPT = 0x11, STORED = 0x12, GET = 0x13, META = 0x14;
    public static final int RESUME_PUT = 0x15, RESUME_GET = 0x16;
    public static final int DATA = 0x20, ACK = 0x21, FIN = 0x22, NACK = 0x23, RECEIVED = 0x24;
    public static final int CANCEL = 0x30, ERROR = 0x31;

    // The compression codec numbers also serve as their respective feature bits.
    public static final int RAW = 0, GZIP = 1, ZSTD = 2, REUSE = 4, RESUME = 8;
    /** HELLO advertises the client's receive limit and WELCOME the server's upload limit. */
    public static final int DIRECTIONAL_LIMITS = 16;
    private static final int FEATURES = GZIP | ZSTD | REUSE | RESUME | DIRECTIONAL_LIMITS;
    public static final int MAX_FRAME = 30000, MAX_FILE = 16 * 1024 * 1024;
    public static final int MIN_CHUNK = 4096, MAX_CHUNK = 24576, MAX_CHUNKS = 4096, MAX_WINDOW = 32;
    public static final int UNSUPPORTED_VERSION = 1, INVALID_FRAME = 2, LIMIT_EXCEEDED = 3, BUSY = 4;
    public static final int UNAVAILABLE = 5, INTEGRITY_FAILED = 6, TIMEOUT = 7, UNSUPPORTED_CODEC = 8;
    public static final int RESUME_REJECTED = 9, UNSUPPORTED_IMAGE = 10, STORAGE_ERROR = 11;
    public static final UUID ZERO = new UUID(0, 0);
    private static final String[] EXTENSIONS = {"", "png", "jpg", "jpeg", "gif", "bmp", "ico", "jfif", "webp"};
    private static final Pattern REF = Pattern.compile("ci://[0-9a-f]{32}\\.[a-z]{3,4}");

    public final int type;
    public final UUID id;
    public int minor, features, maxFile, maxChunk, window;
    public int size, ext, chunkSize, start, ttlSeconds;
    public byte[] hash, token;
    public String ref;
    public int index, codec, rawLen, next;
    public byte[] payload;
    public int[] missing;
    public int reason, code, retryAfterMs;

    public Frame(int type, UUID id) {
        this.type = type;
        this.id = id;
    }

    public static final class Invalid extends IllegalArgumentException {
        public final int code;

        public Invalid(int code) {
            super("V2 error " + code);
            this.code = code;
        }
    }

    private static void require(boolean valid) {
        if (!valid) throw new Invalid(INVALID_FRAME);
    }

    public static int codecs() {
        return ChunkCompression.available();
    }

    public static Frame hello(int features, int maxFile, int maxChunk, int window) {
        Frame hello = new Frame(HELLO, ZERO);
        hello.features = features;
        hello.maxFile = maxFile;
        hello.maxChunk = maxChunk;
        hello.window = window;
        hello.validate();
        return hello;
    }

    /** Called on the received HELLO with the server's local limits. */
    public Frame welcome(Frame serverHello) {
        require(type == HELLO && serverHello.type == HELLO);
        validate();
        serverHello.validate();
        Frame result = new Frame(WELCOME, ZERO);
        result.features = features & serverHello.features & FEATURES;
        result.maxFile = (result.features & DIRECTIONAL_LIMITS) != 0
                ? serverHello.maxFile : Math.min(maxFile, serverHello.maxFile);
        result.maxChunk = Math.min(maxChunk, serverHello.maxChunk);
        result.window = Math.min(window, serverHello.window);
        return result;
    }

    public void checkWelcome(Frame hello) {
        require(type == WELCOME && hello.type == HELLO);
        validate();
        require((features & ~hello.features) == 0
                && ((features & DIRECTIONAL_LIMITS) != 0 || maxFile <= hello.maxFile)
                && maxChunk <= hello.maxChunk && window <= hello.window);
    }

    public static Frame error(UUID id, int code, int retryAfterMs) {
        Frame frame = new Frame(ERROR, id);
        frame.code = code;
        frame.retryAfterMs = retryAfterMs;
        return frame;
    }

    /** The caller must not mutate raw until the returned frame has been encoded. */
    public static Frame data(UUID id, int index, byte[] raw, int features) {
        require(raw != null && raw.length > 0 && raw.length <= MAX_CHUNK);
        Frame frame = new Frame(DATA, id);
        frame.index = index;
        frame.rawLen = raw.length;
        frame.payload = raw;
        frame.validate();
        ChunkCompression.compress(frame, features);
        return frame;
    }

    /** Check offset, expected length and receive window before calling this on a worker. */
    public byte[] unpack(int features) {
        require(type == DATA);
        validate();
        checkFeatures(features);
        return ChunkCompression.unpack(codec, payload, rawLen);
    }

    public void checkFeatures(int features) {
        if (type == DATA && codec != RAW && (features & codec) == 0) throw new Invalid(UNSUPPORTED_CODEC);
        if (type == ACCEPT) require((token != null) == ((features & RESUME) != 0));
        if (type == META && (features & RESUME) == 0) require(start == 0);
        if ((type == RESUME_PUT || type == RESUME_GET) && (features & RESUME) == 0) {
            throw new Invalid(RESUME_REJECTED);
        }
    }

    /** Direction of the shared transfer frames also depends on the active task. */
    public void checkDirection(boolean fromClient) {
        switch (type) {
            case HELLO: case PUT: case GET: case RESUME_PUT: case RESUME_GET: case RECEIVED:
                require(fromClient);
                break;
            case WELCOME: case ACCEPT: case STORED: case META:
                require(!fromClient);
                break;
            case DATA: case FIN: case ACK: case NACK: case CANCEL: case ERROR:
                break;
            default:
                throw new Invalid(INVALID_FRAME);
        }
    }

    public static int chunks(int size, int chunkSize) {
        checkSize(size);
        checkChunkSize(chunkSize);
        int count = 1 + (size - 1) / chunkSize;
        if (count > MAX_CHUNKS) throw new Invalid(LIMIT_EXCEEDED);
        return count;
    }

    public static int ext(String name) {
        if (name == null) throw new Invalid(UNSUPPORTED_IMAGE);
        String suffix = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        for (int i = 1; i < EXTENSIONS.length; i++) {
            if (EXTENSIONS[i].equals(suffix)) return i;
        }
        throw new Invalid(UNSUPPORTED_IMAGE);
    }

    public static String ref(UUID attachment, int ext) {
        checkExt(ext);
        return "ci://" + attachment.toString().replace("-", "") + "." + EXTENSIONS[ext];
    }

    private static void checkSize(int size) {
        if (size < 1 || size > MAX_FILE) throw new Invalid(LIMIT_EXCEEDED);
    }

    private static void checkChunkSize(int size) {
        if (size < MIN_CHUNK || size > MAX_CHUNK) throw new Invalid(LIMIT_EXCEEDED);
    }

    private static void checkExt(int ext) {
        if (ext < 1 || ext >= EXTENSIONS.length) throw new Invalid(UNSUPPORTED_IMAGE);
    }

    private void validateData(int wireLen) {
        require(index >= 0 && index < MAX_CHUNKS && rawLen > 0 && rawLen <= MAX_CHUNK);
        if (codec != RAW && codec != GZIP && codec != ZSTD) throw new Invalid(UNSUPPORTED_CODEC);
        require(wireLen > 0 && (codec == RAW ? wireLen == rawLen : wireLen < rawLen));
    }

    private void validateId() {
        require(id != null && (type == ERROR || ZERO.equals(id) == (type == HELLO || type == WELCOME)));
    }

    private void validate() {
        validateId();
        switch (type) {
            case HELLO: case WELCOME:
                if (minor != 0) throw new Invalid(UNSUPPORTED_VERSION);
                require((features & ~255) == 0 && (type == HELLO || (features & ~FEATURES) == 0));
                checkSize(maxFile);
                checkChunkSize(maxChunk);
                require(window >= 1 && window <= MAX_WINDOW);
                break;
            case PUT: case RESUME_PUT:
                checkSize(size);
                checkExt(ext);
                require(hash != null && hash.length == 32);
                if (type == RESUME_PUT) {
                    require(token != null && token.length == 32);
                    checkChunkSize(chunkSize);
                }
                break;
            case GET: case RESUME_GET: case META: case STORED:
                require(ref != null && REF.matcher(ref).matches());
                ext(ref);
                if (type != GET) require(hash != null && hash.length == 32);
                if (type == STORED || type == META) checkSize(size);
                if (type == STORED) require(ttlSeconds >= 0);
                if (type == META || type == RESUME_GET) {
                    checkChunkSize(chunkSize);
                    require(start >= 0 && start <= (type == META ? chunks(size, chunkSize) : MAX_CHUNKS));
                }
                break;
            case ACCEPT:
                checkChunkSize(chunkSize);
                require(start >= 0 && start <= MAX_CHUNKS && (token == null ? start == 0 : token.length == 32));
                break;
            case DATA:
                require(payload != null);
                validateData(payload.length);
                break;
            case ACK:
                require(next >= 0 && next <= MAX_CHUNKS);
                break;
            case NACK:
                require(missing != null && missing.length >= 1 && missing.length <= MAX_WINDOW);
                int previous = -1;
                for (int n : missing) {
                    require(n > previous && n < MAX_CHUNKS);
                    previous = n;
                }
                break;
            case CANCEL:
                require(reason >= 0 && reason <= 2);
                break;
            case ERROR:
                require(code >= UNSUPPORTED_VERSION && code <= STORAGE_ERROR && retryAfterMs >= 0);
                break;
            case FIN: case RECEIVED:
                break;
            default:
                throw new Invalid(INVALID_FRAME);
        }
    }

    /** Extract only the transfer identifier to abort an active task after a decode error. */
    public static UUID peekId(byte[] wire) {
        return wire == null || wire.length < 18 ? null : readId(ByteBuffer.wrap(wire, 2, 16));
    }

    public static Frame decode(byte[] wire) {
        return decode(wire, null);
    }

    static Frame decode(byte[] wire, Consumer<Frame> checkData) {
        require(wire != null && wire.length >= 18 && wire.length <= MAX_FRAME);
        ByteBuffer in = ByteBuffer.wrap(wire);
        if (u8(in) != VERSION) throw new Invalid(UNSUPPORTED_VERSION);
        Frame frame = new Frame(u8(in), readId(in));
        frame.validateId(); // Reject invalid identifiers before copying a DATA payload.
        try {
            frame.readBody(in, checkData);
        } catch (BufferUnderflowException e) {
            throw new Invalid(INVALID_FRAME);
        }
        require(!in.hasRemaining());
        frame.validate();
        return frame;
    }

    private void readBody(ByteBuffer in, Consumer<Frame> checkData) {
        switch (type) {
            case HELLO: case WELCOME:
                minor = u8(in);
                features = u8(in);
                maxFile = readV(in);
                maxChunk = readV(in);
                window = readV(in);
                break;
            case PUT: case RESUME_PUT:
                if (type == RESUME_PUT) token = bytes(in, 32);
                size = readV(in);
                ext = u8(in);
                hash = bytes(in, 32);
                if (type == RESUME_PUT) chunkSize = readV(in);
                break;
            case ACCEPT:
                chunkSize = readV(in);
                start = readV(in);
                if (in.hasRemaining()) token = bytes(in, 32);
                break;
            case STORED: case GET: case META: case RESUME_GET:
                ref = ref(readId(in), u8(in));
                if (type == GET) break;
                if (type != RESUME_GET) size = readV(in);
                hash = bytes(in, 32);
                if (type == STORED) {
                    ttlSeconds = readV(in);
                } else {
                    chunkSize = readV(in);
                    start = readV(in);
                }
                break;
            case DATA:
                index = readV(in);
                codec = u8(in);
                rawLen = readV(in);
                int wireLen = readV(in);
                validateData(wireLen);
                require(in.remaining() == wireLen);
                if (checkData != null) checkData.accept(this);
                payload = bytes(in, wireLen);
                break;
            case ACK:
                next = readV(in);
                break;
            case NACK:
                int count = readV(in);
                require(count > 0 && count <= MAX_WINDOW);
                missing = new int[count];
                for (int i = 0; i < count; i++) missing[i] = readV(in);
                break;
            case CANCEL:
                reason = u8(in);
                break;
            case ERROR:
                code = readV(in);
                retryAfterMs = readV(in);
                break;
            case FIN: case RECEIVED:
                break;
            default:
                throw new Invalid(INVALID_FRAME);
        }
    }

    public byte[] encode() {
        validate();
        // All control frames fit in 128 bytes. Size DATA exactly to avoid copying its payload twice.
        int capacity = type == DATA ? 19 + length(index) + length(rawLen) + length(payload.length) + payload.length : 128;
        ByteBuffer out = ByteBuffer.allocate(capacity);
        out.put((byte) VERSION).put((byte) type);
        writeId(out, id);
        switch (type) {
            case HELLO: case WELCOME:
                out.put((byte) minor).put((byte) features);
                writeV(out, maxFile);
                writeV(out, maxChunk);
                writeV(out, window);
                break;
            case PUT: case RESUME_PUT:
                if (type == RESUME_PUT) out.put(token);
                writeV(out, size);
                out.put((byte) ext).put(hash);
                if (type == RESUME_PUT) writeV(out, chunkSize);
                break;
            case ACCEPT:
                writeV(out, chunkSize);
                writeV(out, start);
                if (token != null) out.put(token);
                break;
            case STORED: case GET: case META: case RESUME_GET:
                String hex = ref.substring(5, 37);
                UUID attachment = new UUID(Long.parseUnsignedLong(hex.substring(0, 16), 16),
                        Long.parseUnsignedLong(hex.substring(16), 16));
                writeId(out, attachment);
                out.put((byte) ext(ref));
                if (type == GET) break;
                if (type != RESUME_GET) writeV(out, size);
                out.put(hash);
                if (type == STORED) {
                    writeV(out, ttlSeconds);
                } else {
                    writeV(out, chunkSize);
                    writeV(out, start);
                }
                break;
            case DATA:
                writeV(out, index);
                out.put((byte) codec);
                writeV(out, rawLen);
                writeV(out, payload.length);
                out.put(payload);
                break;
            case ACK:
                writeV(out, next);
                break;
            case NACK:
                writeV(out, missing.length);
                for (int n : missing) writeV(out, n);
                break;
            case CANCEL:
                out.put((byte) reason);
                break;
            case ERROR:
                writeV(out, code);
                writeV(out, retryAfterMs);
                break;
            case FIN: case RECEIVED:
                break;
            default:
                throw new Invalid(INVALID_FRAME);
        }
        return out.hasRemaining() ? Arrays.copyOf(out.array(), out.position()) : out.array();
    }

    private static int u8(ByteBuffer in) {
        return in.get() & 255;
    }

    private static UUID readId(ByteBuffer in) {
        return new UUID(in.getLong(), in.getLong());
    }

    private static void writeId(ByteBuffer out, UUID id) {
        out.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
    }

    private static byte[] bytes(ByteBuffer in, int count) {
        require(count <= in.remaining());
        byte[] value = new byte[count];
        in.get(value);
        return value;
    }

    private static int readV(ByteBuffer in) {
        int value = 0;
        for (int shift = 0; shift <= 28; shift += 7) {
            int b = u8(in);
            if (shift == 28) require(b <= 7);
            value |= (b & 127) << shift;
            if (b < 128) {
                require(shift == 0 || b != 0);
                return value;
            }
        }
        throw new Invalid(INVALID_FRAME);
    }

    private static void writeV(ByteBuffer out, int value) {
        require(value >= 0);
        while (value >= 128) {
            out.put((byte) (value | 128));
            value >>>= 7;
        }
        out.put((byte) value);
    }

    private static int length(int value) {
        return value < 128 ? 1 : value < 16384 ? 2 : 3; // DATA fields are at most MAX_CHUNK.
    }
}

package io.github.kituin.ChatImageCode.protocol;

import java.io.EOFException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;

import static io.github.kituin.ChatImageCode.protocol.Frame.*;

/** Inspect only headers. The server never invokes a pixel decoder or allocates a canvas. */
final class ImageHeader {
    private ImageHeader() {}

    static void check(Path file, int ext) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(file.toFile(), "r")) {
            int magic = in.readInt();
            switch (ext) {
                case 1:
                    require(magic == 0x89504e47 && in.readInt() == 0x0d0a1a0a
                            && in.readInt() == 13 && in.readInt() == 0x49484452);
                    dimensions(in.readInt(), in.readInt());
                    break;
                case 2: case 3: case 7:
                    require(magic >>> 16 == 0xffd8);
                    in.seek(2);
                    jpeg(in);
                    break;
                case 4:
                    require(magic == 0x47494638);
                    int version = in.readUnsignedShort();
                    require(version == 0x3961 || version == 0x3761);
                    dimensions(le16(in), le16(in));
                    break;
                case 5:
                    require(magic >>> 16 == 0x424d);
                    in.seek(14);
                    int header = le32(in);
                    if (header == 12) dimensions(le16(in), le16(in));
                    else {
                        require(header >= 40);
                        dimensions(le32(in), Math.abs(le32(in)));
                    }
                    break;
                case 6:
                    require(magic == 0x00000100);
                    int count = le16(in);
                    in.seek(14);
                    int length = le32(in), offset = le32(in);
                    require(count > 0 && offset >= 6 + 16 * count && length >= 8 && offset <= in.length() - length);
                    in.seek(offset);
                    int kind = in.readInt();
                    if (kind == 0x89504e47) {
                        in.seek(offset + 16L);
                        dimensions(in.readInt(), in.readInt());
                    } else {
                        require(kind == 0x28000000);
                        dimensions(le32(in), le32(in) / 2);
                    }
                    break;
                case 8:
                    require(magic == 0x52494646 && le32(in) == in.length() - 8 && in.readInt() == 0x57454250);
                    int format = in.readInt();
                    in.seek(20);
                    if (format == 0x56503858) {
                        in.skipBytes(4);
                        dimensions(1 + le24(in), 1 + le24(in));
                    } else if (format == 0x5650384c) {
                        require(in.readUnsignedByte() == 0x2f);
                        int bits = le32(in);
                        dimensions(1 + (bits & 16383), 1 + ((bits >> 14) & 16383));
                    } else {
                        require(format == 0x56503820);
                        in.skipBytes(3);
                        require(in.readUnsignedShort() == 0x9d01 && in.readUnsignedByte() == 0x2a);
                        dimensions(le16(in) & 16383, le16(in) & 16383);
                    }
                    break;
                default: throw new Invalid(UNSUPPORTED_IMAGE);
            }
        } catch (EOFException truncated) {
            throw new Invalid(UNSUPPORTED_IMAGE);
        }
    }

    private static void jpeg(RandomAccessFile in) throws IOException {
        for (int segments = 0; segments < 512; segments++) {
            require(in.readUnsignedByte() == 255);
            int marker = in.readUnsignedByte();
            if (marker == 255) {
                in.seek(in.getFilePointer() - 1);
                continue;
            }
            require(marker != 0xda && marker != 0xd9);
            int size = in.readUnsignedShort();
            require(size >= 2 && in.getFilePointer() + size - 2 <= in.length());
            if (marker >= 0xc0 && marker <= 0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc) {
                require(size >= 8);
                in.readUnsignedByte();
                int height = in.readUnsignedShort();
                dimensions(in.readUnsignedShort(), height);
                return;
            }
            in.seek(in.getFilePointer() + size - 2);
        }
        throw new Invalid(UNSUPPORTED_IMAGE);
    }

    private static int le16(RandomAccessFile in) throws IOException {
        return Short.reverseBytes(in.readShort()) & 65535;
    }

    private static int le24(RandomAccessFile in) throws IOException {
        return le16(in) | (in.readUnsignedByte() << 16);
    }

    private static int le32(RandomAccessFile in) throws IOException {
        return Integer.reverseBytes(in.readInt());
    }

    private static void dimensions(int w, int h) {
        require(w > 0 && h > 0 && w <= 16384 && h <= 16384 && (long) w * h <= 16 * 1024 * 1024);
    }

    private static void require(boolean valid) {
        if (!valid) throw new Invalid(UNSUPPORTED_IMAGE);
    }
}

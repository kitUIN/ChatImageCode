package io.github.kituin.ChatImageCode;

import io.github.kituin.ChatImageCode.exception.FileTooLargeException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** Encoded image limits shared by downloads, local reads and file transfers. */
public final class ImageLimits {
    private ImageLimits() {
    }

    public static long maxBytes() {
        IClientAdapter adapter = ChatImageCodeInstance.CLIENT_ADAPTER;
        int limit = adapter == null ? ChatImageConfig.DEFAULT_MAX_FILE_KIB : adapter.getMaxFileSize();
        if (limit <= 0) limit = ChatImageConfig.DEFAULT_MAX_FILE_KIB;
        return Math.min(limit * 1024L, Integer.MAX_VALUE - 8L);
    }

    /** Read to EOF, enforcing the limit even when no length was provided. Caller owns the stream. */
    public static byte[] read(InputStream input) throws IOException {
        return read(input, maxBytes());
    }

    static byte[] read(InputStream input, long limit) throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (count > limit - result.size()) throw new FileTooLargeException("Image exceeds byte limit");
            result.write(buffer, 0, count);
        }
        return result.toByteArray();
    }
}

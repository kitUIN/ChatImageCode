package io.github.kituin.ChatImageCode;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.Set;

/**
 * Session-local encoded bytes. Files have opaque names and never depend on
 * a sender's path. Full storage pins a texture instead of losing the last copy.
 */
final class ImageOriginals {
    private long memoryUsed;
    private long diskUsed;
    private long memoryLimit;
    private long diskLimit;
    private Path directory;
    private final Set<Path> files = new HashSet<>();
    private Thread cleanup;

    synchronized void configure(ChatImageConfig config) {
        memoryLimit = config.maxMemoryMB * 1024L * 1024;
        diskLimit = config.diskCacheEnabled ? config.maxDiskCacheMB * 1024L * 1024 : 0;
        directory = Paths.get(config.cachePath).resolve("history");
    }

    static byte[] read(Path file, int length) throws IOException {
        byte[] bytes = new byte[length];
        try (DataInputStream input = new DataInputStream(Files.newInputStream(file))) {
            input.readFully(bytes);
            if (input.read() != -1) throw new IOException("Unexpected history length");
        }
        return bytes;
    }

    synchronized Source save(Path verified, int length) throws IOException {
        if (length <= memoryLimit - memoryUsed) {
            byte[] bytes = read(verified, length);
            memoryUsed += length;
            return new Source(bytes, null, length);
        }
        if (length > diskLimit - diskUsed) return null;
        Path file = null;
        try {
            file = createFile();
            Files.copy(verified, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            diskUsed += length;
            return new Source(null, file, length);
        } catch (IOException | SecurityException | IllegalStateException failure) {
            if (file != null) remove(file);
            return null;
        }
    }

    /** Ownership of bytes transfers to the store. No I/O while holding the image cache lock. */
    synchronized Source save(byte[] bytes) {
        if (bytes.length <= memoryLimit - memoryUsed) {
            memoryUsed += bytes.length;
            return new Source(bytes, null, bytes.length);
        }
        if (bytes.length > diskLimit - diskUsed) return null;
        Path file = null;
        try {
            file = createFile();
            Files.write(file, bytes);
            diskUsed += bytes.length;
            return new Source(null, file, bytes.length);
        } catch (IOException | SecurityException | IllegalStateException failure) {
            if (file != null) remove(file);
            ChatImageCodeInstance.warn("Cannot store image history, retaining texture", failure);
            return null;
        }
    }

    // Track only this session's files. File.deleteOnExit would retain every path
    // for the entire JVM lifetime, even after a normal disconnect deleted it.
    private Path createFile() throws IOException {
        Files.createDirectories(directory);
        Path file = Files.createTempFile(directory, "image-", ".bin");
        if (cleanup == null) {
            Thread hook = new Thread(this::shutdown, "ChatImage history cleanup");
            try {
                Runtime.getRuntime().addShutdownHook(hook);
                cleanup = hook;
            } catch (SecurityException | IllegalStateException unavailable) {
                delete(file);
                throw unavailable;
            }
        }
        files.add(file);
        return file;
    }

    private synchronized void shutdown() {
        files.forEach(ImageOriginals::delete);
    }

    private void remove(Path file) {
        if (!delete(file)) return; // Retry at shutdown if the file is still open.
        files.remove(file);
        if (files.isEmpty() && cleanup != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(cleanup);
                cleanup = null;
            } catch (SecurityException | IllegalStateException unavailable) {
                // Shutdown may already be running.
            }
        }
    }

    private static boolean delete(Path file) {
        try {
            Files.deleteIfExists(file);
            return true;
        } catch (IOException | SecurityException failure) {
            ChatImageCodeInstance.warn("Cannot remove image history file", failure);
            return false;
        }
    }

    final class Source {
        private final byte[] bytes;
        private final Path file;
        private final int length;

        private Source(byte[] bytes, Path file, int length) {
            this.bytes = bytes;
            this.file = file;
            this.length = length;
        }

        byte[] read() throws IOException {
            if (bytes != null) return bytes;
            return ImageOriginals.read(file, length);
        }

        void discard() {
            synchronized (ImageOriginals.this) {
                if (file == null) memoryUsed -= length;
                else {
                    diskUsed -= length;
                    remove(file);
                }
            }
        }
    }
}

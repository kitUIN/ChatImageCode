package io.github.kituin.ChatImageCode.protocol;

import io.github.kituin.ChatImageCode.ImageAccess;
import io.github.kituin.ChatImageCode.protocol.AttachmentStore.Content;
import io.github.kituin.ChatImageCode.protocol.AttachmentStore.Entry;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.github.kituin.ChatImageCode.protocol.Frame.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

/** Only names with a matching private record belong to ChatImage. The public
 * directory may contain arbitrary other files, even names that look like IDs. */
final class AttachmentDirectory {
    private static final int MAGIC = 0x43494101; // CIA, record format 1
    private final Path root, index;
    private long lastAccess;

    AttachmentDirectory(Path root) {
        this.root = root;
        index = root.resolve(".chatimage");
    }

    Path stage() throws IOException {
        return Files.createTempFile(index, "receive-", ".part");
    }

    private Path record(Path file) {
        return index.resolve(file.getFileName() + ".meta");
    }

    /** Transfer has already verified the length, hash and image header. A rename
     * within this filesystem (or a hard link for reuse) publishes the whole image. */
    Entry publish(Path source, String ref, Frame put, long now, Content content, boolean reuse) {
        Path file = root.resolve(ref.substring(5));
        Path metadata = record(file);
        boolean created = false;
        boolean published = false;
        try {
            long modified = Files.getLastModifiedTime(source, NOFOLLOW_LINKS).toMillis();
            Entry entry = new Entry(content, file, ref, put.size, put.hash, now, modified);
            try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(metadata, CREATE_NEW))) {
                created = true;
                out.writeInt(MAGIC);
                out.writeLong(System.currentTimeMillis());
                out.writeLong(modified);
                out.writeLong(content.id.getMostSignificantBits());
                out.writeLong(content.id.getLeastSignificantBits());
                out.writeInt(put.size);
                out.write(put.hash);
            }
            accessed(metadata);
            if (reuse) {
                try {
                    Files.createLink(file, source);
                } catch (IOException | UnsupportedOperationException | SecurityException unsupported) {
                    return null;
                }
            } else {
                if (Files.exists(file, NOFOLLOW_LINKS)) throw new Invalid(STORAGE_ERROR);
                try {
                    Files.move(source, file, ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(source, file);
                }
            }
            published = true;
            return entry;
        } catch (IOException | SecurityException unavailable) {
            throw new Invalid(STORAGE_ERROR);
        } finally {
            if (created && !published) AttachmentStore.delete(metadata);
        }
    }

    private void accessed(Path metadata) throws IOException {
        // Changing the record timestamp leaves the image and other hard links untouched.
        lastAccess = Math.max(lastAccess + 1, System.currentTimeMillis());
        Files.setLastModifiedTime(metadata, FileTime.fromMillis(lastAccess));
    }

    private static boolean matches(Path file, int size, long modified) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW_LINKS);
        return attrs.isRegularFile() && attrs.size() == size && attrs.lastModifiedTime().toMillis() == modified;
    }

    boolean touch(Entry entry) {
        try {
            if (!matches(entry.file, entry.size, entry.modified)) return false;
            Path metadata = record(entry.file);
            if (Files.isRegularFile(metadata, NOFOLLOW_LINKS)) accessed(metadata);
            return true;
        } catch (IOException | SecurityException unavailable) {
            return false;
        }
    }

    boolean remove(Entry entry) {
        try {
            if (!Files.notExists(entry.file, NOFOLLOW_LINKS) && matches(entry.file, entry.size, entry.modified)) {
                Files.delete(entry.file);
            }
        } catch (IOException | SecurityException unavailable) {
            return false; // Keep ownership and retry if the OS temporarily prevents deletion.
        }
        AttachmentStore.delete(record(entry.file));
        return true;
    }

    private Entry read(Path metadata, long now, long wall, Map<UUID, Entry> contents) throws IOException {
        String name = metadata.getFileName().toString();
        String ref = "ci://" + name.substring(0, name.length() - 5);
        if (!ImageAccess.isAttachment(ref) || !Files.isRegularFile(metadata, NOFOLLOW_LINKS)) return null;
        Path file = root.resolve(ref.substring(5));
        try (DataInputStream in = new DataInputStream(Files.newInputStream(metadata, NOFOLLOW_LINKS))) {
            if (in.readInt() != MAGIC) return null;
            long created = in.readLong();
            long modified = in.readLong();
            UUID id = new UUID(in.readLong(), in.readLong());
            int size = in.readInt();
            byte[] hash = new byte[32];
            in.readFully(hash);
            if (in.read() != -1 || created < 0 || size < 1 || size > MAX_FILE
                    || !matches(file, size, modified)) return null;
            // Equal digests from different clients need not share disk space.
            Entry same = contents.get(id);
            Content content = same != null && Files.isSameFile(same.file, file) ? same.content : new Content(id);
            Entry entry = new Entry(content, file, ref, size, hash, now - Math.max(0, wall - created), modified);
            entry.accessed = Files.getLastModifiedTime(metadata, NOFOLLOW_LINKS).toMillis();
            lastAccess = Math.max(lastAccess, entry.accessed);
            contents.put(id, entry);
            return entry;
        }
    }

    List<Entry> restore(long now) {
        List<Entry> entries = new ArrayList<>();
        Map<UUID, Entry> contents = new HashMap<>();
        long wall = System.currentTimeMillis();
        try {
            Files.createDirectories(index);
            if (!Files.isDirectory(index, NOFOLLOW_LINKS)) throw new Invalid(STORAGE_ERROR);
            try (DirectoryStream<Path> records = Files.newDirectoryStream(index, "*.meta")) {
                for (Path metadata : records) {
                    if (Thread.currentThread().isInterrupted()) throw new Invalid(STORAGE_ERROR);
                    try {
                        Entry entry = read(metadata, now, wall, contents);
                        if (entry != null) entries.add(entry);
                    } catch (IOException | SecurityException unreadable) {
                        // Leave foreign, incomplete or externally replaced files alone.
                    }
                }
            }
        } catch (IOException | DirectoryIteratorException | SecurityException | UnsupportedOperationException unavailable) {
            throw new Invalid(STORAGE_ERROR);
        }
        entries.sort(Comparator.comparingLong(entry -> entry.accessed));
        return entries;
    }
}

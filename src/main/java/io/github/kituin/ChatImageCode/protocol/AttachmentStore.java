package io.github.kituin.ChatImageCode.protocol;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

import static io.github.kituin.ChatImageCode.protocol.Frame.*;

/** Owned by one server worker. Neither a player's path nor an uncommitted file is addressable. */
final class AttachmentStore implements Closeable {
    static final int TTL = 24 * 60 * 60;
    static final long PROTECTION_MS = 120_000;
    private static final int MAX_REFS = 32768;
    private final LinkedHashMap<String, Entry> files = new LinkedHashMap<>(16, 0.75f, true);
    private final long temporaryBudget;
    private final long committedBudget;
    private final AttachmentDirectory directory;
    private final int maxFiles;
    private boolean loaded;
    private Future<?> recovery;
    private boolean recoveryFailed;
    private long temporary, committed, nextSweep;
    final RateLimit downstream = new RateLimit(16 * 1024 * 1024);

    AttachmentStore() {
        this(null, MAX_REFS);
    }

    AttachmentStore(Path directory, int maxFiles) {
        this(directory, maxFiles, 128L << 20, 512L << 20);
    }

    AttachmentStore(long temporaryBudget, long committedBudget) {
        this(null, MAX_REFS, temporaryBudget, committedBudget);
    }

    AttachmentStore(Path directory, int maxFiles, long temporaryBudget, long committedBudget) {
        if (maxFiles < 1 || maxFiles > MAX_REFS) throw new IllegalArgumentException("Invalid attachment count");
        this.directory = directory == null ? null : new AttachmentDirectory(directory);
        this.maxFiles = maxFiles;
        this.temporaryBudget = temporaryBudget;
        this.committedBudget = committedBudget;
    }

    static final class Content {
        final UUID id;
        int references;

        Content(UUID id) {
            this.id = id;
        }
    }

    static final class Entry {
        final Content content;
        final Path file;
        final int size;
        final byte[] hash;
        final String ref;
        final long created, modified;
        long accessed;
        int readers;

        Entry(Content content, Path file, String ref, int size, byte[] hash, long created, long modified) {
            this.content = content;
            this.file = file;
            this.ref = ref;
            this.size = size;
            this.hash = hash;
            this.created = created;
            this.modified = modified;
        }

        boolean expired(long now) {
            return now - created >= TTL * 1000L;
        }

        boolean pinned(long now) {
            return readers != 0 || now - created < PROTECTION_MS;
        }
    }

    Path stage() throws IOException {
        return directory == null ? Files.createTempFile("chatimage-receive-", ".part") : directory.stage();
    }

    /** Only the recovery task owns the index until maintain() observes its completion. */
    boolean recovering() {
        return recovery != null;
    }

    void maintain(long now, ExecutorService indexer) {
        if (recovery != null) {
            if (!recovery.isDone()) return;
            try {
                recovery.get();
                recoveryFailed = false;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (ExecutionException failure) {
                recoveryFailed = true;
                nextSweep = now + 60_000;
            }
            recovery = null;
        }
        if (directory != null && !loaded) {
            if (now >= nextSweep) recovery = indexer.submit(() -> restore(now));
            return;
        }
        sweep(now);
    }

    private void load(long now) {
        if (recovering()) throw new Invalid(BUSY);
        if (recoveryFailed) throw new Invalid(STORAGE_ERROR);
        if (directory != null && !loaded) restore(now);
    }

    private void restore(long now) {
        for (Entry entry : directory.restore(now)) add(entry);
        expire(now);
        // The operator may have lowered the limit between restarts.
        Iterator<Entry> it = files.values().iterator();
        while ((files.size() > maxFiles || committed > committedBudget) && it.hasNext()) {
            if (Thread.currentThread().isInterrupted()) throw new Invalid(STORAGE_ERROR);
            remove(it, it.next());
        }
        loaded = true;
    }

    private void add(Entry entry) {
        if (entry.content.references++ == 0) committed += entry.size;
        files.put(entry.ref, entry);
    }

    void reserve(int size, long now) {
        if (size > temporaryBudget - temporary || size > committedBudget - temporary) {
            throw new Invalid(LIMIT_EXCEEDED);
        }
        load(now);
        sweep(now);
        if (full(size)) reclaim(size, now);
        temporary += size;
    }

    /** Reclaim by the most recent access to any alias. Plan the eviction before
     * deleting anything so a failed reservation cannot wipe unrelated history. */
    private void reclaim(int size, long now) {
        expire(now);
        if (!full(size)) return;
        long needed = committed + temporary + size - committedBudget;
        Set<Content> pinned = new HashSet<>();
        LinkedHashMap<Content, Integer> lru = new LinkedHashMap<>(16, 0.75f, true);
        for (Entry entry : files.values()) {
            if (entry.pinned(now)) pinned.add(entry.content);
            lru.put(entry.content, entry.size);
        }
        Set<Content> victims = new HashSet<>();
        for (Map.Entry<Content, Integer> item : lru.entrySet()) {
            Content content = item.getKey();
            if (needed <= 0) break;
            if (!pinned.contains(content)) {
                victims.add(content);
                needed -= item.getValue();
            }
        }
        if (needed > 0) throw new Invalid(BUSY);
        Iterator<Entry> it = files.values().iterator();
        while (it.hasNext()) {
            Entry entry = it.next();
            if (victims.contains(entry.content)) remove(it, entry);
        }
        if (full(size)) throw new Invalid(BUSY);
    }

    private boolean full(int size) {
        return committed + temporary + size > committedBudget;
    }

    void release(int size) {
        temporary -= size;
    }

    Entry commit(Path file, Frame put, long now) {
        Entry entry = publish(file, put, now, null);
        release(entry.size);
        return entry;
    }

    /** The count applies to committed names, including aliases. Protect a fresh
     * STORED even if the next PUT belongs to the same multi-image draft. */
    private Entry victim(long now) {
        if (files.size() >= maxFiles) expire(now);
        if (files.size() < maxFiles) return null;
        for (Entry entry : files.values()) {
            if (!entry.pinned(now)) return entry;
        }
        throw new Invalid(BUSY);
    }

    private Entry publish(Path file, Frame put, long now, Entry alias) {
        Entry victim = victim(now);
        UUID id = UUID.randomUUID();
        String ref = Frame.ref(id, put.ext);
        Content content = alias == null ? new Content(id) : alias.content;
        Entry entry = directory == null ? new Entry(content, file, ref, put.size, put.hash, now, 0)
                : directory.publish(file, ref, put, now, content, alias != null);
        if (entry == null) return null; // No hard-link support. Fall back to normal PUT.
        if (victim != null && directory != null && !directory.remove(victim)) {
            directory.remove(entry);
            throw new Invalid(STORAGE_ERROR);
        }
        add(entry);
        if (victim != null) discard(files.remove(victim.ref));
        return entry;
    }

    /** Only the committing connection can supply a candidate from its private reuse index. */
    Entry reuse(String candidate, Frame put, long now) {
        Entry old = files.get(candidate);
        if (old == null || old.expired(now) || old.size != put.size || ext(old.ref) != put.ext
                || !java.security.MessageDigest.isEqual(old.hash, put.hash) || !Files.isReadable(old.file)) return null;
        if (directory != null && !directory.touch(old)) return null;
        return publish(old.file, put, now, old);
    }

    Entry acquire(String ref, long now) {
        load(now);
        Entry entry = files.get(ref);
        if (entry == null || entry.expired(now) || (directory != null && !directory.touch(entry))) {
            throw new Invalid(UNAVAILABLE);
        }
        entry.readers++;
        return entry;
    }

    void sweep(long now) {
        if (now < nextSweep) return;
        nextSweep = now + 60_000;
        try {
            load(now);
        } catch (Invalid unavailable) {
            // A bad cache path must not stop the shared protocol worker. PUT/GET report the error.
            return;
        }
        expire(now);
    }

    private void expire(long now) {
        Iterator<Entry> it = files.values().iterator();
        while (it.hasNext()) {
            if (Thread.currentThread().isInterrupted()) return;
            Entry entry = it.next();
            if (entry.readers == 0 && entry.expired(now)) remove(it, entry);
        }
    }

    private void remove(Iterator<Entry> it, Entry entry) {
        if (directory != null && !directory.remove(entry)) return;
        it.remove();
        discard(entry);
    }

    private void discard(Entry entry) {
        if (--entry.content.references == 0) {
            committed -= entry.size;
            if (directory == null) delete(entry.file);
        }
    }

    static void delete(Path file) {
        if (file == null) return;
        try {
            Files.deleteIfExists(file);
        } catch (IOException | SecurityException ignored) {
            try {
                file.toFile().deleteOnExit();
            } catch (SecurityException unavailable) {
                // A sandbox may disallow both operations. Never print the local path.
            }
        }
    }

    @Override public void close() {
        // No transfer can have accessed a recovering store. Let the task drop
        // its private index instead of clearing it underneath the directory scan.
        if (recovery != null) {
            recovery.cancel(true);
            return;
        }
        if (directory == null) {
            for (Entry entry : files.values()) discard(entry);
        }
        files.clear();
        loaded = false;
        committed = 0;
    }
}

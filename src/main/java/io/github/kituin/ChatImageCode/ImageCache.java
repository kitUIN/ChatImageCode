package io.github.kituin.ChatImageCode;

import io.github.kituin.ChatImageCode.ChatImageFrame.FrameError;
import io.github.kituin.ChatImageCode.exception.FileTooLargeException;
import io.github.kituin.ChatImageCode.protocol.V2;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Owns decoded textures for one session. Decode, file I/O and adapter callbacks
 * run outside the cache monitor so they can safely wait for the render thread.
 */
final class ImageCache {
    private static final int MAX_ERRORS = 256;
    // Even a zero-sized LRU permits a small last-copy fallback when originals are disabled.
    private static final long MIN_PINNED_BYTES = 1024L * 1024;
    private static final ThreadPoolExecutor DECODER = new ThreadPoolExecutor(
            2, 2, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16), task -> {
                Thread thread = new Thread(task, "ChatImage decoder");
                thread.setDaemon(true);
                return thread;
            });

    static {
        DECODER.allowCoreThreadTimeOut(true);
    }

    private static final class Entry {
        ChatImageFrame<?> frame;
        ImageOriginals.Source source;
        boolean pending;
        long size;

        void dispose() {
            if (frame != null) frame.retire();
            if (source != null) source.discard();
        }
    }

    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final LinkedHashMap<String, ChatImageFrame<?>> errors = new LinkedHashMap<>();
    private final Set<String> inFlight = new HashSet<>();
    private final ImageOriginals originals = new ImageOriginals();
    private volatile long budget;
    private long used;
    private long pinned;
    private boolean closed;

    ImageCache(ChatImageConfig config) {
        configure(config);
    }

    void configure(ChatImageConfig config) {
        originals.configure(config);
        budget = (long) config.maxTextureMemoryMB * 1024 * 1024;
    }

    synchronized boolean contains(String key) {
        return entries.containsKey(key) || errors.containsKey(key);
    }

    /** A display object can outlive an error or be shared between sessions. Consult the live cache. */
    synchronized boolean needsRequest(String key) {
        if (closed || entries.containsKey(key) || inFlight.contains(key)) return false;
        ChatImageFrame<?> error = errors.get(key);
        return error == null || (error.getError() == FrameError.NO_ATTACHMENT_CHANNEL && V2.session() != null);
    }

    synchronized boolean begin(String key, boolean connected) {
        if (closed || entries.containsKey(key) || inFlight.contains(key)) return false;
        ChatImageFrame<?> error = errors.get(key);
        if (error != null) {
            if (!connected || error.getError() != FrameError.NO_ATTACHMENT_CHANNEL) return false;
            errors.remove(key);
        }
        return inFlight.add(key);
    }

    synchronized void cancel(String key) {
        inFlight.remove(key);
    }

    boolean available(String key) {
        synchronized (this) {
            if (!entries.containsKey(key)) return false;
        }
        get(key);
        return true;
    }

    ChatImageFrame<?> get(String key) {
        Entry entry;
        synchronized (this) {
            entry = entries.get(key);
            if (entry == null) return errors.get(key);
            if (entry.frame != null || entry.pending) return entry.frame;
            entry.pending = true;
        }
        submit(key, entry, null);
        return null;
    }

    /** Adopt a verified file on the transfer worker. Restore lazily on first hover. */
    void accept(String key, Path file, int size, boolean required) throws IOException {
        Entry entry = new Entry();
        entry.source = originals.save(file, size);
        if (!required && entry.source == null) return;
        byte[] onlyCopy = entry.source == null ? ImageOriginals.read(file, size) : null;
        entry.pending = onlyCopy != null;
        synchronized (this) {
            inFlight.remove(key);
            if (!closed && !entries.containsKey(key)) {
                errors.remove(key);
                entries.put(key, entry);
                // With no backing store the texture will become the only recoverable copy.
                if (onlyCopy != null && !submit(key, entry, onlyCopy)) {
                    throw new ClientStorage.CacheBusyException();
                }
                return;
            }
        }
        entry.dispose();
        synchronized (this) {
            if (closed) throw new IOException("Attachment session ended");
        }
    }

    void load(String key, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            error(key, FrameError.FILE_LOAD_ERROR);
            return;
        }
        if (bytes.length > ImageLimits.maxBytes()) {
            error(key, FrameError.FILE_TOO_LARGE);
            return;
        }
        Entry entry = new Entry();
        synchronized (this) {
            inFlight.remove(key);
            if (closed || entries.containsKey(key)) return;
            errors.remove(key);
            entry.pending = true;
            entries.put(key, entry);
        }
        // Legacy clients upload still images on their calling thread.
        boolean gif = bytes.length >= 3 && bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F';
        if (gif || supportsEviction()) submit(key, entry, bytes.clone());
        else decode(key, entry, bytes);
    }

    private static boolean supportsEviction() {
        IClientAdapter adapter = ChatImageCodeInstance.CLIENT_ADAPTER;
        return adapter != null && adapter.supportsTextureRelease();
    }

    private boolean submit(String key, Entry entry, byte[] bytes) {
        try {
            DECODER.execute(() -> decode(key, entry, bytes));
            return true;
        } catch (RejectedExecutionException busy) {
            synchronized (this) {
                if (entries.get(key) != entry) return false;
                if (entry.source != null) entry.pending = false; // Next hover will retry.
                else fail(key, entry, FrameError.ATTACHMENT_BUSY);
            }
            return false;
        }
    }

    private void decode(String key, Entry entry, byte[] bytes) {
        synchronized (this) {
            if (closed || entries.get(key) != entry) return;
        }
        ChatImageFrame<?> frame = null;
        ImageOriginals.Source saved = null;
        try {
            boolean restore = bytes == null;
            if (restore) bytes = entry.source.read();
            boolean managed = supportsEviction();
            if (!restore && managed) {
                saved = originals.save(bytes);
                if (saved == null && !canPin(1)) {
                    fail(key, entry, FrameError.CACHE_FULL);
                    return;
                }
            }
            frame = FileImageHandler.decode(bytes);
            if (!frame.checkLoad()) {
                fail(key, entry, frame.getError());
                return;
            }
            long size = frame.estimatedBytes();
            List<ChatImageFrame<?>> retired;
            synchronized (this) {
                if (closed || entries.get(key) != entry) return;
                if (entry.source == null && saved == null) {
                    // Decoders race to publish. Check the entire animation as one unit.
                    if (managed && !canPin(size)) {
                        entries.remove(key);
                        error(key, FrameError.CACHE_FULL);
                        return;
                    }
                    pinned += size;
                }
                entry.frame = frame;
                entry.size = size;
                used += entry.size;
                if (saved != null) entry.source = saved;
                entry.pending = false;
                frame = null;
                saved = null;
                retired = evict(entry);
            }
            retired.forEach(ChatImageFrame::retire);
        } catch (FileTooLargeException tooLarge) {
            fail(key, entry, FrameError.FILE_TOO_LARGE);
        } catch (IOException | RuntimeException failure) {
            fail(key, entry, FrameError.FILE_LOAD_ERROR);
            ChatImageCodeInstance.warn("Image decoding failed", failure);
        } finally {
            if (frame != null) frame.retire();
            if (saved != null) saved.discard();
        }
    }

    private synchronized boolean canPin(long size) {
        return size <= Math.max(budget, MIN_PINNED_BYTES) - pinned;
    }

    private List<ChatImageFrame<?>> evict(Entry newest) {
        List<ChatImageFrame<?>> retired = new ArrayList<>();
        for (Entry candidate : entries.values()) {
            if (used <= budget) break;
            if (candidate == newest || candidate.source == null || candidate.frame == null) continue;
            used -= candidate.size;
            retired.add(candidate.frame);
            candidate.frame = null;
            candidate.size = 0;
        }
        return retired;
    }

    /** External frames have no encoded backing, so keep them pinned. */
    void put(String key, ChatImageFrame<?> frame) {
        if (frame == null || frame.getId() == null) {
            error(key, frame == null ? FrameError.FILE_LOAD_ERROR : frame.getError());
            return;
        }
        Entry old;
        long size = frame.estimatedBytes();
        boolean managed = supportsEviction();
        List<ChatImageFrame<?>> retired;
        synchronized (this) {
            inFlight.remove(key);
            old = entries.get(key);
            if (old != null && old.frame == frame) return;
            long replaced = old == null || old.source != null ? 0 : old.size;
            if (closed || (managed && !canPin(size - replaced))) {
                error(key, FrameError.CACHE_FULL);
                retired = null;
            } else {
                Entry entry = new Entry();
                entry.frame = frame;
                entry.size = size;
                entries.put(key, entry);
                errors.remove(key);
                pinned += size - replaced;
                used += size - (old == null ? 0 : old.size);
                retired = evict(entry);
            }
        }
        if (retired == null) {
            frame.retire();
            return;
        }
        retired.forEach(ChatImageFrame::retire);
        if (old != null) old.dispose();
    }

    private void fail(String key, Entry entry, FrameError error) {
        synchronized (this) {
            if (entries.get(key) != entry) return;
            entries.remove(key);
            error(key, error);
        }
        entry.dispose();
    }

    synchronized void clearError(String key) {
        errors.remove(key);
    }

    synchronized void error(String key, FrameError error) {
        inFlight.remove(key);
        if (closed || entries.containsKey(key)) return;
        errors.put(key, new ChatImageFrame<>(error));
        if (errors.size() > MAX_ERRORS) {
            Iterator<String> keys = errors.keySet().iterator();
            keys.next();
            keys.remove();
        }
    }

    void close() {
        List<Entry> removed;
        synchronized (this) {
            closed = true;
            removed = new ArrayList<>(entries.values());
            entries.clear();
            errors.clear();
            inFlight.clear();
            used = 0;
            pinned = 0;
        }
        removed.forEach(Entry::dispose);
    }
}

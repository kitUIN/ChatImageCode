package io.github.kituin.ChatImageCode;

import io.github.kituin.ChatImageCode.exception.FileTooLargeException;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Compatibility facade for a single Minecraft client session. */
public class ClientStorage {
    public static HashMap<String, Integer> URL_PROGRESS = new HashMap<>();
    private static final Map<String, Integer> nsfws = new ConcurrentHashMap<>();
    private static volatile ChatImageConfig settings = new ChatImageConfig();
    private static volatile ImageCache current = new ImageCache(settings);

    static ImageCache cache() {
        return current;
    }

    public static synchronized void configure(ChatImageConfig config) {
        settings = config;
        current.configure(config);
    }

    /** Call on disconnect. In-flight work belongs to the previous cache and cannot repopulate this one. */
    public static void clear() {
        ImageCache old;
        synchronized (HttpImageHandler.class) {
            HttpImageHandler.cancelAll();
            synchronized (ClientStorage.class) {
                old = current;
                current = new ImageCache(settings);
                URL_PROGRESS.clear();
                nsfws.clear();
            }
        }
        old.close();
    }

    public static synchronized Integer getProgress(String url) {
        return URL_PROGRESS.get(url);
    }

    static synchronized void setProgress(String url, Integer progress) {
        if (progress == null) URL_PROGRESS.remove(url);
        else URL_PROGRESS.put(url, progress);
    }

    /** Capture the destination session before queueing IO. Late transfers cannot populate a new cache. */
    public static Attachments attachments() {
        return new Attachments(current);
    }

    public static final class CacheBusyException extends IOException {
        CacheBusyException() {
            super("Image decoder queue full");
        }
    }

    public static final class Attachments {
        private final ImageCache destination;

        private Attachments(ImageCache destination) {
            this.destination = destination;
        }

        /** A cold attachment has exactly one owner until the transfer succeeds or fails. */
        public boolean begin(String ref, boolean connected) {
            return destination.begin(ref, connected);
        }

        public void accept(String ref, Path file, int size) throws IOException {
            validate(ref, size);
            destination.accept(ref, file, size, true);
        }

        /** A sender preview is optional. Never start a decode just to preserve an upload. */
        public void rememberUpload(String ref, Path file, int size) throws IOException {
            validate(ref, size);
            destination.accept(ref, file, size, false);
        }

        private static void validate(String ref, int size) throws IOException {
            if (!ImageAccess.isAttachment(ref) || size <= 0) throw new IOException("Invalid attachment");
            if (size > ImageLimits.maxBytes()) throw new FileTooLargeException();
        }

        public void error(String ref, ChatImageFrame.FrameError error) {
            destination.error(ref, error);
        }
    }

    public static void loadBytes(String url, byte[] bytes) {
        current.load(url, bytes);
    }

    public static void AddImage(String url, ChatImageFrame frame) {
        current.put(url, frame);
    }

    public static boolean ContainImage(String url) {
        return current.contains(url);
    }

    /** A restorable image or pending decode also satisfies the request. */
    public static boolean ContainImageAndCheck(String url) {
        return current.available(url);
    }

    public static ChatImageFrame getImage(String url) {
        return current.get(url);
    }

    public static void AddImageError(String url, ChatImageFrame.FrameError error) {
        current.error(url, error);
    }

    public static void AddNsfw(String url, Integer value) {
        if (url != null && value != null) nsfws.put(url, value);
    }

    public static boolean ContainNsfw(String url) {
        return url != null && nsfws.containsKey(url);
    }

    public static Integer getNsfw(String url) {
        return url == null ? null : nsfws.get(url);
    }
}

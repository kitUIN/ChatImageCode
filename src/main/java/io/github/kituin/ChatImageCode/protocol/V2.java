package io.github.kituin.ChatImageCode.protocol;

import io.github.kituin.ChatImageCode.ChatImageFrame.FrameError;
import io.github.kituin.ChatImageCode.ChatImageConfig;
import io.github.kituin.ChatImageCode.ImageAccess;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static io.github.kituin.ChatImageCode.protocol.Frame.*;

/** Loader boundary. Identity is the Play connection, never the username or player UUID. */
public final class V2 {
    private static final Map<Object, Peer> viewers = new IdentityHashMap<>();
    private static final List<Peer> retiring = new ArrayList<>();
    private static final List<AttachmentStore> oldStores = new ArrayList<>();
    private static AttachmentStore server = new AttachmentStore();
    private static int uploadLimit = ChatImageConfig.DEFAULT_MAX_FILE_KIB * 1024;
    private static volatile Peer client;
    private static boolean serverRunning, shuttingDown;
    private static ScheduledExecutorService worker;
    private static ThreadPoolExecutor indexer;
    private static Thread cleanup;
    private static int first;
    private static final long epoch = System.nanoTime();

    private V2() {}

    private static Thread daemon(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }

    // Under the class monitor. An unloaded plugin must not own a timer or a JVM hook.
    private static void ensureWorker() {
        if (worker != null) return;
        worker = Executors.newSingleThreadScheduledExecutor(task -> daemon(task, "ChatImage V2"));
        indexer = new ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1),
                task -> daemon(task, "ChatImage index"));
        worker.scheduleWithFixedDelay(V2::pump, 0, 10, TimeUnit.MILLISECONDS);
        try {
            cleanup = new Thread(V2::shutdown, "ChatImage V2 cleanup");
            Runtime.getRuntime().addShutdownHook(cleanup);
        } catch (SecurityException | IllegalStateException unavailable) {
            cleanup = null;
            // Hosts may disable hooks. Normal disconnect and server stop still retire all files.
        }
    }

    private static synchronized void stopIfIdle() {
        // Wait for cancelled directory work to unwind before allowing a second
        // executor to touch that directory, even across an immediate restart.
        if (serverRunning || client != null || !retiring.isEmpty() || !oldStores.isEmpty()
                || indexer.getActiveCount() != 0) return;
        indexer.shutdown();
        worker.shutdown();
        worker = null;
        indexer = null;
        if (cleanup != null && !shuttingDown) {
            try {
                Runtime.getRuntime().removeShutdownHook(cleanup);
            } catch (IllegalStateException | SecurityException ignored) {
                // JVM exit already started or the host controls hook removal.
            }
        }
        cleanup = null;
    }

    // A dedicated server can exit immediately after its stop event, before the next
    // daemon tick. Drain the same worker so file deletion cannot race an active write.
    private static void shutdown() {
        ExecutorService pending, pendingIndex;
        synchronized (V2.class) {
            if (Thread.currentThread() != cleanup) return;
            shuttingDown = true;
            disconnect(null);
            stopServer();
            pending = worker;
            pendingIndex = indexer;
        }
        awaitStop(pending, pendingIndex);
    }

    private static long now() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - epoch);
    }

    private static void pump() {
        List<Peer> peers;
        List<Peer> closed;
        List<AttachmentStore> discarded;
        AttachmentStore store;
        synchronized (V2.class) {
            closed = new ArrayList<>(retiring);
            retiring.clear();
            discarded = new ArrayList<>(oldStores);
            oldStores.clear();
            store = server;
            peers = new ArrayList<>(viewers.values());
            if (client != null) peers.add(client);
        }
        for (Peer peer : closed) peer.dispose();
        for (AttachmentStore old : discarded) old.close();
        if (!discarded.isEmpty()) indexer.purge();
        if (store != null) store.maintain(now(), indexer);
        if (peers.isEmpty()) {
            stopIfIdle();
            return;
        }
        Collections.rotate(peers, first++ % peers.size());
        for (Peer peer : peers) {
            try {
                peer.tick(now());
            } catch (RuntimeException failure) {
                peer.stop(STORAGE_ERROR);
            }
            if (!peer.open()) {
                synchronized (V2.class) {
                    if (peer == client) {
                        client = null;
                        retiring.add(peer);
                    } else if (viewers.remove(peer.connection, peer)) {
                        retiring.add(peer);
                    }
                }
            }
        }
    }

    public static synchronized void connect(Object connection, Consumer<byte[]> sender) {
        if (shuttingDown || connection == null || sender == null
                || (client != null && client.connection == connection)) return;
        ensureWorker();
        disconnect(null);
        client = new Peer(connection, sender, null);
    }

    public static synchronized void disconnect(Object connection) {
        if (client == null || (connection != null && connection != client.connection)) return;
        client.stop(UNAVAILABLE);
        retiring.add(client);
        client = null;
    }

    public static void clientReceive(Object connection, byte[] bytes) {
        Peer current = client;
        if (current != null && current.connection == connection) current.enqueue(bytes);
    }

    /** Take a fresh, independent snapshot for each dedicated or integrated server. */
    public static void startServer(Path configDirectory) {
        tryStartServer(configDirectory);
    }

    /** Plugins can opt out of channel registration if configuration failed. */
    public static boolean tryStartServer(Path configDirectory) {
        ChatImageConfig config = ChatImageConfig.loadServerConfig(configDirectory);
        synchronized (V2.class) {
            if (shuttingDown) return false;
            stopServer();
            if (config == null) {
                server = null;
                return false;
            }
            ChatImageConfig.ServerCache cache = config.serverCache;
            server = new AttachmentStore(Paths.get(cache.directory).toAbsolutePath().normalize(), cache.maxFiles);
            uploadLimit = (int) Math.min(MAX_FILE, config.MaxFileSize * 1024L);
            ensureWorker();
            serverRunning = true;
            return true;
        }
    }

    public static synchronized void serverReceive(Object connection, byte[] bytes, Consumer<byte[]> reply) {
        if (shuttingDown || server == null || connection == null || reply == null || bytes == null
                || bytes.length < 18 || bytes.length > MAX_FRAME) return;
        Peer peer = viewers.get(connection);
        if (peer == null) {
            // A canonical HELLO has two U8 fields and at most 4 + 3 + 1 VarInt bytes.
            // Only allocate an inbox after a well-formed handshake.
            if (bytes[1] != HELLO || bytes.length > 28) return;
            try {
                Frame.decode(bytes);
            } catch (Invalid malformed) {
                return;
            }
            ensureWorker();
            serverRunning = true;
            peer = new Peer(connection, reply, server, Boolean.getBoolean("chatimage.reuse"), uploadLimit);
            viewers.put(connection, peer);
        }
        peer.enqueue(bytes);
    }

    public static synchronized void serverDisconnect(Object connection) {
        Peer peer = viewers.remove(connection);
        if (peer != null) {
            peer.stop(UNAVAILABLE);
            retiring.add(peer);
        }
    }

    public static synchronized void stopServer() {
        for (Peer peer : viewers.values()) {
            peer.stop(UNAVAILABLE);
            retiring.add(peer);
        }
        viewers.clear();
        if (serverRunning) oldStores.add(server);
        serverRunning = false;
        server = new AttachmentStore();
        uploadLimit = ChatImageConfig.DEFAULT_MAX_FILE_KIB * 1024;
    }

    /** For plugin unload, before the host closes its class loader. World changes
     * use stopServer() and never wait on their client's work. */
    public static void stopServerAndWait() {
        ExecutorService pending, pendingIndex;
        synchronized (V2.class) {
            stopServer();
            if (client != null || worker == null) return;
            pending = worker;
            pendingIndex = indexer;
        }
        awaitStop(pending, pendingIndex);
    }

    private static void awaitStop(ExecutorService pending, ExecutorService pendingIndex) {
        // The pump initiates both shutdowns. An idle indexer can still be
        // terminating after the pump exits, so share one deadline between them.
        long timeout = TimeUnit.SECONDS.toNanos(5);
        long deadline = System.nanoTime() + timeout;
        try {
            pending.awaitTermination(timeout, TimeUnit.NANOSECONDS);
            pendingIndex.awaitTermination(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    public static Object session() {
        Peer current = client;
        return current != null && current.open() ? current : null;
    }

    public static CompletableFuture<Upload> upload(Path path) {
        return upload(session(), path);
    }

    /** A draft captured in one world must never upload to a subsequent connection. */
    public static CompletableFuture<Upload> upload(Object expectedSession, Path path) {
        if (path == null || path.getFileName() == null) {
            CompletableFuture<Upload> invalid = new CompletableFuture<>();
            invalid.completeExceptionally(new Invalid(UNSUPPORTED_IMAGE));
            return invalid;
        }
        Peer current = client;
        Peer.Job job = new Peer.Job(path, null);
        if (current == null || current != expectedSession) job.fail(UNSUPPORTED_VERSION);
        else current.submit(job);
        return job.upload;
    }

    public static void request(String ref) {
        if (!ImageAccess.isAttachment(ref)) return;
        Peer current = client;
        Peer.Job job = new Peer.Job(null, ref);
        boolean connected = current != null && current.open();
        if (!job.cache.begin(ref, connected)) return;
        if (!connected) job.fail(UNSUPPORTED_VERSION);
        else current.submit(job);
    }

    public static final class Upload implements ImageAccess.Stored {
        private final Peer owner;
        public final String ref;
        private final long expires;

        Upload(Peer owner, String ref, int ttlSeconds) {
            this(owner, ref, ttlSeconds, now());
        }

        Upload(Peer owner, String ref, int ttlSeconds, long publicationStart) {
            this.owner = owner;
            this.ref = ref;
            // TTL is an upper bound. Once the server's eviction protection has
            // elapsed, a delayed draft or retry must obtain a fresh reference.
            expires = ttlSeconds == 0 ? 0 : publicationStart + Math.min(AttachmentStore.PROTECTION_MS, ttlSeconds * 1000L);
        }

        @Override public String ref() { return ref; }
        @Override public boolean valid() { return session() == owner && (expires == 0 || now() < expires); }
        @Override public boolean reusable() { return expires != 0 && valid(); }
    }

    public static FrameError failure(Throwable cause) {
        while (cause instanceof java.util.concurrent.CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause instanceof Invalid ? errorFor(((Invalid) cause).code) : FrameError.FILE_LOAD_ERROR;
    }

    static FrameError errorFor(int code) {
        switch (code) {
            case UNSUPPORTED_VERSION: return FrameError.NO_ATTACHMENT_CHANNEL;
            case LIMIT_EXCEEDED: return FrameError.FILE_TOO_LARGE;
            case TIMEOUT: return FrameError.TIMEOUT;
            case UNAVAILABLE: return FrameError.ATTACHMENT_UNAVAILABLE;
            case BUSY: return FrameError.ATTACHMENT_BUSY;
            case UNSUPPORTED_CODEC: return FrameError.UNSUPPORTED_CODEC;
            case UNSUPPORTED_IMAGE: return FrameError.IMAGE_TYPE_NOT_SUPPORT;
            case INTEGRITY_FAILED: return FrameError.INTEGRITY_FAILED;
            case STORAGE_ERROR: return FrameError.STORAGE_ERROR;
            default: return FrameError.SERVER_FILE_LOAD_ERROR;
        }
    }
}

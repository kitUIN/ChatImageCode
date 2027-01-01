package io.github.kituin.ChatImageCode.protocol;

import io.github.kituin.ChatImageCode.ChatImageCodeInstance;
import io.github.kituin.ChatImageCode.ChatImageConfig;
import io.github.kituin.ChatImageCode.ClientStorage;
import io.github.kituin.ChatImageCode.ImageLimits;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static io.github.kituin.ChatImageCode.protocol.Frame.*;

/** One Play connection. Only the bounded inbox and submit methods run outside the worker. */
final class Peer {
    static final long TIMEOUT_MS = 60_000;
    final Object connection;
    final AttachmentStore store;
    private final Consumer<byte[]> output;
    private final RateLimit outbound, inbound;
    private final ArrayBlockingQueue<byte[]> inbox = new ArrayBlockingQueue<>(96);
    private final TransferQueue queue = new TransferQueue();
    private final Map<UUID, Transfer> active = new LinkedHashMap<>();
    private final Map<UUID, Completion> finished = new LinkedHashMap<>();
    private final Set<UUID> started = new HashSet<>();
    // Never consult a server-wide digest index. A reconnect starts with no reuse rights.
    private final Map<ByteBuffer, String> publications = new LinkedHashMap<ByteBuffer, String>() {
        @Override protected boolean removeEldestEntry(Map.Entry<ByteBuffer, String> eldest) {
            return size() > 1024;
        }
    };
    private final boolean allowReuse;
    private final int serverUploadLimit;
    private int downloadLimit;
    private Frame hello;
    Frame limits;
    long now;
    private long handshakeDeadline;
    private UUID lastSender;

    Peer(Object connection, Consumer<byte[]> output, AttachmentStore store) {
        this(connection, output, store, Boolean.getBoolean("chatimage.reuse"));
    }

    Peer(Object connection, Consumer<byte[]> output, AttachmentStore store, boolean allowReuse) {
        this(connection, output, store, allowReuse, ChatImageConfig.DEFAULT_MAX_FILE_KIB * 1024);
    }

    Peer(Object connection, Consumer<byte[]> output, AttachmentStore store, boolean allowReuse, int serverUploadLimit) {
        this.connection = connection;
        this.output = output;
        this.store = store;
        this.allowReuse = allowReuse;
        this.serverUploadLimit = serverUploadLimit;
        outbound = new RateLimit(client() ? 1 << 20 : 2 << 20);
        inbound = new RateLimit(client() ? 2 << 20 : 1 << 20);
    }

    boolean client() {
        return store == null;
    }

    int fileLimit(int requestType) {
        return requestType == PUT ? limits.maxFile : downloadLimit;
    }

    boolean open() {
        return queue.stopReason() == 0;
    }

    void enqueue(byte[] bytes) {
        if (open() && bytes != null && bytes.length >= 18 && bytes.length <= MAX_FRAME
                && !inbox.offer(bytes)) stop(BUSY);
    }

    void submit(Job job) {
        int failure = queue.offer(job);
        if (failure != 0) job.fail(failure);
    }

    static final class Job {
        final Path source;
        final String ref;
        final ClientStorage.Attachments cache;
        final CompletableFuture<V2.Upload> upload;
        final Frame remote;
        long queued = -1;

        Job(Path source, String ref) {
            this.source = source;
            this.ref = ref;
            this.cache = ClientStorage.attachments();
            upload = source == null ? null : new CompletableFuture<>();
            remote = null;
        }

        Job(Frame remote, long now) {
            this.remote = remote;
            queued = now;
            source = null;
            ref = remote.ref;
            cache = null;
            upload = null;
        }

        boolean cancelled() {
            return upload != null && upload.isCancelled();
        }

        boolean expired(long now) {
            return now - queued >= TIMEOUT_MS;
        }

        void fail(int code) {
            if (upload != null) upload.completeExceptionally(new Invalid(code));
            else if (cache != null) cache.error(ref, V2.errorFor(code));
        }
    }

    private static final class Completion {
        final Frame reply;
        final long expires;

        Completion(Frame reply, long now) {
            this.reply = reply;
            expires = now + 120_000;
        }
    }

    void tick(long time) {
        now = time;
        if (!open()) return;
        if (hello == null) {
            int max = client() ? (int) Math.min(MAX_FILE, ImageLimits.maxBytes()) : serverUploadLimit;
            int codecs = Boolean.getBoolean("chatimage.raw") ? RAW : Frame.codecs();
            hello = Frame.hello(DIRECTIONAL_LIMITS | codecs | (allowReuse ? REUSE : 0), max, MAX_CHUNK, 8);
            handshakeDeadline = now + 3000;
            if (client()) send(hello);
        }
        if (limits == null && now >= handshakeDeadline) {
            stop(TIMEOUT);
            return;
        }
        Iterator<Completion> old = finished.values().iterator();
        while (old.hasNext()) {
            if (old.next().expires > now) break;
            old.remove();
        }
        // Bound both work per pass and queued wire bytes per connection.
        for (int n = 0; open() && n < 32; n++) {
            byte[] wire = inbox.peek();
            if (wire == null || !inbound.allows(now, wire.length)) break;
            inbox.remove();
            inbound.debit(now, wire.length);
            receive(wire);
        }
        if (!open() || limits == null) return;
        // HELLO, cancellations and queue timeouts still run during index recovery.
        boolean ready = client() || !store.recovering();
        for (Job job; open() && (job = queue.poll(now, ready)) != null; ) {
            if (job.expired(now)) {
                if (job.remote == null) job.fail(TIMEOUT);
                else reject(job.remote.id, TIMEOUT);
                continue;
            }
            Frame frame = job.remote == null ? new Frame(job.source == null ? GET : PUT, UUID.randomUUID()) : job.remote;
            start(frame, client() ? job : null);
        }
        if (active.isEmpty()) return;
        // Start after the last successful sender, even if the bucket was empty for several ticks.
        List<Transfer> cycle = new ArrayList<>(active.values());
        int first = cycle.indexOf(active.get(lastSender)) + 1;
        for (int i = 0; open() && i < cycle.size(); i++) {
            Transfer transfer = cycle.get((first + i) % cycle.size());
            try {
                transfer.tick();
            } catch (Invalid invalid) {
                abort(transfer, invalid.code, true);
            } catch (IOException | RuntimeException failure) {
                abort(transfer, STORAGE_ERROR, true);
            }
        }
    }

    private void receive(byte[] wire) {
        UUID id = Frame.peekId(wire);
        int type = wire[1] & 255;
        // Delayed tasks cannot fail a new handshake. Once negotiated, ignore all negotiation replays.
        if (limits == null) {
            if (!ZERO.equals(id) || (type != ERROR && type != (client() ? WELCOME : HELLO))) return;
        } else if (ZERO.equals(id)) return;
        Transfer transfer = active.get(id);
        if (transfer == null && !ZERO.equals(id)) {
            // Before ACCEPT/META the only legal follow-up for a queued request is cancellation.
            if (!client() && queue.removeRemote(id)) {
                if (type != CANCEL && type != ERROR) reject(id, INVALID_FRAME);
                return;
            }
            if (type != PUT && type != GET && type != RESUME_PUT && type != RESUME_GET && type != FIN) return;
        }
        try {
            Frame frame = Frame.decode(wire, transfer == null ? null : transfer::checkData);
            frame.checkDirection(!client());
            if (limits == null) {
                if (!client() && frame.type == HELLO) {
                    limits = frame.welcome(hello);
                    downloadLimit = (limits.features & DIRECTIONAL_LIMITS) != 0 ? frame.maxFile : limits.maxFile;
                    send(limits);
                } else if (client() && frame.type == WELCOME) {
                    frame.checkWelcome(hello);
                    limits = frame;
                    downloadLimit = (limits.features & DIRECTIONAL_LIMITS) != 0 ? hello.maxFile : limits.maxFile;
                } else if (frame.type == ERROR) {
                    stop(frame.code);
                }
                return;
            }
            frame.checkFeatures(limits.features);
            if (transfer != null) {
                if (frame.type == ERROR && frame.code == BUSY && transfer.defer(frame.retryAfterMs)) {
                    active.remove(id);
                    active.put(transfer.request.id, transfer);
                } else if (frame.type == ERROR || frame.type == CANCEL) {
                    abort(transfer, frame.type == ERROR ? frame.code : UNAVAILABLE, false);
                } else {
                    transfer.receive(frame);
                }
            } else if (frame.type == FIN) {
                Completion done = finished.get(id);
                if (done != null) send(done.reply);
            } else if (frame.type == PUT || frame.type == GET) {
                if (started.size() >= 65536) throw new Invalid(LIMIT_EXCEEDED);
                if (!started.add(id)) throw new Invalid(INVALID_FRAME);
                if (frame.type == PUT && frame.size > limits.maxFile) throw new Invalid(LIMIT_EXCEEDED);
                if (queue.admit(frame, now, !store.recovering())) start(frame, null);
            }
        } catch (Invalid failure) {
            if (limits == null) {
                if (client()) stop(failure.code);
            } else if (transfer != null) {
                abort(transfer, failure.code, type != ERROR);
            } else if (!client() && (type == PUT || type == GET || type == RESUME_PUT || type == RESUME_GET)) {
                reject(id, failure.code);
            }
        } catch (IOException | RuntimeException failure) {
            if (transfer != null) abort(transfer, STORAGE_ERROR, true);
            else stop(STORAGE_ERROR);
        }
    }

    private void start(Frame frame, Job job) {
        Transfer transfer = new Transfer(this, frame, job);
        active.put(frame.id, transfer);
        try {
            transfer.start();
        } catch (Invalid invalid) {
            abort(transfer, invalid.code, !client());
        } catch (IOException | RuntimeException failure) {
            abort(transfer, STORAGE_ERROR, !client());
        }
    }

    private void reject(UUID id, int code) {
        send(Frame.error(id, code, code == BUSY ? 1000 : 0));
    }

    AttachmentStore.Entry reuse(Frame put) {
        if ((limits.features & REUSE) == 0) return null;
        String candidate = publications.get(ByteBuffer.wrap(put.hash));
        return candidate == null ? null : store.reuse(candidate, put, now);
    }

    private void abort(Transfer transfer, int code, boolean report) {
        complete(transfer, null);
        if (transfer.job != null) transfer.job.fail(code);
        if (report) reject(transfer.request.id, code);
    }

    void complete(Transfer transfer, Frame reply) {
        Frame request = transfer.request;
        if (active.remove(request.id) != transfer) return;
        transfer.close();
        queue.release(request);
        if (reply != null) {
            finished.put(request.id, new Completion(reply, now));
            if (reply.type == STORED && (limits.features & REUSE) != 0) {
                publications.put(ByteBuffer.wrap(reply.hash), reply.ref);
            }
        }
    }

    void send(Frame frame) {
        if (!open()) return;
        byte[] bytes = frame.encode();
        outbound.debit(now, bytes.length);
        if (!client()) store.downstream.debit(now, bytes.length);
        if (frame.type == GET) trace("GET", frame, 0, 0, bytes.length);
        deliver(bytes);
    }

    boolean sendData(Transfer transfer, byte[] bytes) {
        if (!open() || !outbound.allows(now, bytes.length)
                || (!client() && !store.downstream.allows(now, bytes.length))) return false;
        outbound.debit(now, bytes.length);
        if (!client()) store.downstream.debit(now, bytes.length);
        lastSender = transfer.request.id;
        deliver(bytes);
        return true;
    }

    private void deliver(byte[] bytes) {
        try {
            output.accept(bytes);
        } catch (RuntimeException unavailable) {
            stop(UNAVAILABLE);
        }
    }

    // Short, connection-local evidence only. Never log a path, chat text, hash or payload.
    void trace(String type, Frame request, int index, int count, int size) {
        if (ChatImageCodeInstance.LOGGER == null) return;
        String ref = request.ref == null ? "-" : request.ref.substring(5, 13);
        ChatImageCodeInstance.LOGGER.debug("[V2 " + (request.type == PUT ? "up " : "down ") + type + " "
                + request.id.toString().substring(0, 8) + " " + ref + " " + index + "/" + count + " " + size + "]");
    }

    void stop(int code) {
        queue.stop(code);
    }

    void dispose() {
        inbox.clear();
        int reason = queue.stopReason();
        for (Transfer transfer : new ArrayList<>(active.values())) abort(transfer, reason, false);
        for (Job job : queue.drain()) job.fail(reason);
        finished.clear();
        started.clear();
        publications.clear();
    }
}

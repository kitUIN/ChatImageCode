package io.github.kituin.ChatImageCode.protocol;

import io.github.kituin.ChatImageCode.ClientStorage;
import io.github.kituin.ChatImageCode.ImageLimits;
import io.github.kituin.ChatImageCode.exception.FileTooLargeException;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.BitSet;
import java.util.UUID;

import static io.github.kituin.ChatImageCode.protocol.Frame.*;

/** One direction of a negotiated stream. All methods run on its peer's worker. */
final class Transfer implements Closeable {
    final Peer peer;
    Frame request;
    final Peer.Job job;
    final boolean sending;
    private Path file;
    private RandomAccessFile stream;
    private AttachmentStore.Entry reader;
    private boolean reserved;
    private int chunk, count, prefix, sent, lastAck, observed;
    private boolean ready, fin;
    private long progress, acknowledged, finishSent = -1, gapSince, retryAt;
    private long publicationStart;
    private int finRetries, busyRetries;
    private final BitSet received = new BitSet();
    private final BitSet repair = new BitSet();
    private byte[] retries;
    private byte[] outgoing;
    private int outgoingIndex;

    Transfer(Peer peer, Frame request, Peer.Job job) {
        this.peer = peer;
        this.request = request;
        this.job = job;
        this.sending = (request.type == PUT) == peer.client();
        this.progress = peer.now;
    }

    void start() throws IOException {
        if (job != null) {
            if (sending) {
                request.ext = ext(job.source.getFileName().toString());
                if (!Files.isRegularFile(job.source)) throw new Invalid(UNAVAILABLE);
                file = Files.createTempFile("chatimage-upload-", ".part");
                try (InputStream source = Files.newInputStream(job.source);
                     OutputStream snapshot = Files.newOutputStream(file)) {
                    request.hash = digest(source, snapshot, peer.limits.maxFile);
                }
                request.size = (int) Files.size(file);
                if (request.size == 0) throw new Invalid(UNSUPPORTED_IMAGE);
                ImageHeader.check(file, request.ext);
            } else {
                request.ref = job.ref;
            }
            if (!job.cancelled()) {
                publicationStart = peer.now;
                peer.send(request);
            }
        } else if (sending) {
            reader = peer.store.acquire(request.ref, peer.now);
            request.size = reader.size;
            request.hash = reader.hash;
            file = reader.file;
            prepare(peer.limits.maxChunk);
            Frame meta = metadata(META);
            meta.chunkSize = chunk;
            peer.send(meta);
            // The viewer must reserve its buffer and acknowledge META first.
        } else {
            checkSize();
            AttachmentStore.Entry reused = peer.reuse(request);
            if (reused != null) {
                publish(stored(reused));
                return;
            }
            peer.store.reserve(request.size, peer.now);
            reserved = true;
            prepare(peer.limits.maxChunk);
            Frame accept = new Frame(ACCEPT, request.id);
            accept.chunkSize = chunk;
            peer.send(accept);
        }
    }

    private void checkSize() {
        if (request.size > peer.fileLimit(request.type)
                || (peer.client() && !sending && request.size > ImageLimits.maxBytes())) {
            throw new Invalid(LIMIT_EXCEEDED);
        }
    }

    private void prepare(int chunkSize) throws IOException {
        checkSize();
        if (chunkSize > peer.limits.maxChunk) throw new Invalid(LIMIT_EXCEEDED);
        chunk = chunkSize;
        count = chunks(request.size, chunk);
        if (!sending) file = peer.client() ? Files.createTempFile("chatimage-receive-", ".part") : peer.store.stage();
        stream = new RandomAccessFile(file.toFile(), sending ? "r" : "rw");
        retries = new byte[count];
        progress = acknowledged = peer.now;
    }

    private Frame metadata(int type) {
        Frame reply = new Frame(type, request.id);
        reply.ref = request.ref;
        reply.hash = request.hash;
        reply.size = request.size;
        return reply;
    }

    /** Retry admission only. A rejected PUT must reuse its snapshot, never reopen the source path. */
    boolean defer(int retryAfterMs) {
        if (job == null || job.cancelled() || chunk != 0 || retryAt != 0 || busyRetries >= 2) return false;
        long delay = Math.max(retryAfterMs, 250L << busyRetries);
        if (peer.now - progress + delay >= Peer.TIMEOUT_MS) return false;
        Frame retry = new Frame(request.type, UUID.randomUUID());
        retry.ref = request.ref;
        retry.size = request.size;
        retry.ext = request.ext;
        retry.hash = request.hash;
        request = retry;
        busyRetries++;
        retryAt = peer.now + delay;
        return true;
    }

    /** Check the negotiated window and exact slice boundary before copying a DATA body. */
    void checkData(Frame frame) {
        require(!sending && chunk != 0 && frame.index < count
                && frame.index < lastAck + peer.limits.window && frame.rawLen == length(frame.index));
        checkSize();
        frame.checkFeatures(peer.limits.features);
    }

    void receive(Frame frame) throws IOException {
        if (job != null && job.cancelled()) {
            cancel();
            return;
        }
        switch (frame.type) {
            case ACCEPT:
                require(sending && chunk == 0 && frame.start == 0);
                prepare(frame.chunkSize);
                ready = true;
                break;
            case META:
                require(!sending && chunk == 0 && frame.start == 0 && request.ref.equals(frame.ref));
                request.size = frame.size;
                request.hash = frame.hash;
                request.ext = ext(frame.ref);
                prepare(frame.chunkSize);
                ack();
                break;
            case ACK:
                require(sending && chunk != 0 && frame.next <= sent);
                if (!ready) {
                    require(frame.next == 0);
                    ready = true;
                    progress = peer.now;
                }
                if (frame.next > prefix) {
                    progress = peer.now;
                    prefix = frame.next;
                    repair.clear(0, prefix);
                    if (outgoing != null && outgoingIndex < prefix) outgoing = null;
                }
                break;
            case NACK:
                require(sending && ready);
                for (int index : frame.missing) {
                    require(index >= prefix && index < sent && retries[index] < 2);
                    repair.set(index);
                }
                fin = false;
                break;
            case DATA:
                data(frame);
                break;
            case FIN:
                require(!sending && chunk != 0);
                if (prefix != count) {
                    require(count <= lastAck + peer.limits.window);
                    observed = count;
                    missing();
                } else {
                    complete();
                }
                break;
            case STORED:
                require(sending && (fin || (chunk == 0 && (peer.limits.features & REUSE) != 0)));
                if (frame.size != request.size || ext(frame.ref) != request.ext
                        || !MessageDigest.isEqual(frame.hash, request.hash)) throw new Invalid(INTEGRITY_FAILED);
                // Local history is optional. A verified STORED is final even if the sender
                // cannot retain the preview. A subsequent hover can still download it.
                try {
                    if (request.size <= ImageLimits.maxBytes()) {
                        job.cache.rememberUpload(frame.ref, file, request.size);
                    }
                } catch (IOException | RuntimeException unavailable) {
                    // Do not report a local preview failure as a protocol error.
                }
                peer.complete(this, null);
                job.upload.complete(new V2.Upload(peer, frame.ref, frame.ttlSeconds, publicationStart));
                break;
            case RECEIVED:
                require(sending && fin);
                peer.complete(this, null);
                break;
            default: throw new Invalid(INVALID_FRAME);
        }
    }

    private int length(int index) {
        return (int) Math.min(chunk, request.size - (long) index * chunk);
    }

    private byte[] read(int index) throws IOException {
        byte[] bytes = new byte[length(index)];
        stream.seek((long) index * chunk);
        stream.readFully(bytes);
        return bytes;
    }

    private void data(Frame frame) throws IOException {
        int index = frame.index;
        byte[] bytes = frame.unpack(peer.limits.features);
        peer.trace("DATA", request, index, count, frame.payload.length);
        if (received.get(index)) {
            if (!Arrays.equals(bytes, read(index))) throw new Invalid(INTEGRITY_FAILED);
            return;
        }
        stream.seek((long) index * chunk);
        stream.write(bytes);
        received.set(index);
        observed = Math.max(observed, index + 1);
        progress = peer.now;
        prefix = received.nextClearBit(prefix);
        if (prefix == count || prefix - lastAck >= Math.min(4, peer.limits.window)) ack();
        if (prefix == observed) gapSince = 0;
        else if (gapSince == 0) gapSince = peer.now + 100;
    }

    private void ack() {
        Frame frame = new Frame(ACK, request.id);
        frame.next = lastAck = prefix;
        acknowledged = peer.now;
        peer.send(frame);
    }

    private void missing() {
        int[] gaps = new int[MAX_WINDOW];
        int n = 0;
        for (int i = prefix; i < observed; i++) {
            if (!received.get(i) && retries[i] < 2) {
                gaps[n++] = i;
                retries[i]++;
            }
        }
        if (n > 0) {
            Frame nack = new Frame(NACK, request.id);
            nack.missing = Arrays.copyOf(gaps, n);
            peer.send(nack);
        }
        gapSince = n == 0 ? 0 : peer.now + 1000;
    }

    private void complete() throws IOException {
        stream.close();
        stream = null;
        try (InputStream in = Files.newInputStream(file)) {
            if (Files.size(file) != request.size || !MessageDigest.isEqual(
                    digest(in, null, request.size), request.hash)) throw new Invalid(INTEGRITY_FAILED);
        }
        ImageHeader.check(file, request.ext);
        if (job == null) {
            AttachmentStore.Entry entry = peer.store.commit(file, request, peer.now);
            file = null;
            reserved = false;
            publish(stored(entry));
        } else {
            try {
                job.cache.accept(request.ref, file, request.size);
            } catch (FileTooLargeException reducedLimit) {
                throw new Invalid(LIMIT_EXCEEDED);
            } catch (ClientStorage.CacheBusyException busy) {
                throw new Invalid(BUSY);
            }
            publish(new Frame(RECEIVED, request.id));
        }
    }

    private Frame stored(AttachmentStore.Entry entry) {
        request.ref = entry.ref;
        Frame reply = metadata(STORED);
        reply.ttlSeconds = AttachmentStore.TTL;
        return reply;
    }

    private void publish(Frame reply) {
        peer.trace(job == null ? "STORED" : "RECEIVED", request, count, count, request.size);
        peer.complete(this, reply);
        peer.send(reply);
    }

    void tick() throws IOException {
        if (job != null && job.cancelled()) {
            cancel();
        } else if (peer.now - progress >= Peer.TIMEOUT_MS) {
            throw new Invalid(TIMEOUT);
        } else if (retryAt != 0) {
            if (peer.now >= retryAt) {
                retryAt = 0;
                publicationStart = peer.now;
                peer.send(request);
            }
        } else if (!sending) {
            if (prefix != lastAck && peer.now - acknowledged >= 100) ack();
            if (gapSince != 0 && peer.now >= gapSince) missing();
        } else if (fin) {
            if (peer.now - finishSent >= 5000) {
                if (finRetries++ >= 2) throw new Invalid(TIMEOUT);
                finish();
            }
        } else if (ready) {
            // A small quantum shares the connection and server budget between active readers.
            for (int i = 0; i < 4; i++) {
                if (outgoing == null) {
                    outgoingIndex = repair.nextSetBit(0);
                    if (outgoingIndex < 0) {
                        if (sent == count || sent >= prefix + peer.limits.window) break;
                        outgoingIndex = sent;
                    }
                    outgoing = Frame.data(request.id, outgoingIndex, read(outgoingIndex),
                            outgoingIndex == sent ? peer.limits.features : 0).encode();
                }
                if (!peer.sendData(this, outgoing)) return;
                if (outgoingIndex == sent) sent++;
                else {
                    repair.clear(outgoingIndex);
                    retries[outgoingIndex]++;
                }
                outgoing = null;
            }
            if (sent == count && repair.isEmpty()) finish();
        }
    }

    private void finish() {
        // A normal upload cannot be published before FIN. Replays do not renew its lease.
        if (finishSent < 0) publicationStart = peer.now;
        peer.send(new Frame(FIN, request.id));
        fin = true;
        finishSent = peer.now;
    }

    private void cancel() {
        if (retryAt == 0) peer.send(new Frame(CANCEL, request.id));
        peer.complete(this, null);
    }

    private static byte[] digest(InputStream input, OutputStream snapshot, int max) throws IOException {
        MessageDigest hash;
        try {
            hash = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        byte[] buffer = new byte[MAX_CHUNK];
        long total = 0;
        int n;
        while ((n = input.read(buffer)) != -1) {
            if ((total += n) > max) throw new Invalid(LIMIT_EXCEEDED);
            hash.update(buffer, 0, n);
            if (snapshot != null) snapshot.write(buffer, 0, n);
        }
        return hash.digest();
    }

    private static void require(boolean condition) {
        if (!condition) throw new Invalid(INVALID_FRAME);
    }

    @Override public void close() {
        if (stream != null) {
            try { stream.close(); } catch (IOException ignored) {}
        }
        if (reader != null) reader.readers--;
        else AttachmentStore.delete(file);
        if (reserved) peer.store.release(request.size);
    }
}

package io.github.kituin.ChatImageCode.protocol;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;
import java.util.UUID;

import static io.github.kituin.ChatImageCode.protocol.Frame.*;
import static org.junit.jupiter.api.Assertions.*;

/** Drive the real server worker on a synthetic monotonic clock, one Play connection per sink. */
class PeerTest {
    private static final byte[] IMAGE = bmp(64, 48); // Two full 4 KiB chunks and a short tail.
    private final List<Viewer> peers = new ArrayList<>();
    private final AttachmentStore store = new AttachmentStore(2L * IMAGE.length, 2L * IMAGE.length);
    private long sequence;
    private long now = 1;

    @AfterEach
    void close() {
        for (Viewer peer : peers) peer.disconnect();
        store.close();
    }

    @Test
    void noServerTrafficWithoutHandshakeAndLateHelloCannotReviveConnection() {
        Viewer silent = new Viewer();
        silent.send(put(), new Frame(FIN, id()));
        silent.empty();
        silent.tick(3000);
        assertFalse(silent.peer.open());
        silent.send(hello(GZIP, MAX_FILE, MIN_CHUNK, 3));
        silent.empty();

        Viewer alive = new Viewer();
        alive.send(hello(255, MAX_FILE, MIN_CHUNK, MAX_WINDOW));
        Frame welcome = alive.pop(WELCOME, ZERO);
        assertEquals(10 << 20, welcome.maxFile);
        assertEquals(8, welcome.window);
        assertEquals(MIN_CHUNK, welcome.maxChunk);
        assertEquals(DIRECTIONAL_LIMITS | (Boolean.getBoolean("chatimage.raw") ? RAW : codecs()), welcome.features);
        alive.send(hello(0, 1, MAX_CHUNK, 1));
        alive.empty();
        assertEquals(welcome.window, alive.peer.limits.window);
    }

    @Test
    void clientQueueReservesSlotsByDirectionEvenBeforeNegotiation() {
        Peer client = new Peer(new Object(), bytes -> fail("No handshake tick yet"), null);
        for (int i = 0; i < 10; i++) {
            Peer.Job job = new Peer.Job(Paths.get("sample.png"), null);
            client.submit(job);
            assertFalse(job.upload.isDone());
        }
        Peer.Job overflow = new Peer.Job(Paths.get("overflow.png"), null);
        client.submit(overflow);
        assertTrue(overflow.upload.isCompletedExceptionally());
        assertEquals(BUSY, ((Invalid) assertThrows(java.util.concurrent.CompletionException.class,
                overflow.upload::join).getCause()).code);
        client.stop(UNAVAILABLE);
        client.dispose();
    }

    @Test
    void busyAdmissionWaitsThenUsesFreshIdsAndTheOriginalSnapshot(@TempDir Path folder) throws Exception {
        Queue<Frame> output = new ArrayDeque<>();
        Peer client = new Peer(new Object(), bytes -> output.add(decode(bytes)), null);
        try {
            Path source = Files.write(folder.resolve("original.bmp"), IMAGE);
            Peer.Job job = new Peer.Job(source, null);
            client.submit(job);
            client.tick(now);
            Frame hello = output.remove();
            // A malformed late task from another transfer cannot veto negotiation.
            client.enqueue(Arrays.copyOf(part(put(), 0, RAW).encode(), 18));
            client.enqueue(hello.welcome(hello(RAW, MAX_FILE, MIN_CHUNK, 3)).encode());
            client.tick(now);
            Frame put = output.remove();
            assertEquals(PUT, put.type);
            Files.delete(source);
            for (int i = 0; i < 2; i++) {
                client.enqueue(error(put.id, BUSY, 1200).encode());
                client.tick(now);
                client.enqueue(error(put.id, UNAVAILABLE, 0).encode());
                client.tick(now += 1199);
                assertTrue(output.isEmpty());
                assertFalse(job.upload.isDone());
                client.tick(++now);
                Frame retry = output.remove();
                assertEquals(PUT, retry.type);
                assertNotEquals(put.id, retry.id);
                assertArrayEquals(put.hash, retry.hash);
                assertEquals(put.size, retry.size);
                assertEquals(put.ext, retry.ext);
                put = retry;
            }
            Frame accept = new Frame(ACCEPT, put.id);
            accept.chunkSize = MIN_CHUNK;
            client.enqueue(accept.encode());
            client.tick(now);
            for (int index = 0; index < 3; index++) {
                assertArrayEquals(part(put, index, RAW).encode(), output.remove().encode());
            }
            assertEquals(FIN, output.remove().type);
            client.enqueue(error(put.id, BUSY, 1000).encode());
            client.tick(now);
            assertTrue(job.upload.isCompletedExceptionally());
            client.tick(now += 1000);
            assertTrue(output.isEmpty(), "Never restart a stream after ACCEPT");
        } finally {
            client.stop(UNAVAILABLE);
            client.dispose();
        }
    }

    @Test
    void repeatedBusyRepliesCannotRetryForeverOrDuplicateDownloads() {
        Queue<Frame> output = new ArrayDeque<>();
        Peer client = new Peer(new Object(), bytes -> output.add(decode(bytes)), null);
        try {
            client.tick(now);
            client.enqueue(output.remove().welcome(hello(RAW, MAX_FILE, MIN_CHUNK, 3)).encode());
            String ref = ref(id(), ext("bmp"));
            client.submit(new Peer.Job(null, ref));
            client.tick(now);
            for (int i = 0; i < 3; i++) {
                Frame get = output.remove();
                assertEquals(GET, get.type);
                assertEquals(ref, get.ref);
                client.enqueue(error(get.id, BUSY, 0).encode());
                client.tick(now);
                assertTrue(output.isEmpty());
                if (i < 2) client.submit(new Peer.Job(null, ref));
                client.tick(now += 1000);
            }
            client.tick(now += 60_000);
            assertTrue(output.isEmpty());
        } finally {
            client.stop(UNAVAILABLE);
            client.dispose();
        }
    }

    @Test
    void reuseRequiresNegotiationAndTheSameConnectionAndIssuesIndependentRefs() throws Exception {
        Viewer sender = new Viewer(true);
        sender.send(hello(REUSE, MAX_FILE, MIN_CHUNK, 3));
        assertEquals(REUSE, sender.pop(WELCOME, ZERO).features);
        Frame original = put();
        sender.transfer(original);
        Frame first = sender.pop(STORED, original.id);
        now += 1000;
        Frame again = put();
        sender.send(again);
        Frame second = sender.pop(STORED, again.id);
        assertNotEquals(first.ref, second.ref);
        sender.send(new Frame(FIN, again.id));
        assertEquals(second.ref, sender.pop(STORED, again.id).ref);
        AttachmentStore.Entry a = store.acquire(first.ref, now);
        AttachmentStore.Entry b = store.acquire(second.ref, now);
        assertEquals(a.file, b.file);
        a.readers--;
        b.readers--;

        // An identical digest does not allow another publisher to probe or reuse the original.
        Viewer other = new Viewer(true);
        other.send(hello(REUSE, MAX_FILE, MIN_CHUNK, 3));
        other.pop(WELCOME, ZERO);
        other.begin();
        other.disconnect();
        Frame mismatch = put();
        mismatch.ext = ext("gif");
        sender.send(mismatch);
        sender.pop(ACCEPT, mismatch.id);
        sender.send(new Frame(CANCEL, mismatch.id));
        now += AttachmentStore.TTL * 1000L - 500;
        store.sweep(now);
        assertThrows(Invalid.class, () -> store.acquire(first.ref, now));
        assertArrayEquals(IMAGE, Files.readAllBytes(b.file));
        store.sweep(now + 60_000);
        assertFalse(Files.exists(b.file));
    }

    @Test
    void outOfOrderDuplicatesAndFinReplayCommitOnlyOnce() throws Exception {
        Viewer sender = connect(GZIP, 3);
        Frame put = sender.begin();
        sender.send(part(put, 0, RAW), part(put, 2, RAW));
        sender.empty();
        sender.tick(100);
        assertEquals(1, sender.pop(ACK, put.id).next);
        assertArrayEquals(new int[]{1}, sender.pop(NACK, put.id).missing);
        sender.send(part(put, 0, sender.peer.limits.features), part(put, 1, RAW));
        assertEquals(3, sender.pop(ACK, put.id).next);
        sender.empty(); // ACK(N) cannot publish anything.
        Frame fin = new Frame(FIN, put.id);
        sender.send(fin);
        Frame stored = sender.pop(STORED, put.id);
        assertEquals(IMAGE.length, stored.size);
        assertEquals(ext("bmp"), ext(stored.ref));
        assertArrayEquals(put.hash, stored.hash);
        assertEquals(AttachmentStore.TTL, stored.ttlSeconds);
        AttachmentStore.Entry entry = store.acquire(stored.ref, now);
        assertArrayEquals(IMAGE, Files.readAllBytes(entry.file));
        entry.readers--;

        sender.send(fin, fin, part(put, 2, RAW));
        for (int i = 0; i < 2; i++) assertArrayEquals(stored.encode(), sender.pop(STORED, put.id).encode());
        sender.empty();
        store.reserve(IMAGE.length, now); // A second commit would exhaust this store.
        store.release(IMAGE.length);
        sender.tick(120_000);
        sender.send(fin);
        sender.empty();
        sender.send(put);
        sender.error(put.id, INVALID_FRAME);
    }

    @Test
    void earlyFinRequestsOnlyMissingDataAndLimitsRepairs() {
        Viewer sender = connect(RAW, 3);
        Frame put = sender.begin();
        Frame fin = new Frame(FIN, put.id);
        sender.send(part(put, 1, RAW), fin, fin, fin);
        for (int i = 0; i < 2; i++) assertArrayEquals(new int[]{0, 2}, sender.pop(NACK, put.id).missing);
        sender.empty();
        sender.send(part(put, 2, RAW), part(put, 0, RAW), fin);
        assertEquals(3, sender.pop(ACK, put.id).next);
        sender.pop(STORED, put.id);
        sender.empty();
    }

    @Test
    void lostFirstRepairRequestRetainsFinAsEvidenceForTheTail() {
        Viewer sender = connect(RAW, 3);
        Frame put = sender.begin();
        Frame fin = new Frame(FIN, put.id);
        sender.send(part(put, 0, RAW), fin);
        assertArrayEquals(new int[]{1, 2}, sender.pop(NACK, put.id).missing);
        sender.send(part(put, 1, RAW));
        sender.tick(1000);
        assertEquals(2, sender.pop(ACK, put.id).next);
        assertArrayEquals(new int[]{2}, sender.pop(NACK, put.id).missing);
        sender.tick(1000);
        sender.empty();
        sender.send(part(put, 2, RAW), fin);
        sender.pop(ACK, put.id);
        sender.pop(STORED, put.id);
    }

    @Test
    void badFramesAbortActiveUploadAndNeverPublishUntrustedData() {
        Viewer sender = connect(RAW, 2);
        Frame put = sender.begin();
        sender.send(part(put, 2, RAW));
        sender.error(put.id, INVALID_FRAME); // Beyond the granted window.

        put = sender.begin();
        sender.send(part(put, 0, GZIP));
        sender.error(put.id, UNSUPPORTED_CODEC);
        put = sender.begin();
        sender.send(part(put, 0, RAW), part(put, 1, RAW));
        assertEquals(2, sender.pop(ACK, put.id).next);
        sender.send(data(put.id, 2, new byte[MIN_CHUNK], RAW));
        sender.error(put.id, INVALID_FRAME);

        put = sender.begin();
        Frame changed = part(put, 0, RAW);
        changed.payload[0] ^= 1;
        sender.send(part(put, 0, RAW), changed);
        sender.error(put.id, INTEGRITY_FAILED);
        sender.send(new Frame(FIN, put.id));
        sender.empty();

        put = sender.begin();
        sender.send(new Frame(RECEIVED, put.id));
        sender.error(put.id, INVALID_FRAME);
        put = sender.begin();
        byte[] wire = part(put, 0, RAW).encode();
        sender.peer.enqueue(Arrays.copyOf(wire, wire.length - 1));
        sender.tick(0);
        sender.error(put.id, INVALID_FRAME);

        put = sender.begin();
        sender.send(error(put.id, STORAGE_ERROR, 0), part(put, 0, RAW), new Frame(FIN, put.id));
        sender.empty();
        assertAllCapacityFree();
    }

    @Test
    void hashMismatchBadExtensionAndOversizedImageReleaseReservation() {
        Viewer sender = connect(RAW, 3);
        Frame put = put();
        put.hash[3] ^= 1;
        sender.transfer(put);
        sender.error(put.id, INTEGRITY_FAILED);
        put = put();
        put.ext = ext("png");
        sender.transfer(put);
        sender.error(put.id, UNSUPPORTED_IMAGE);

        byte[] oversized = IMAGE.clone();
        ByteBuffer.wrap(oversized).order(ByteOrder.LITTLE_ENDIAN).putInt(18, 16385);
        put = put();
        put.hash = digest(oversized);
        sender.send(put);
        sender.pop(ACCEPT, put.id);
        sender.send(data(put.id, 0, Arrays.copyOf(oversized, MIN_CHUNK), RAW),
                part(put, 1, RAW), part(put, 2, RAW), new Frame(FIN, put.id));
        sender.pop(ACK, put.id);
        sender.error(put.id, UNSUPPORTED_IMAGE);
        assertAllCapacityFree();
    }

    @Test
    void cancellationDisconnectAndDuplicateOnlyTimeoutReleaseQuota() {
        Viewer sender = connect(RAW, 3);
        Frame first = sender.begin();
        Frame second = sender.begin();
        Viewer other = connect(RAW, 3);
        Frame blocked = put();
        other.send(blocked);
        other.error(blocked.id, LIMIT_EXCEEDED);
        sender.send(new Frame(CANCEL, first.id), part(first, 1, RAW), new Frame(FIN, first.id));
        sender.empty();
        other.begin();
        other.disconnect();
        sender.send(part(second, 0, RAW));
        sender.tick(59_999);
        assertEquals(1, sender.pop(ACK, second.id).next);
        sender.send(part(second, 0, RAW));
        sender.tick(1);
        sender.error(second.id, TIMEOUT);
        assertAllCapacityFree();
    }

    @Test
    void boundedWaitingQueueAndCancelledJobsNeverAcquireQuota() {
        Viewer sender = connect(RAW, 3);
        Frame first = sender.begin();
        sender.begin();
        Frame[] waiting = new Frame[8];
        Arrays.setAll(waiting, i -> put());
        sender.send(waiting);
        sender.empty();
        Frame busy = put();
        sender.send(busy);
        assertTrue(sender.error(busy.id, BUSY).retryAfterMs > 0);
        sender.send(new Frame(CANCEL, waiting[0].id), new Frame(CANCEL, first.id));
        sender.pop(ACCEPT, waiting[1].id);
        sender.empty();
        sender.disconnect();
        assertAllCapacityFree();
    }

    @Test
    void invalidOrExpiredQueuedRequestsNeverStartWhenASlotOpens() {
        Viewer sender = connect(RAW, 3);
        Frame first = sender.begin();
        Frame second = sender.begin();
        Frame early = put(), duplicate = put(), expired = put();
        sender.send(early, duplicate, expired);
        sender.send(part(early, 0, RAW));
        sender.error(early.id, INVALID_FRAME);
        sender.send(duplicate);
        sender.error(duplicate.id, INVALID_FRAME);
        sender.tick(59_000);
        sender.send(part(first, 0, RAW), part(second, 0, RAW));
        sender.pop(ACK, first.id);
        sender.pop(ACK, second.id);
        sender.tick(1000);
        sender.error(expired.id, TIMEOUT);
        sender.send(new Frame(CANCEL, first.id), new Frame(CANCEL, second.id));
        sender.empty();
        assertAllCapacityFree();
    }

    @Test
    void controlTrafficCountsAgainstTheNextBurstAndFractionalCreditAccumulates() {
        RateLimit limit = new RateLimit(4001);
        limit.debit(1000, 100);
        assertTrue(limit.allows(1000, 900));
        assertFalse(limit.allows(1000, 901));
        limit.debit(1000, 901); // A control frame may borrow against the next DATA grant.
        for (long tick = 1001; tick < 2000; tick++) {
            assertTrue(limit.allows(tick, 3));
            limit.debit(tick, 4);
        }
        assertTrue(limit.allows(2000, 4));
        assertFalse(limit.allows(2000, 5));
    }

    @Test
    void concurrentUploadsShareRefillsAndWaitingJobsHaveDeadlines(@TempDir Path folder) throws Exception {
        Queue<Frame> output = new ArrayDeque<>();
        Peer client = new Peer(new Object(), bytes -> output.add(decode(bytes)), null);
        try {
            Path source = Files.write(folder.resolve("large.bmp"), bmp(512, 512));
            client.tick(now);
            client.enqueue(output.remove().welcome(hello(RAW, MAX_FILE, MAX_CHUNK, 8)).encode());
            client.submit(new Peer.Job(source, null));
            client.submit(new Peer.Job(source, null));
            Peer.Job waiting = new Peer.Job(source, null);
            client.submit(waiting);
            client.tick(now);
            Frame first = output.remove(), second = output.remove();
            assertTrue(output.isEmpty());
            for (Frame put : Arrays.asList(first, second)) {
                Frame accept = new Frame(ACCEPT, put.id);
                accept.chunkSize = MAX_CHUNK;
                client.enqueue(accept.encode());
            }
            client.tick(now);
            client.tick(now);
            // The initial 256 KiB bucket holds ten full RAW frames.
            assertEquals(10, output.size());
            output.clear();
            for (Frame put : Arrays.asList(second, first)) {
                client.tick(now += 24);
                Frame data = output.remove();
                assertEquals(DATA, data.type);
                assertEquals(put.id, data.id);
                assertTrue(output.isEmpty());
            }
            client.enqueue(ack(first.id, 1).encode());
            client.enqueue(ack(second.id, 1).encode());
            client.tick(now += 59_952);
            assertTrue(waiting.upload.isCompletedExceptionally());
            assertEquals(TIMEOUT, ((Invalid) assertThrows(java.util.concurrent.CompletionException.class,
                    waiting.upload::join).getCause()).code);
        } finally {
            client.stop(UNAVAILABLE);
            client.dispose();
        }
    }

    @Test
    void inboxOverloadAndNegotiatedFileLimits() {
        Viewer small = new Viewer();
        small.send(hello(0, IMAGE.length - 1, MIN_CHUNK, 1));
        small.pop(WELCOME, ZERO);
        Frame tooLarge = put();
        small.send(tooLarge);
        small.error(tooLarge.id, LIMIT_EXCEEDED);
        Viewer sender = connect(RAW, 3);
        Frame put = sender.begin();
        for (int i = 0; i < 100; i++) sender.peer.enqueue(part(put, 0, RAW).encode());
        assertFalse(sender.peer.open());
        sender.disconnect();
        assertAllCapacityFree();
    }

    @Test
    void independentViewersCanReadAfterPublisherLeavesWithPerConnectionCodecs() throws Exception {
        String ref = publishAndLeave();
        UUID sharedId = id(); // Same ID is legal on separate Play connections.
        List<Viewer> viewers = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            Viewer viewer = connect(i % 4, 3);
            Frame meta = viewer.get(sharedId, ref);
            assertEquals(IMAGE.length, meta.size);
            assertArrayEquals(digest(IMAGE), meta.hash);
            assertEquals(0, meta.start);
            assertEquals(MIN_CHUNK, meta.chunkSize);
            viewers.add(viewer);
        }
        AttachmentStore.Entry entry = store.acquire(ref, now);
        entry.readers--;
        assertEquals(viewers.size(), entry.readers);
        for (Viewer viewer : viewers) {
            viewer.send(ack(sharedId, 0));
            int features = viewer.peer.limits.features;
            ByteArrayOutputStream restored = new ByteArrayOutputStream();
            for (int i = 0; i < 3; i++) {
                Frame data = viewer.pop(DATA, sharedId);
                assertEquals(i, data.index);
                assertEquals((features & ZSTD) != 0 ? ZSTD : features & GZIP, data.codec);
                restored.write(data.unpack(features));
            }
            assertArrayEquals(IMAGE, restored.toByteArray());
            viewer.pop(FIN, sharedId);
            viewer.send(ack(sharedId, 3), new Frame(RECEIVED, sharedId));
            viewer.empty();
        }
        assertEquals(0, entry.readers);
        store.close();
        assertFalse(Files.exists(entry.file));
    }

    @Test
    void downloadWindowDoesNotGrowOnDuplicateAckOrPermitUnsentAcknowledgements() {
        String ref = publishAndLeave();
        Viewer viewer = connect(RAW, 1);
        UUID download = id();
        viewer.get(download, ref);
        viewer.send(ack(download, 0));
        assertEquals(0, viewer.pop(DATA, download).index);
        viewer.send(ack(download, 0));
        viewer.empty();
        viewer.send(ack(download, 1));
        assertEquals(1, viewer.pop(DATA, download).index);
        viewer.send(ack(download, 3));
        viewer.error(download, INVALID_FRAME);

        download = id();
        viewer.get(download, ref);
        viewer.send(ack(download, 0));
        viewer.pop(DATA, download);
        viewer.send(nack(download, 1));
        viewer.error(download, INVALID_FRAME);
    }

    @Test
    void repairAndFinalReceiptTimeoutAreBoundedAndReleaseReader() {
        String ref = publishAndLeave();
        Viewer viewer = connect(GZIP, 3);
        UUID download = id();
        viewer.get(download, ref);
        viewer.firstWindow(download);
        for (int i = 0; i < 2; i++) {
            viewer.send(nack(download, 1));
            Frame repair = viewer.pop(DATA, download);
            assertEquals(1, repair.index);
            assertArrayEquals(part(new Frame(GET, download), 1, RAW).payload, repair.unpack(viewer.peer.limits.features));
            viewer.pop(FIN, download);
        }
        viewer.send(nack(download, 1));
        viewer.error(download, INVALID_FRAME);

        download = id();
        viewer.get(download, ref);
        viewer.firstWindow(download);
        viewer.send(ack(download, 3));
        for (int i = 0; i < 2; i++) {
            viewer.tick(4999);
            viewer.empty();
            viewer.tick(1);
            viewer.pop(FIN, download);
        }
        viewer.tick(5000);
        viewer.error(download, TIMEOUT);
        AttachmentStore.Entry entry = store.acquire(ref, now);
        assertEquals(1, entry.readers);
        entry.readers--;
    }

    @Test
    void expiryDeniesNewReadersWhilePreservingActiveOne() {
        String ref = publishAndLeave();
        Viewer viewer = connect(RAW, 3);
        now += AttachmentStore.TTL * 1000L - 10;
        UUID download = id();
        viewer.get(download, ref);
        AttachmentStore.Entry entry = store.acquire(ref, now);
        entry.readers--;
        now += 11;
        store.sweep(now);
        assertTrue(Files.exists(entry.file));
        UUID late = id();
        viewer.send(request(late, ref));
        viewer.error(late, UNAVAILABLE);
        viewer.firstWindow(download);
        viewer.send(new Frame(RECEIVED, download));
        store.sweep(now + 60_000);
        assertFalse(Files.exists(entry.file));
    }

    private Viewer connect(int features, int window) {
        Viewer viewer = new Viewer();
        viewer.send(hello(features, MAX_FILE, MIN_CHUNK, window));
        viewer.pop(WELCOME, ZERO);
        viewer.empty();
        return viewer;
    }

    private String publishAndLeave() {
        Viewer sender = connect(GZIP, 3);
        Frame put = put();
        sender.transfer(put);
        String ref = sender.pop(STORED, put.id).ref;
        sender.disconnect();
        return ref;
    }

    private void assertAllCapacityFree() {
        int capacity = 2 * IMAGE.length;
        store.reserve(capacity, now);
        assertThrows(Invalid.class, () -> store.reserve(1, now));
        store.release(capacity);
    }

    private final class Viewer {
        final Queue<Frame> output = new ArrayDeque<>();
        final Peer peer;

        Viewer() {
            this(false);
        }

        Viewer(boolean reuse) {
            peer = new Peer(new Object(), bytes -> output.add(decode(bytes)), store, reuse);
            peers.add(this);
        }

        void disconnect() {
            peer.stop(UNAVAILABLE);
            peer.dispose();
        }

        void tick(long elapsed) {
            now += elapsed;
            peer.tick(now);
        }

        void send(Frame... frames) {
            for (Frame frame : frames) peer.enqueue(frame.encode());
            tick(0);
        }

        void empty() {
            assertTrue(output.isEmpty(), () -> "Unexpected frame " + output.peek().type);
        }

        Frame pop(int type, UUID id) {
            Frame frame = output.poll();
            assertNotNull(frame, "Missing frame " + type);
            assertEquals(type, frame.type);
            assertEquals(id, frame.id);
            return frame;
        }

        Frame error(UUID id, int code) {
            Frame error = pop(ERROR, id);
            assertEquals(code, error.code);
            empty();
            return error;
        }

        Frame begin() {
            Frame put = put();
            send(put);
            Frame accept = pop(ACCEPT, put.id);
            assertEquals(MIN_CHUNK, accept.chunkSize);
            assertEquals(0, accept.start);
            return put;
        }

        void transfer(Frame put) {
            send(put);
            pop(ACCEPT, put.id);
            int features = peer.limits.features;
            send(part(put, 0, features), part(put, 1, RAW), part(put, 2, features), new Frame(FIN, put.id));
            assertEquals(3, pop(ACK, put.id).next);
        }

        Frame get(UUID id, String ref) {
            send(request(id, ref));
            Frame meta = pop(META, id);
            empty(); // No DATA before ACK(0).
            return meta;
        }

        void firstWindow(UUID id) {
            send(ack(id, 0));
            for (int i = 0; i < 3; i++) assertEquals(i, pop(DATA, id).index);
            pop(FIN, id);
            empty();
        }
    }

    private UUID id() {
        return new UUID(0, ++sequence);
    }

    private Frame put() {
        Frame frame = new Frame(PUT, id());
        frame.size = IMAGE.length;
        frame.ext = ext("bmp");
        frame.hash = digest(IMAGE);
        return frame;
    }

    private static Frame part(Frame put, int index, int features) {
        int offset = index * MIN_CHUNK;
        return data(put.id, index, Arrays.copyOfRange(IMAGE, offset, Math.min(IMAGE.length, offset + MIN_CHUNK)), features);
    }

    private static Frame request(UUID id, String ref) {
        Frame frame = new Frame(GET, id);
        frame.ref = ref;
        return frame;
    }

    private static Frame ack(UUID id, int next) {
        Frame frame = new Frame(ACK, id);
        frame.next = next;
        return frame;
    }

    private static Frame nack(UUID id, int index) {
        Frame frame = new Frame(NACK, id);
        frame.missing = new int[]{index};
        return frame;
    }

    private static byte[] digest(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static byte[] bmp(int width, int height) {
        int pixels = width * height * 3;
        ByteBuffer bmp = ByteBuffer.allocate(54 + pixels).order(ByteOrder.LITTLE_ENDIAN);
        bmp.put((byte) 'B').put((byte) 'M').putInt(bmp.capacity()).putInt(0).putInt(54);
        bmp.putInt(40).putInt(width).putInt(height).putShort((short) 1).putShort((short) 24).putInt(0).putInt(pixels);
        return bmp.array();
    }
}

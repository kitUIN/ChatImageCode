package io.github.kituin.ChatImageCode.protocol;

import io.github.kituin.ChatImageCode.protocol.AttachmentStore.Entry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static io.github.kituin.ChatImageCode.protocol.Frame.*;
import static org.junit.jupiter.api.Assertions.*;

class AttachmentDirectoryTest {
    @TempDir Path root;
    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");

    private Frame put() throws Exception {
        Frame put = new Frame(PUT, UUID.randomUUID());
        put.size = PNG.length;
        put.hash = MessageDigest.getInstance("SHA-256").digest(PNG);
        put.ext = ext("png");
        return put;
    }

    private Entry publish(AttachmentStore store, long now) throws Exception {
        store.reserve(PNG.length, now);
        Path pending = Files.write(store.stage(), PNG);
        return store.commit(pending, put(), now);
    }

    private void assertPublished(String ref) throws IOException {
        assertArrayEquals(PNG, Files.readAllBytes(root.resolve(ref.substring(5))));
    }

    private long publishedFiles() throws IOException {
        try (Stream<Path> files = Files.list(root)) {
            return files.filter(Files::isRegularFile).count();
        }
    }

    @Test void publishOnlyVerifiedBytesAndKeepEachRefAfterSenderDisconnects() throws Exception {
        try (AttachmentStore store = new AttachmentStore(root, 3)) {
            Queue<Frame> replies = new ArrayDeque<>();
            Peer sender = new Peer(new Object(), bytes -> replies.add(decode(bytes)), store, true);
            sender.enqueue(hello(REUSE, MAX_FILE, MAX_CHUNK, 1).encode());
            sender.tick(0);
            assertEquals(WELCOME, replies.remove().type);
            for (int attempt = 0; attempt < 3; attempt++) {
                Frame put = put();
                if (attempt == 1) put.hash[0] ^= 1;
                sender.enqueue(put.encode());
                sender.enqueue(data(put.id, 0, PNG, RAW).encode());
                sender.tick(1);
                assertEquals(ACCEPT, replies.remove().type);
                assertEquals(ACK, replies.remove().type);
                assertEquals(0, publishedFiles());
                sender.enqueue(new Frame(attempt == 0 ? CANCEL : FIN, put.id).encode());
                sender.tick(2);
                if (attempt == 1) assertEquals(INTEGRITY_FAILED, replies.remove().code);
                if (attempt < 2) assertEquals(0, publishedFiles());
            }
            Frame first = replies.remove();
            assertEquals(STORED, first.type);
            sender.enqueue(put().encode());
            sender.tick(3);
            Frame second = replies.remove();
            assertEquals(STORED, second.type);
            sender.stop(UNAVAILABLE);
            sender.dispose();
            assertNotEquals(first.ref, second.ref);
            assertPublished(first.ref);
            assertPublished(second.ref);
            assertEquals(2, publishedFiles());
            try (Stream<Path> files = Files.walk(root)) {
                assertFalse(files.anyMatch(file -> file.toString().endsWith(".part")));
            }
        }
    }

    @Test void countAppliesToNamesWhileBudgetCountsLinkedBytesOnce() throws Exception {
        try (AttachmentStore store = new AttachmentStore(root, 2, PNG.length, 2L * PNG.length)) {
            Entry a = publish(store, 1);
            Entry alias = store.reuse(a.ref, put(), 2);
            assertPublished(alias.ref);
            store.acquire(a.ref, 3).readers--;
            store.reserve(PNG.length, 4);
            store.release(PNG.length);
            assertPublished(alias.ref);
            assertEquals(BUSY, assertThrows(Invalid.class, () -> store.reuse(a.ref, put(), 5)).code);
            assertPublished(alias.ref);
            Entry b = publish(store, 120_005);
            assertFalse(Files.exists(alias.file));
            assertEquals(UNAVAILABLE, assertThrows(Invalid.class, () -> store.acquire(alias.ref, 120_006)).code);
            assertPublished(a.ref);
            assertPublished(b.ref);
            store.reserve(PNG.length, 120_007);
            store.release(PNG.length);
            assertFalse(Files.exists(a.file));
            assertPublished(b.ref);
        }
    }

    @Test void restartRestoresServerAccessOrderAndIgnoresForeignFilesEvenWithValidNames() throws Exception {
        Path foreign = Files.write(root.resolve("8c7db0745f2b44278de8bb35c5563862.png"), PNG);
        Path notes = Files.write(root.resolve("notes.txt"), new byte[]{42});
        Entry a, b;
        try (AttachmentStore store = new AttachmentStore(root, 2)) {
            a = publish(store, 1);
            b = publish(store, 2);
            store.acquire(a.ref, 3).readers--;
        }
        assertPublished(a.ref);
        assertPublished(b.ref);
        try (AttachmentStore restarted = new AttachmentStore(root, 1)) {
            restarted.sweep(0);
            assertFalse(Files.exists(b.file));
            Entry active = restarted.acquire(a.ref, 1);
            assertPublished(a.ref);
            restarted.sweep(AttachmentStore.TTL * 1000L);
            assertPublished(a.ref);
            active.readers--;
            restarted.sweep(AttachmentStore.TTL * 1000L + 60_000);
            assertFalse(Files.exists(a.file));
        }
        assertArrayEquals(PNG, Files.readAllBytes(foreign));
        assertArrayEquals(new byte[]{42}, Files.readAllBytes(notes));
    }

    @Test void restoringSharedFilesDoesNotCombineIndependentCopiesOfIdenticalBytes() throws Exception {
        Entry a, alias, b;
        try (AttachmentStore store = new AttachmentStore(root, 3)) {
            a = publish(store, 1);
            alias = store.reuse(a.ref, put(), 2);
            b = publish(store, 3);
        }
        try (AttachmentStore store = new AttachmentStore(root, 3, PNG.length, 2L * PNG.length)) {
            store.sweep(0);
            assertEquals(3, publishedFiles());
            assertEquals(BUSY, assertThrows(Invalid.class, () -> store.reserve(PNG.length, 1)).code);
            store.reserve(PNG.length, 120_001);
            store.release(PNG.length);
            assertFalse(Files.exists(a.file));
            assertFalse(Files.exists(alias.file));
            assertPublished(b.ref);
        }
    }

    @Test void externallyReplacedImageIsNeitherServedNorDeleted() throws Exception {
        try (AttachmentStore store = new AttachmentStore(root, 1)) {
            Entry a = publish(store, 1);
            Files.write(a.file, new byte[]{42});
            assertEquals(UNAVAILABLE, assertThrows(Invalid.class, () -> store.acquire(a.ref, 2)).code);
            assertPublished(publish(store, 120_003).ref);
            assertArrayEquals(new byte[]{42}, Files.readAllBytes(a.file));
        }
    }

    @Test void refuseNewPublicationWhenOnlySlotIsInUse() throws Exception {
        try (AttachmentStore store = new AttachmentStore(root, 1)) {
            Entry a = publish(store, 1);
            store.acquire(a.ref, 2);
            assertEquals(BUSY, assertThrows(Invalid.class, () -> store.reuse(a.ref, put(), 120_003)).code);
            assertPublished(a.ref);
            a.readers--;
            Entry replacement = store.reuse(a.ref, put(), 120_004);
            assertPublished(replacement.ref);
            assertFalse(Files.exists(a.file));
            assertEquals(1, publishedFiles());
        }
    }

    @Test void secondCommitCannotInvalidateAJustAcknowledgedAttachment() throws Exception {
        try (AttachmentStore store = new AttachmentStore(root, 1)) {
            Entry a = publish(store, 1);
            Queue<Frame> replies = new ArrayDeque<>();
            Peer sender = new Peer(new Object(), bytes -> replies.add(decode(bytes)), store);
            sender.enqueue(hello(RAW, MAX_FILE, MAX_CHUNK, 1).encode());
            Frame put = put();
            sender.enqueue(put.encode());
            sender.enqueue(data(put.id, 0, PNG, RAW).encode());
            sender.enqueue(new Frame(FIN, put.id).encode());
            sender.tick(120_000);
            assertEquals(WELCOME, replies.remove().type);
            assertEquals(ACCEPT, replies.remove().type);
            assertEquals(ACK, replies.remove().type);
            Frame rejected = replies.remove();
            assertEquals(ERROR, rejected.type);
            assertEquals(BUSY, rejected.code);
            assertPublished(a.ref);
            assertEquals(1, publishedFiles());
            try (Stream<Path> files = Files.walk(root)) {
                assertFalse(files.anyMatch(file -> file.toString().endsWith(".part")));
            }
            assertPublished(publish(store, 120_001).ref);
            assertFalse(Files.exists(a.file));
        }
    }

    @Test void slowRecoveryDoesNotDelayWelcomeOrLoseQueuedDownloadsAndCancellation() throws Exception {
        Entry original;
        try (AttachmentStore store = new AttachmentStore(root, 2)) {
            original = publish(store, 0);
        }
        ExecutorService indexer = Executors.newSingleThreadExecutor();
        CountDownLatch resume = new CountDownLatch(1);
        try (AttachmentStore store = new AttachmentStore(root, 2)) {
            indexer.submit(() -> resume.await(5, TimeUnit.SECONDS));
            store.maintain(0, indexer);
            Queue<Frame> replies = new ArrayDeque<>();
            Peer viewer = new Peer(new Object(), bytes -> replies.add(decode(bytes)), store);
            Frame get = new Frame(GET, UUID.randomUUID());
            get.ref = original.ref;
            Frame cancelled = put();
            viewer.enqueue(hello(RAW, MAX_FILE, MAX_CHUNK, 1).encode());
            viewer.enqueue(cancelled.encode());
            viewer.enqueue(get.encode());
            viewer.tick(0);
            assertEquals(WELCOME, replies.remove().type);
            viewer.enqueue(new Frame(CANCEL, cancelled.id).encode());
            viewer.tick(5000);
            assertTrue(store.recovering());
            assertTrue(replies.isEmpty());
            resume.countDown();
            indexer.submit(() -> {}).get(5, TimeUnit.SECONDS);
            store.maintain(5001, indexer);
            viewer.tick(5001);
            Frame meta = replies.remove();
            assertEquals(META, meta.type);
            assertEquals(get.id, meta.id);
            assertTrue(replies.isEmpty());
            viewer.stop(UNAVAILABLE);
            viewer.dispose();
        } finally {
            resume.countDown();
            indexer.shutdownNow();
        }
    }

    @Test void badDirectoryDoesNotStopTheWorkerOrReplaceExistingFiles() throws IOException {
        Path occupied = Files.write(root.resolve("occupied"), PNG);
        try (AttachmentStore store = new AttachmentStore(occupied, 1)) {
            store.sweep(0);
            assertEquals(STORAGE_ERROR, assertThrows(Invalid.class, () -> store.reserve(1, 1)).code);
            assertArrayEquals(PNG, Files.readAllBytes(occupied));
        }
    }
}

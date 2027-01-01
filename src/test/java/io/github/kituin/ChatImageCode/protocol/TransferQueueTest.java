package io.github.kituin.ChatImageCode.protocol;

import org.junit.jupiter.api.Test;

import java.nio.file.Paths;
import java.util.UUID;

import static io.github.kituin.ChatImageCode.protocol.Frame.*;
import static org.junit.jupiter.api.Assertions.*;

class TransferQueueTest {
    @Test void requestsWaitingForRecoveryRemainBoundedAndCanTimeOut() {
        TransferQueue queue = new TransferQueue();
        for (int i = 0; i < 8; i++) {
            assertFalse(queue.admit(new Frame(PUT, UUID.randomUUID()), 0, false));
        }
        assertEquals(BUSY, assertThrows(Invalid.class, () ->
                queue.admit(new Frame(GET, UUID.randomUUID()), 0, false)).code);
        assertNull(queue.poll(1, false));
        for (int i = 0; i < 8; i++) {
            assertTrue(queue.poll(Peer.TIMEOUT_MS, false).expired(Peer.TIMEOUT_MS));
        }
        assertNull(queue.poll(Peer.TIMEOUT_MS, false));
        assertTrue(queue.admit(new Frame(PUT, UUID.randomUUID()), Peer.TIMEOUT_MS, true));
    }

    @Test void timedOutDownloadCanBeRetriedWithoutReleasingAnotherTransfersSlot() {
        TransferQueue queue = new TransferQueue();
        Frame request = new Frame(GET, UUID.randomUUID());
        for (int i = 0; i < 4; i++) {
            request.ref = ref(UUID.randomUUID(), ext("png"));
            assertEquals(0, queue.offer(new Peer.Job(null, request.ref)));
            assertNotNull(queue.poll(10));
        }
        Peer.Job waiting = new Peer.Job(null, ref(UUID.randomUUID(), ext("png")));
        assertEquals(0, queue.offer(waiting));
        assertNull(queue.poll(10));
        long now = 10 + Peer.TIMEOUT_MS;
        assertSame(waiting, queue.poll(now));
        Peer.Job retry = new Peer.Job(null, waiting.ref);
        assertEquals(0, queue.offer(retry));
        assertNull(queue.poll(now));
        queue.release(request);
        assertSame(retry, queue.poll(now));
    }

    @Test void duplicateDownloadsShareOneSlotUntilRelease() {
        TransferQueue queue = new TransferQueue();
        Frame request = new Frame(GET, UUID.randomUUID());
        request.ref = "ci://00112233445546778899aabbccddeeff.gif";
        Peer.Job job = new Peer.Job(null, request.ref);
        assertEquals(0, queue.offer(job));
        assertEquals(0, queue.offer(new Peer.Job(null, request.ref)));
        assertSame(job, queue.poll(10));
        assertEquals(0, queue.offer(new Peer.Job(null, request.ref)));
        assertNull(queue.poll(11));
        queue.release(request);
        Peer.Job retry = new Peer.Job(null, request.ref);
        assertEquals(0, queue.offer(retry));
        assertSame(retry, queue.poll(12));
    }

    @Test void uploadsCannotConsumeDownloadSlotsOrBypassShutdown() {
        TransferQueue queue = new TransferQueue();
        for (int i = 0; i < 10; i++) assertEquals(0, queue.offer(new Peer.Job(Paths.get("image.png"), null)));
        assertEquals(BUSY, queue.offer(new Peer.Job(Paths.get("full.png"), null)));
        Peer.Job download = new Peer.Job(null, "ci://00112233445546778899aabbccddeeff.gif");
        assertEquals(0, queue.offer(download));
        assertNotNull(queue.poll(1).source);
        assertNotNull(queue.poll(1).source);
        assertSame(download, queue.poll(1));
        assertNull(queue.poll(1));
        queue.stop(UNAVAILABLE);
        assertEquals(UNAVAILABLE, queue.offer(new Peer.Job(Paths.get("late.png"), null)));
        assertEquals(8, queue.drain().size());
        assertTrue(queue.drain().isEmpty());
    }
}

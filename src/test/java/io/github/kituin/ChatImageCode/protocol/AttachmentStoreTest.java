package io.github.kituin.ChatImageCode.protocol;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static io.github.kituin.ChatImageCode.protocol.Frame.*;
import static org.junit.jupiter.api.Assertions.*;

class AttachmentStoreTest {
    @TempDir Path folder;
    private final AttachmentStore store = new AttachmentStore(8, 8);
    private final Frame put = new Frame(PUT, UUID.randomUUID());

    private AttachmentStore.Entry publish() throws IOException {
        put.size = 4;
        put.ext = ext("png");
        put.hash = new byte[32];
        store.reserve(4, 0);
        return store.commit(Files.write(Files.createTempFile(folder, "test", ".part"), new byte[4]), put, 0);
    }

    @AfterEach void close() {
        store.close();
    }

    @Test void recyclesColdContentEvenWhenAllFilesHaveAliases() throws IOException {
        AttachmentStore.Entry a = publish();
        AttachmentStore.Entry a2 = store.reuse(a.ref, put, 0);
        AttachmentStore.Entry b = publish();
        AttachmentStore.Entry b2 = store.reuse(b.ref, put, 0);
        store.acquire(a.ref, 120_001).readers--;
        store.reserve(4, 120_002);
        assertFalse(Files.exists(b.file));
        assertThrows(Invalid.class, () -> store.acquire(b2.ref, 120_003));
        assertTrue(Files.exists(a.file));
        assertSame(a2, store.acquire(a2.ref, 120_003));
        a2.readers--;
        store.release(4);
    }

    @Test void failedReservationLeavesColdHistoryAndInUseOrNewAliasesIntact() throws IOException {
        AttachmentStore.Entry a = publish();
        AttachmentStore.Entry b = publish();
        AttachmentStore.Entry b2 = store.reuse(b.ref, put, 120_001);
        assertEquals(BUSY, assertThrows(Invalid.class, () -> store.reserve(8, 120_002)).code);
        assertTrue(Files.exists(a.file));
        store.acquire(b.ref, 250_000);
        assertEquals(BUSY, assertThrows(Invalid.class, () -> store.reserve(8, 250_000)).code);
        assertTrue(Files.exists(a.file));
        assertTrue(Files.exists(b2.file));
        b.readers--;
        store.reserve(8, 250_001);
        assertFalse(Files.exists(a.file));
        assertFalse(Files.exists(b2.file));
        store.release(8);
    }
}

package io.github.kituin.ChatImageCode.protocol;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static io.github.kituin.ChatImageCode.protocol.Frame.*;
import static org.junit.jupiter.api.Assertions.*;

class ServerLifecycleTest {
    @TempDir Path folder;

    @AfterEach void close() {
        V2.disconnect(null);
        V2.stopServerAndWait();
    }

    @Test void storedReferencesCannotOutliveEvictionProtectionOrAShorterTtl() {
        V2.connect(new Object(), ignored -> {});
        Peer peer = (Peer) V2.session();
        String ref = ref(UUID.randomUUID(), ext("png"));
        assertTrue(new V2.Upload(peer, ref, AttachmentStore.TTL).reusable());
        V2.Upload old = new V2.Upload(peer, ref, AttachmentStore.TTL, -AttachmentStore.PROTECTION_MS - 1);
        assertFalse(old.valid());
        assertFalse(old.reusable());
        assertFalse(new V2.Upload(peer, ref, 1, -1001).valid());
    }

    @Test void changingWorldDoesNotStopAnIndependentClientAndNewServerUsesItsOwnLimits() throws Exception {
        Object client = new Object();
        V2.connect(client, bytes -> V2.clientReceive(client, decode(bytes)
                .welcome(hello(RAW, MAX_FILE, MAX_CHUNK, 8)).encode()));
        Object session = V2.session();
        assertNotNull(session);
        Path config = folder.resolve("chatimageconfig.json");
        String directory = folder.resolve("cache").toString().replace('\\', '/');
        for (int kib : new int[]{512, 2048}) {
            String json = "{\"MaxFileSize\":" + kib + ",\"serverCache\":{\"directory\":\"" + directory + "\"}}";
            Files.write(config, json.getBytes(StandardCharsets.UTF_8));
            assertTrue(V2.tryStartServer(folder));
            BlockingQueue<Frame> output = new LinkedBlockingQueue<>();
            V2.serverReceive(new Object(), hello(DIRECTIONAL_LIMITS, MAX_FILE, MAX_CHUNK, 8).encode(),
                    bytes -> output.add(decode(bytes)));
            Frame welcome = output.poll(3, TimeUnit.SECONDS);
            assertNotNull(welcome);
            assertEquals(WELCOME, welcome.type);
            assertEquals(kib * 1024, welcome.maxFile);
            V2.stopServer();
            assertSame(session, V2.session());
        }
    }
}

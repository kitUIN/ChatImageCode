package io.github.kituin.ChatImageCode.protocol;

import io.github.kituin.ChatImageCode.ChatImageConfig;
import io.github.kituin.ChatImageCode.ChatImageCodeInstance;
import io.github.kituin.ChatImageCode.ChatImageFrame;
import io.github.kituin.ChatImageCode.IClientAdapter;
import io.github.kituin.ChatImageCode.ImageAccess;
import io.github.kituin.ChatImageCode.ChatImageFrame.FrameError;
import io.github.kituin.ChatImageCode.ClientStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.zip.CRC32;

import static io.github.kituin.ChatImageCode.protocol.Frame.*;
import static org.junit.jupiter.api.Assertions.*;

/** Exercise both endpoints through the public byte-array boundary, including the real worker and disk cache. */
class V2IntegrationTest {
    @TempDir Path folder;
    private Path source;
    private final IClientAdapter originalAdapter = ChatImageCodeInstance.CLIENT_ADAPTER;

    @BeforeEach
    void setup() throws Exception {
        configureCache("sender");
        source = folder.resolve("picture.bmp");
        // More than one window, including a short final chunk.
        BufferedImage image = new BufferedImage(320, 256, BufferedImage.TYPE_3BYTE_BGR);
        for (int y = 0; y < image.getHeight(); y++) image.setRGB(y, y, 0xff0000 | y);
        assertTrue(ImageIO.write(image, "bmp", source.toFile()));
    }

    private void configureCache(String name) {
        ChatImageConfig config = new ChatImageConfig();
        config.cachePath = folder.resolve(name).toString();
        config.maxMemoryMB = 0;
        ClientStorage.configure(config);
        ClientStorage.clear();
    }

    @AfterEach
    void cleanup() {
        ChatImageCodeInstance.CLIENT_ADAPTER = originalAdapter;
        V2.disconnect(null);
        V2.stopServer();
        ClientStorage.clear();
        ClientStorage.configure(new ChatImageConfig());
    }

    @Test
    void uploadsUseOnlyTheCurrentServerLimitAndKeepClientProtection() throws Exception {
        ChatImageConfig local = new ChatImageConfig();
        local.MaxFileSize = 5120;
        ChatImageCodeInstance.CLIENT_ADAPTER = new IClientAdapter() {
            public int getMaxFileSize() { return local.MaxFileSize; }
            public int getTimeOut() { return 60; }
            public void checkCachePath() {}
            public <T> T getProcessMessage(int progress) { return null; }
            public <T> ChatImageFrame.TextureReader<T> loadTexture(InputStream input) {
                throw new AssertionError("Unexpected decode");
            }
        };

        Path cache = folder.resolve("custom cache");
        startServer(cache, 10240);
        Loopback first = new Loopback(ERROR);
        Path large = png(8 << 20);
        String ref = V2.upload(large).get(25, TimeUnit.SECONDS).ref;
        first.leave();
        assertArrayEquals(Files.readAllBytes(large), Files.readAllBytes(cache.resolve(ref.substring(5))));
        assertEquals(5120, local.MaxFileSize);
        assertFalse(ClientStorage.ContainImage(ref));
        Loopback smallReceiver = new Loopback(ERROR);
        V2.request(ref);
        assertEquals(LIMIT_EXCEEDED, smallReceiver.held().code);
        smallReceiver.leave();
        configureCache("next-connection");

        startServer(cache, 5120);
        Loopback second = new Loopback(ERROR);
        assertFailure(V2.upload(large), FrameError.FILE_TOO_LARGE);
        assertEquals(0, second.count(PUT));
        assertEquals(5120, local.MaxFileSize);
        second.leave();
        configureCache("larger-receiver");
        local.MaxFileSize = 10240;
        Loopback third = new Loopback(ERROR);
        V2.upload(png(5 << 20)).get(20, TimeUnit.SECONDS);
        assertFailure(V2.upload(png((5 << 20) + 1)), FrameError.FILE_TOO_LARGE);
        assertEquals(1, third.count(PUT));
        assertEquals(10240, local.MaxFileSize);
        // A lower upload limit does not hide a previously published larger file.
        V2.request(ref);
        assertEquals(RECEIVED, third.terminal().type);
        assertTrue(ClientStorage.ContainImage(ref));
        // Wait for the server to consume RECEIVED and close its file handle before cleanup.
        V2.request(Frame.ref(java.util.UUID.randomUUID(), ext("png")));
        assertEquals(UNAVAILABLE, third.held().code);
    }

    @Test
    void serverRejectsOversizePutBeforeAdmission() throws Exception {
        startServer(folder.resolve("cache"), 5120);
        Object connection = new Object();
        BlockingQueue<Frame> replies = new LinkedBlockingQueue<>();
        V2.serverReceive(connection, hello(DIRECTIONAL_LIMITS, MAX_FILE, MAX_CHUNK, 8).encode(),
                wire -> replies.add(decode(wire)));
        assertEquals(5 << 20, replies.poll(5, TimeUnit.SECONDS).maxFile);
        Frame put = new Frame(PUT, java.util.UUID.randomUUID());
        put.hash = new byte[32];
        put.ext = ext("png");
        put.size = (5 << 20) + 1;
        V2.serverReceive(connection, put.encode(), wire -> fail("Connection was replaced"));
        Frame error = replies.poll(5, TimeUnit.SECONDS);
        assertEquals(put.id, error.id);
        assertEquals(LIMIT_EXCEEDED, error.code);
    }

    private void startServer(Path cache, int kib) throws Exception {
        String json = "{\"MaxFileSize\":" + kib + ",\"serverCache\":{\"directory\":\""
                + cache.toString().replace('\\', '/') + "\",\"maxFiles\":4}}";
        Files.write(folder.resolve("chatimageconfig.json"), json.getBytes(StandardCharsets.UTF_8));
        V2.startServer(folder);
    }

    /** Pad a valid PNG with a private ancillary chunk immediately before IEND. */
    private Path png(int length) throws Exception {
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB), "png", png);
        byte[] base = png.toByteArray();
        Path image = folder.resolve(length + ".png");
        try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(image))) {
            out.write(base, 0, base.length - 12);
            byte[] padding = new byte[length - base.length - 12];
            byte[] tag = "paDd".getBytes(StandardCharsets.US_ASCII);
            CRC32 crc = new CRC32();
            crc.update(tag);
            crc.update(padding);
            out.writeInt(padding.length);
            out.write(tag);
            out.write(padding);
            out.writeInt((int) crc.getValue());
            out.write(base, base.length - 12, 12);
        }
        return image;
    }

    @Test
    void malformedHelloCannotClaimTheReplyChannel() throws Exception {
        Object link = new Object();
        BlockingQueue<Frame> accepted = new LinkedBlockingQueue<>();
        BlockingQueue<Frame> unexpected = new LinkedBlockingQueue<>();
        byte[] hello = Frame.hello(GZIP, MAX_FILE, MAX_CHUNK, 8).encode();
        byte[] invalid = hello.clone();
        invalid[17] = 1;
        V2.serverReceive(link, invalid, response -> unexpected.add(decode(response)));
        V2.serverReceive(link, hello, response -> accepted.add(decode(response)));
        Frame welcome = accepted.poll(5, TimeUnit.SECONDS);
        assertNotNull(welcome);
        assertEquals(WELCOME, welcome.type);
        assertTrue(unexpected.isEmpty());
        V2.serverDisconnect(link);
    }

    @Test
    void repeatedRequestsCannotRestartAFailedDownload() throws Exception {
        Loopback viewer = new Loopback(ERROR);
        String absent = Frame.ref(java.util.UUID.randomUUID(), ext("png"));
        V2.request(absent);
        Frame denied = viewer.held();
        assertEquals(UNAVAILABLE, denied.code);
        viewer.deliver(denied);
        // A second, independent request acts as a barrier on the incoming queue.
        V2.request(Frame.ref(java.util.UUID.randomUUID(), ext("png")));
        viewer.held();
        assertEquals(FrameError.ATTACHMENT_UNAVAILABLE, ClientStorage.getImage(absent).getError());
        for (int i = 0; i < 100; i++) V2.request(absent);
        V2.request(Frame.ref(java.util.UUID.randomUUID(), ext("gif")));
        Frame last = viewer.held();
        assertNotEquals(denied.id, last.id);
        assertEquals(3, viewer.count(GET));
    }

    @Test
    void viewerGetsOneVerifiedCopyAfterPublisherLeaves() throws Exception {
        byte[] original = Files.readAllBytes(source);
        Loopback sender = new Loopback(STORED);
        Object session = V2.session();
        CompletableFuture<V2.Upload> pending = V2.upload(session, source);
        Frame stored = sender.held();
        assertFalse(pending.isDone(), "The final ACK is not proof of storage");
        sender.deliver(stored);
        V2.Upload published = pending.get(10, TimeUnit.SECONDS);
        assertEquals(stored.ref, published.ref());
        assertTrue(published.valid());
        assertTrue(published.reusable());
        assertEquals(chunks(original.length, MAX_CHUNK), sender.count(DATA));
        assertTrue(ClientStorage.ContainImage(stored.ref));
        sender.leave();
        assertFalse(published.valid());
        assertFalse(published.reusable());
        Files.delete(source);
        configureCache("viewer");
        assertFalse(ClientStorage.ContainImage(stored.ref));

        Loopback viewer = new Loopback(META);
        assertNotSame(session, V2.session());
        sender.leave(); // A delayed disconnect must not tear down the new connection.
        assertNotNull(V2.session());
        assertFailure(V2.upload(session, source), FrameError.NO_ATTACHMENT_CHANNEL);
        V2.request(stored.ref);
        Frame meta = viewer.held();
        assertEquals(stored.ref, meta.ref);
        assertNotEquals(stored.id, meta.id);
        assertArrayEquals(stored.hash, meta.hash);
        for (int i = 0; i < 100; i++) V2.request(stored.ref);
        viewer.deliver(meta);
        Frame receipt = viewer.terminal();
        assertEquals(RECEIVED, receipt.type);
        assertEquals(meta.id, receipt.id);
        assertEquals(1, viewer.count(HELLO));
        assertEquals(0, viewer.count(PUT));
        assertEquals(1, viewer.count(GET));
        assertTrue(ClientStorage.ContainImage(stored.ref));
        try (Stream<Path> files = Files.list(folder.resolve("viewer/history"))) {
            Path[] contents = files.toArray(Path[]::new);
            assertEquals(1, contents.length);
            assertArrayEquals(original, Files.readAllBytes(contents[0]));
        }
    }

    @Test
    void confirmedUploadDoesNotRequireAFreePreviewSlot() throws Exception {
        ChatImageConfig noBacking = new ChatImageConfig();
        noBacking.diskCacheEnabled = false;
        noBacking.maxMemoryMB = 0;
        ClientStorage.configure(noBacking);
        ClientStorage.clear();
        Loopback sender = new Loopback(STORED);
        CompletableFuture<V2.Upload> pending = V2.upload(source);
        Frame stored = sender.held();
        sender.deliver(stored);
        assertEquals(stored.ref, pending.get(5, TimeUnit.SECONDS).ref);
        assertFalse(ClientStorage.ContainImage(stored.ref), "A preview must not force a decode");
        assertEquals(0, sender.count(ERROR));
        sender.leave();
        configureCache("fresh-viewer");
        Loopback viewer = new Loopback(0);
        V2.request(stored.ref);
        assertEquals(RECEIVED, viewer.terminal().type);
        assertEquals(1, viewer.count(GET));
    }

    @Test
    void closedPreviewDestinationCannotTurnStoredIntoAnError() throws Exception {
        Loopback sender = new Loopback(STORED);
        CompletableFuture<V2.Upload> pending = V2.upload(source);
        Frame stored = sender.held();
        ClientStorage.clear(); // Invalidate just the preview destination captured by the PUT.
        sender.deliver(stored);
        assertEquals(stored.ref, pending.get(5, TimeUnit.SECONDS).ref);
        assertFalse(ClientStorage.ContainImage(stored.ref));
        assertEquals(0, sender.count(ERROR));
    }

    @Test
    void loweredReceiveLimitRejectsBeforeDataAndBeforeFinalCacheWrite() throws Exception {
        Loopback author = new Loopback(0);
        String ref = V2.upload(source).get(10, TimeUnit.SECONDS).ref;
        author.leave();
        ChatImageConfig live = new ChatImageConfig();
        ChatImageCodeInstance.CLIENT_ADAPTER = new IClientAdapter() {
            public int getMaxFileSize() { return live.MaxFileSize; }
            public int getTimeOut() { return 60; }
            public void checkCachePath() {}
            public <T> T getProcessMessage(int progress) { return null; }
            public <T> ChatImageFrame.TextureReader<T> loadTexture(InputStream input) {
                throw new AssertionError("Unexpected decode");
            }
        };
        for (int hold : new int[]{META, FIN}) {
            configureCache("viewer-" + hold);
            live.MaxFileSize = 1024;
            Loopback viewer = new Loopback(hold);
            V2.request(ref);
            Frame reply = viewer.held();
            live.MaxFileSize = 64;
            viewer.deliver(reply);
            Frame error = viewer.terminal();
            assertEquals(ERROR, error.type);
            assertEquals(LIMIT_EXCEEDED, error.code);
            if (hold == META) assertEquals(0, viewer.count(ACK));
            assertEquals(FrameError.FILE_TOO_LARGE, ClientStorage.getImage(ref).getError());
            viewer.leave();
        }
    }

    @Test
    void batchWithInsufficientServerSlotsKeepsDraftInsteadOfSendingDeadLink() throws Exception {
        Path directory = folder.resolve("single-slot");
        String json = "{\"serverCache\":{\"maxFiles\":1,\"directory\":\""
                + directory.toString().replace('\\', '/') + "\"}}";
        Files.write(folder.resolve("chatimageconfig.json"), json.getBytes(StandardCharsets.UTF_8));
        V2.startServer(folder);
        Loopback sender = new Loopback(0);
        ImageAccess.Draft draft = new ImageAccess.Draft();
        String urls = ImageAccess.fileUri(source) + " " + ImageAccess.fileUri(png(1024));
        String text = draft.select(urls, "", "", 0);
        BlockingQueue<Runnable> game = new LinkedBlockingQueue<>();
        List<String> sent = new CopyOnWriteArrayList<>();
        for (int attempt = 0; attempt < 2; attempt++) {
            assertTrue(draft.intercept(text, true, game::add, sent::add));
            Runnable finish = game.poll(10, TimeUnit.SECONDS);
            assertNotNull(finish);
            finish.run();
            assertTrue(sent.isEmpty());
            assertEquals(2 + attempt, sender.count(PUT), "Only the missing attachment should retry");
        }
        try (Stream<Path> files = Files.list(directory)) {
            assertEquals(1, files.filter(Files::isRegularFile).count());
        }
    }

    @Test
    void zeroTtlAllowsCurrentSubmissionOnly() throws Exception {
        Loopback link = new Loopback(STORED);
        CompletableFuture<V2.Upload> pending = V2.upload(source);
        Frame stored = link.held();
        stored.ttlSeconds = 0;
        link.deliver(stored);
        V2.Upload result = pending.get(10, TimeUnit.SECONDS);
        assertTrue(result.valid());
        assertFalse(result.reusable());
        link.leave();
        assertFalse(result.valid());
    }

    @Test
    void tamperedStorageConfirmationCannotPublishOrPopulateCache() throws Exception {
        Loopback link = new Loopback(STORED);
        CompletableFuture<V2.Upload> pending = V2.upload(source);
        Frame stored = link.held();
        stored.hash[0] ^= 1;
        link.deliver(stored);
        assertFailure(pending, FrameError.INTEGRITY_FAILED);
        Frame error = link.terminal();
        assertEquals(ERROR, error.type);
        assertEquals(INTEGRITY_FAILED, error.code);
        assertEquals(stored.id, error.id);
        assertFalse(ClientStorage.ContainImage(stored.ref));
    }

    @Test
    void cancellingBeforeAcceptReleasesTheUploadWithoutSendingData() throws Exception {
        Loopback link = new Loopback(ACCEPT);
        CompletableFuture<V2.Upload> pending = V2.upload(source);
        Frame accept = link.held();
        assertTrue(pending.cancel(false));
        link.deliver(accept);
        Frame cancel = link.terminal();
        assertEquals(CANCEL, cancel.type);
        assertEquals(accept.id, cancel.id);
        assertEquals(0, link.count(DATA));
        assertEquals(0, link.count(FIN));
    }

    private static void assertFailure(CompletableFuture<V2.Upload> upload, FrameError expected) {
        ExecutionException failure = assertThrows(ExecutionException.class, () -> upload.get(10, TimeUnit.SECONDS));
        assertEquals(expected, V2.failure(failure.getCause()));
    }

    /** Hold one server frame type so tests can act on a specific state without sleeping on the worker. */
    private static final class Loopback {
        final Object client = new Object();
        final Object server = new Object();
        final List<Integer> requests = new CopyOnWriteArrayList<>();
        final BlockingQueue<Frame> held = new LinkedBlockingQueue<>();
        final BlockingQueue<Frame> terminal = new LinkedBlockingQueue<>();

        Loopback(int hold) {
            V2.connect(client, bytes -> {
                Frame request = decode(bytes);
                requests.add(request.type);
                V2.serverReceive(server, bytes, reply -> {
                    Frame response = decode(reply);
                    if (response.type == hold) held.add(response);
                    else V2.clientReceive(client, reply);
                });
                if (request.type == RECEIVED || request.type == CANCEL || request.type == ERROR) terminal.add(request);
            });
        }

        Frame held() throws InterruptedException {
            Frame frame = held.poll(10, TimeUnit.SECONDS);
            assertNotNull(frame, "Expected a server reply");
            return frame;
        }

        void deliver(Frame frame) {
            V2.clientReceive(client, frame.encode());
        }

        Frame terminal() throws InterruptedException {
            Frame frame = terminal.poll(10, TimeUnit.SECONDS);
            assertNotNull(frame, "Expected a terminal client frame");
            return frame;
        }

        int count(int type) {
            return Collections.frequency(requests, type);
        }

        void leave() {
            V2.disconnect(client);
            V2.serverDisconnect(server);
        }
    }
}

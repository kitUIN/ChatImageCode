package io.github.kituin.ChatImageCode;

import com.sun.net.httpserver.HttpServer;
import io.github.kituin.ChatImageCode.exception.FileTooLargeException;
import io.github.kituin.ChatImageCode.protocol.Frame;
import io.github.kituin.ChatImageCode.protocol.V2;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static io.github.kituin.ChatImageCode.ChatImageFrame.FrameError.*;
import static org.junit.jupiter.api.Assertions.*;

class ClientLifecycleTest {
    @TempDir Path folder;
    private final Adapter adapter = new Adapter();
    private final ChatImageConfig config = new ChatImageConfig();
    private byte[] png;

    @BeforeEach void setup() throws Exception {
        ChatImageCodeInstance.CLIENT_ADAPTER = adapter;
        config.cachePath = folder.toString();
        config.maxTextureMemoryMB = 0;
        ClientStorage.configure(config);
        ClientStorage.clear();
        BufferedImage pixels = new BufferedImage(4, 3, BufferedImage.TYPE_INT_ARGB);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(pixels, "png", output);
        png = output.toByteArray();
    }

    @AfterEach void cleanup() {
        ClientStorage.clear();
        ClientStorage.configure(new ChatImageConfig());
        ChatImageCodeInstance.CLIENT_ADAPTER = null;
        ChatImageConfig.configFile = null;
        ImageAccess.resetLocalPolicy();
    }

    @Test void historyRestoresFromMemoryWithoutNetwork() throws Exception {
        checkHistory();
        assertFalse(Files.exists(folder.resolve("history")));
    }

    @Test void historyRestoresFromDiskAndDisconnectRemovesCopies() throws Exception {
        config.maxMemoryMB = 0;
        ClientStorage.configure(config);
        checkHistory();
        try (java.util.stream.Stream<Path> files = Files.list(folder.resolve("history"))) {
            assertEquals(2, files.count());
        }
        ClientStorage.clear();
        assertFalse(ClientStorage.ContainImage("first"));
        try (java.util.stream.Stream<Path> files = Files.list(folder.resolve("history"))) {
            assertEquals(0, files.count());
        }
        assertEquals(3, adapter.released.size());
    }

    private void checkHistory() throws Exception {
        byte[] bytes = png.clone();
        ClientStorage.loadBytes("first", bytes);
        bytes[0] = 0;
        assertEquals(1, loaded("first").getId());
        ClientStorage.loadBytes("next", png);
        assertEquals(2, loaded("next").getId());
        await(() -> adapter.released.contains(1));
        assertTrue(ClientStorage.ContainImageAndCheck("first"));
        assertEquals(3, loaded("first").getId());
        assertEquals(3, adapter.count.get());
        await(() -> adapter.released.contains(2));
    }

    @Test void neverDropsLastCopyWhenBackingStoreIsFull() throws Exception {
        config.maxMemoryMB = 0;
        config.diskCacheEnabled = false;
        ClientStorage.configure(config);
        ClientStorage.loadBytes("a", png);
        loaded("a");
        ClientStorage.loadBytes("b", png);
        loaded("b");
        assertEquals(1, loaded("a").getId());
        assertTrue(adapter.released.isEmpty());
    }

    @Test void fullOriginalsLimitLastCopyTexturesAndAllowRetryAfterIncreasingSpace() throws Exception {
        config.maxTextureMemoryMB = 1;
        config.maxMemoryMB = 0;
        config.diskCacheEnabled = false;
        ClientStorage.configure(config);
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(256, 256, BufferedImage.TYPE_INT_ARGB), "png", encoded);
        byte[] quarter = encoded.toByteArray();
        for (int i = 0; i < 4; i++) {
            ClientStorage.loadBytes("pinned-" + i, quarter);
            assertEquals(256L * 1024, loaded("pinned-" + i).estimatedBytes());
        }
        Path selected = Files.write(folder.resolve("next.png"), quarter);
        ImageAccess.setLocalPolicy(file -> file.toPath().equals(selected));
        ChatImageCode image = ChatImageCode.lazy(ChatImageDescriptor.fromUrl(ImageAccess.fileUri(selected)));
        assertTrue(image.load(false));
        await(() -> image.getFrame().getError() == CACHE_FULL);
        for (int i = 0; i < 50; i++) assertTrue(image.load(false));
        assertEquals(4, adapter.count.get());
        assertTrue(adapter.released.isEmpty());

        config.maxMemoryMB = 1;
        ClientStorage.configure(config);
        image.retry();
        loaded(image.getUrl());
        assertEquals(1, loaded("pinned-0").getId());
        assertEquals(5, adapter.count.get());
    }

    @Test void zeroBudgetAndUnwritableDiskRejectAnOversizedAnimationWithoutLeakingFrames() throws Exception {
        config.maxMemoryMB = 0;
        config.cachePath = Files.write(folder.resolve("occupied"), png).toString();
        ClientStorage.configure(config);
        // Two single-pixel patches on a 512 x 512 canvas require two 1 MiB textures.
        byte[] gif = ImageDecoderTest.gif(10, 10);
        gif[7] = gif[9] = 2;
        gif[6] = gif[8] = 0;
        ClientStorage.loadBytes("large", gif);
        await(() -> ClientStorage.getImage("large") != null);
        assertEquals(CACHE_FULL, ClientStorage.getImage("large").getError());
        await(() -> adapter.released.size() == 2);
        ClientStorage.loadBytes("small", png);
        assertEquals(3, loaded("small").getId());
    }

    @Test void senderWithoutOriginalSpaceSkipsPreviewButReceiverCanStillDecode() throws Exception {
        config.maxMemoryMB = 0;
        config.diskCacheEnabled = false;
        ClientStorage.configure(config);
        String ref = "ci://0123456789abcdef0123456789abcdef.png";
        ClientStorage.Attachments cache = ClientStorage.attachments();
        Path file = Files.write(folder.resolve("verified.png"), png);
        cache.rememberUpload(ref, file, png.length);
        assertFalse(ClientStorage.ContainImage(ref));
        assertEquals(0, adapter.count.get());
        assertThrows(FileTooLargeException.class, () -> cache.accept(ref, file, 1025));
        assertTrue(cache.begin(ref, true));
        cache.accept(ref, file, png.length);
        assertEquals(1, loaded(ref).getId());
    }

    @Test void lateChannelOnlyRecoversOnAllowedHoverAndKeepsRemoteErrors() throws Exception {
        String ref = "ci://0123456789abcdef0123456789abcdef.png";
        ChatImageCode image = ChatImageCode.lazy("[[CICode,nsfw=true,url=" + ref + "]]");
        assertTrue(image.load(true));
        assertEquals(NO_ATTACHMENT_CHANNEL, image.getFrame().getError());
        Object connection = new Object();
        AtomicInteger gets = new AtomicInteger();
        CountDownLatch handshaken = new CountDownLatch(1);
        try {
            V2.connect(connection, bytes -> {
                Frame packet = Frame.decode(bytes);
                if (packet.type == Frame.HELLO) {
                    V2.clientReceive(connection, packet.welcome(packet).encode());
                    handshaken.countDown();
                } else if (packet.type == Frame.GET) {
                    gets.incrementAndGet();
                    V2.clientReceive(connection, Frame.error(packet.id, Frame.UNAVAILABLE, 0).encode());
                }
            });
            assertTrue(handshaken.await(5, TimeUnit.SECONDS));
            assertFalse(image.load(false));
            assertEquals(NO_ATTACHMENT_CHANNEL, image.getFrame().getError());
            assertEquals(0, gets.get());
            for (int i = 0; i < 50; i++) assertTrue(image.load(true));
            await(() -> image.getFrame().getError() == ATTACHMENT_UNAVAILABLE);
            ChatImageCode another = ChatImageCode.lazy(ChatImageDescriptor.fromUrl(ref));
            for (int i = 0; i < 50; i++) assertTrue(another.load(false));
            assertEquals(ATTACHMENT_UNAVAILABLE, another.getFrame().getError());
            assertEquals(1, gets.get());
        } finally {
            V2.disconnect(connection);
        }
    }

    @Test void oldDisplayCanRequestAgainAfterErrorEviction() throws Exception {
        Path file = Files.write(folder.resolve("picture.png"), png);
        ChatImageCode image = ChatImageCode.lazy(ChatImageDescriptor.fromUrl(ImageAccess.fileUri(file)));
        assertTrue(image.load(false));
        assertEquals(INVALID_URL, image.getFrame().getError());
        for (int i = 0; i < 256; i++) ClientStorage.AddImageError("error-" + i, FILE_LOAD_ERROR);
        assertFalse(ClientStorage.ContainImage(image.getUrl()));
        ImageAccess.setLocalPolicy(candidate -> candidate.toPath().equals(file));
        for (int i = 0; i < 50; i++) assertTrue(image.load(false));
        assertEquals(1, loaded(image.getUrl()).getId());
        assertEquals(1, adapter.count.get());
    }

    @Test void exitWithoutClearRemovesOnlyTheTerminatingSessionsFiles() throws Exception {
        Path history = Files.createDirectories(folder.resolve("history"));
        Path other = Files.write(history.resolve("image-other.bin"), png);
        String java = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = location(ExitProbe.class) + File.pathSeparator + location(ImageOriginals.class)
                + File.pathSeparator + location(com.google.gson.Gson.class);
        Process process = new ProcessBuilder(java, "-cp", classpath, ExitProbe.class.getName(), folder.toString())
                .inheritIO().start();
        try {
            assertTrue(process.waitFor(15, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
        } finally {
            process.destroyForcibly();
        }
        try (java.util.stream.Stream<Path> files = Files.list(history)) {
            assertEquals(1, files.count());
        }
        assertArrayEquals(png, Files.readAllBytes(other));
    }

    private static String location(Class<?> type) throws Exception {
        return Paths.get(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    public static final class ExitProbe {
        public static void main(String[] args) throws Exception {
            ChatImageConfig config = new ChatImageConfig();
            config.cachePath = args[0];
            config.maxMemoryMB = 0;
            ImageOriginals originals = new ImageOriginals();
            originals.configure(config);
            Path source = Files.write(Paths.get(args[0], "verified.png"), new byte[]{1, 2, 3});
            if (originals.save(source, 3) == null || originals.save(new byte[]{4, 5, 6}) == null) {
                throw new AssertionError("Expected two disk originals");
            }
            // The host exits without a disconnect from the last active world.
        }
    }

    @Test void clearingDuringDecodeDiscardsLateCompletion() throws Exception {
        adapter.block = new CountDownLatch(1);
        ClientStorage.loadBytes("old", png);
        await(() -> adapter.count.get() == 1);
        ClientStorage.clear();
        adapter.block.countDown();
        await(() -> adapter.released.contains(1));
        assertFalse(ClientStorage.ContainImage("old"));
    }

    @Test void staleTransferCannotPopulateNewSessionOrReportSuccess() throws Exception {
        String key = "ci://0123456789abcdef0123456789abcdef.png";
        ClientStorage.Attachments stale = ClientStorage.attachments();
        Path file = Files.write(folder.resolve("verified.png"), png);
        ClientStorage.clear();
        assertThrows(IOException.class, () -> stale.accept(key, file, png.length));
        assertFalse(ClientStorage.ContainImage(key));
    }

    @Test void receiveDoesNotReadLocalSelection() throws Exception {
        ImageAccess.setLocalPolicy(file -> false);
        Path path = folder.resolve("test image,1.png");
        Files.write(path, png);
        String uri = ImageAccess.fileUri(path);
        String message = "[[CICode,url=" + uri + "]]";
        ChatImageCode image = ChatImageCode.lazy(message);
        image.load(false);
        assertEquals(0, adapter.count.get());
        assertEquals(INVALID_URL, image.getFrame().getError());
    }

    @Test void migratesLegacyDelayWithoutChangingPlaybackOrRewritingOnRead() throws Exception {
        Path file = folder.resolve("config.json");
        ChatImageConfig.configFile = file.toFile();
        assertEquals(1.0, ChatImageConfig.loadConfig().gifRate);
        assertTrue(text(file).contains("\"gifRate\": 1.0"));
        assertFalse(text(file).contains("gifSpeed"));
        for (int delay = 0; delay <= 20; delay++) {
            String legacy = "{\"gifSpeed\":" + delay + ",\"extra\":42}";
            Files.write(file, legacy.getBytes(StandardCharsets.UTF_8));
            ChatImageConfig loaded = ChatImageConfig.loadConfig();
            assertEquals(4.0 / (delay + 1), loaded.gifRate);
            assertEquals(legacy, text(file));
            loaded.save();
            assertFalse(text(file).contains("gifSpeed"));
            assertTrue(text(file).contains("\"extra\": 42"));
            assertEquals(loaded.gifRate, ChatImageConfig.loadConfig().gifRate);
        }
    }

    @Test void prefersExplicitRateAndRejectsInvalidMultipliers() throws Exception {
        Path file = folder.resolve("config.json");
        ChatImageConfig.configFile = file.toFile();
        Files.write(file, "{\"gifRate\":1.5,\"gifSpeed\":7}".getBytes(StandardCharsets.UTF_8));
        ChatImageConfig loaded = ChatImageConfig.loadConfig();
        assertEquals(1.5, loaded.gifRate);
        loaded.save();
        assertFalse(text(file).contains("gifSpeed"));
        for (String bad : new String[]{"-1", "0", "0.09", "4.01", "\"NaN\"", "1e99"}) {
            Files.write(file, ("{\"gifRate\":" + bad + "}").getBytes(StandardCharsets.UTF_8));
            assertEquals(1.5, ChatImageConfig.loadConfig().gifRate);
        }
    }

    @Test void configRecoversWithoutRewritingAndPreservesUnknownFields() throws Exception {
        Path file = folder.resolve("sub/config.json");
        ChatImageConfig.configFile = file.toFile();
        ChatImageConfig.loadConfig();
        assertTrue(Files.isRegularFile(file));
        String json = "{\"timeout\":17,\"unknown\":{\"value\":42}}";
        Files.write(file, json.getBytes(StandardCharsets.UTF_8));
        ChatImageConfig config = ChatImageConfig.loadConfig();
        assertEquals(json, text(file));
        assertEquals(17, config.timeout);
        config.save();
        assertTrue(text(file).contains("\"value\": 42"));
        for (String bad : new String[]{"", "null", "{bad", "{\"timeout\":-42}"}) {
            Files.write(file, bad.getBytes(StandardCharsets.UTF_8));
            assertEquals(17, ChatImageConfig.loadConfig().timeout);
            assertEquals(bad, text(file));
        }
    }

    @Test void chunkedDownloadsAreBoundedAndRequestsCoalesce() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        CountDownLatch gate = new CountDownLatch(1);
        AtomicInteger hits = new AtomicInteger();
        server.createContext("/image", exchange -> {
            hits.incrementAndGet();
            try {
                gate.await(5, TimeUnit.SECONDS);
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(png);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.createContext("/large", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(new byte[1025]);
            exchange.close();
        });
        server.createContext("/empty", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            for (int i = 0; i < 10; i++) assertTrue(HttpImageHandler.request(base + "/image"));
            gate.countDown();
            loaded(base + "/image");
            assertEquals(1, hits.get());
            for (String path : new String[]{"/large", "/missing", "/empty"}) {
                assertTrue(HttpImageHandler.request(base + path));
                await(() -> ClientStorage.getImage(base + path) != null);
            }
            assertEquals(FILE_TOO_LARGE, ClientStorage.getImage(base + "/large").getError());
            assertEquals(INVALID_IMAGE_URL, ClientStorage.getImage(base + "/missing").getError());
            assertEquals(FILE_LOAD_ERROR, ClientStorage.getImage(base + "/empty").getError());
            await(() -> ClientStorage.getProgress(base + "/image") == null);
        } finally {
            gate.countDown();
            server.stop(0);
        }
    }

    @Test void httpRetryClearsTheErrorWhileTheSecondResponseIsPending() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        CountDownLatch gate = new CountDownLatch(1);
        AtomicInteger hits = new AtomicInteger();
        server.createContext("/retry.png", exchange -> {
            try {
                if (hits.incrementAndGet() == 1) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                gate.await(5, TimeUnit.SECONDS);
                exchange.sendResponseHeaders(200, png.length);
                exchange.getResponseBody().write(png);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/retry.png";
            ChatImageCode image = ChatImageCode.lazy(ChatImageDescriptor.fromUrl(url));
            assertTrue(image.load(false));
            await(() -> image.getFrame().getError() == INVALID_IMAGE_URL);
            assertTrue(image.load(false));
            assertEquals(1, hits.get());
            image.retry();
            await(() -> hits.get() == 2);
            assertEquals(LOADING, image.getFrame().getError());
            gate.countDown();
            loaded(url);
            image.retry();
            assertEquals(2, hits.get());
        } finally {
            gate.countDown();
            server.stop(0);
        }
    }

    @Test void attachmentRetryClearsTimeoutAndDownloadsOnce() throws Exception {
        Object client = new Object();
        Object server = new Object();
        AtomicInteger gets = new AtomicInteger();
        V2.connect(client, bytes -> {
            if (Frame.decode(bytes).type == Frame.GET) gets.incrementAndGet();
            V2.serverReceive(server, bytes, reply -> V2.clientReceive(client, reply));
        });
        try {
            Path file = Files.write(folder.resolve("retry.png"), png);
            String ref = V2.upload(file).get(5, TimeUnit.SECONDS).ref();
            ClientStorage.clear();
            ClientStorage.AddImageError(ref, TIMEOUT);
            ChatImageCode image = ChatImageCode.lazy(ChatImageDescriptor.fromUrl(ref));
            assertTrue(image.load(false));
            assertEquals(TIMEOUT, image.getFrame().getError());
            image.retry();
            for (int i = 0; i < 20; i++) assertTrue(image.load(false));
            loaded(ref);
            assertEquals(1, gets.get());
        } finally {
            V2.disconnect(client);
            V2.serverDisconnect(server);
            V2.stopServer();
        }
    }

    private static String text(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static ChatImageFrame<?> loaded(String key) throws InterruptedException {
        await(() -> ClientStorage.getImage(key) != null);
        ChatImageFrame<?> frame = ClientStorage.getImage(key);
        assertTrue(frame.checkLoad(), frame.getError().toString());
        return frame;
    }

    private static void await(BooleanSupplier done) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!done.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
        assertTrue(done.getAsBoolean());
    }

    private static final class Adapter implements IClientAdapter {
        final AtomicInteger count = new AtomicInteger();
        final ConcurrentLinkedQueue<Object> released = new ConcurrentLinkedQueue<>();
        volatile CountDownLatch block;

        @Override @SuppressWarnings("unchecked")
        public <T> ChatImageFrame.TextureReader<T> loadTexture(InputStream input) throws IOException {
            BufferedImage img = ImageIO.read(input);
            Integer id = count.incrementAndGet();
            try {
                if (block != null) block.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
            return new ChatImageFrame.TextureReader<>((T) id, img.getWidth(), img.getHeight());
        }

        public boolean supportsTextureRelease() { return true; }
        public void releaseTexture(Object id) { released.add(id); }
        public int getTimeOut() { return 5; }
        public int getMaxFileSize() { return 1; }
        public void checkCachePath() {}
        public <T> T getProcessMessage(int progress) { return null; }
    }
}
